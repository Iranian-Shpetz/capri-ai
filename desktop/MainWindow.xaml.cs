using System.Collections.ObjectModel;
using System.Net.Http;
using System.Net.Http.Json;
using System.Text.Json;
using System.Text.Json.Serialization;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace Capri.Windows;

public sealed partial class MainWindow : Window
{
    private readonly HttpClient _http = new();
    private readonly ObservableCollection<ConversationSummary> _conversations = [];
    private bool _updatingPicker;
    private string? _conversationId;

    public MainWindow()
    {
        InitializeComponent();
        ConversationPicker.ItemsSource = _conversations;
        Activated += OnActivated;
    }

    private async void OnActivated(object sender, WindowActivatedEventArgs args)
    {
        Activated -= OnActivated;
        try
        {
            await RefreshConversationsAsync();
        }
        catch (Exception exception)
        {
            Conversation.Text = $"Ошибка загрузки истории: {exception.Message}";
        }
    }

    private async void RefreshConversations(object sender, RoutedEventArgs args)
    {
        try
        {
            await RefreshConversationsAsync();
        }
        catch (Exception exception)
        {
            Conversation.Text += $"\nОшибка загрузки истории: {exception.Message}\n";
        }
    }

    private async Task RefreshConversationsAsync(bool loadMessages = true)
    {
        var currentUrl = ServerUrl.Text.Trim().TrimEnd('/');
        if (string.IsNullOrWhiteSpace(currentUrl)) return;

        using var request = CreateRequest(HttpMethod.Get, "/api/conversations");
        using var response = await _http.SendAsync(request);
        var body = await ReadResponseBodyAsync(response);
        var loaded = JsonSerializer.Deserialize<List<ConversationSummary>>(body, JsonOptions) ?? [];

        _conversations.Clear();
        foreach (var item in loaded) _conversations.Add(item);

        if (_conversations.Count == 0)
        {
            var created = await CreateConversationAsync();
            _conversations.Insert(0, created);
        }

        var selected = _conversations.FirstOrDefault(item => item.Id == _conversationId)
            ?? _conversations[0];
        _conversationId = selected.Id;
        _updatingPicker = true;
        ConversationPicker.SelectedItem = selected;
        _updatingPicker = false;

        if (loadMessages) await LoadConversationMessagesAsync(selected.Id);
    }

    private async void CreateConversation(object sender, RoutedEventArgs args)
    {
        try
        {
            var created = await CreateConversationAsync();
            _conversations.Insert(0, created);
            SelectConversation(created);
            Conversation.Text = "Новый диалог. Скажи Капри что-нибудь.";
        }
        catch (Exception exception)
        {
            Conversation.Text += $"\nОшибка создания диалога: {exception.Message}\n";
        }
    }

    private async Task<ConversationSummary> CreateConversationAsync()
    {
        using var request = CreateRequest(HttpMethod.Post, "/api/conversations");
        using var response = await _http.SendAsync(request);
        var body = await ReadResponseBodyAsync(response);
        return JsonSerializer.Deserialize<ConversationSummary>(body, JsonOptions)
            ?? throw new InvalidOperationException("Сервер вернул некорректный диалог.");
    }

    private async void ConversationSelectionChanged(
        object sender,
        SelectionChangedEventArgs args)
    {
        if (_updatingPicker || ConversationPicker.SelectedItem is not ConversationSummary selected)
            return;

        _conversationId = selected.Id;
        await LoadConversationMessagesAsync(selected.Id);
    }

    private async Task LoadConversationMessagesAsync(string conversationId)
    {
        try
        {
            using var request = CreateRequest(
                HttpMethod.Get,
                $"/api/conversations/{Uri.EscapeDataString(conversationId)}/messages"
            );
            using var response = await _http.SendAsync(request);
            var body = await ReadResponseBodyAsync(response);
            var records = JsonSerializer.Deserialize<List<ConversationMessage>>(body, JsonOptions) ?? [];
            Conversation.Text = string.Join(
                Environment.NewLine + Environment.NewLine,
                records.Select(item =>
                    $"{(item.Role == "user" ? "Я" : "Капри")}: {item.Content}")
            );
            if (records.Count == 0) Conversation.Text = "Новый диалог. Скажи Капри что-нибудь.";
        }
        catch (Exception exception)
        {
            Conversation.Text = $"Ошибка загрузки диалога: {exception.Message}";
        }
    }

    private async void DeleteConversation(object sender, RoutedEventArgs args)
    {
        if (ConversationPicker.SelectedItem is not ConversationSummary selected) return;

        var dialog = new ContentDialog
        {
            Title = "Удалить диалог?",
            Content = $"«{selected.Title}» будет удалён с сервера и исчезнет на всех устройствах.",
            PrimaryButtonText = "Удалить",
            CloseButtonText = "Отмена",
            DefaultButton = ContentDialogButton.Close,
            XamlRoot = Conversation.XamlRoot
        };
        if (await dialog.ShowAsync() != ContentDialogResult.Primary) return;

        try
        {
            using var request = CreateRequest(
                HttpMethod.Delete,
                $"/api/conversations/{Uri.EscapeDataString(selected.Id)}"
            );
            using var response = await _http.SendAsync(request);
            await ReadResponseBodyAsync(response);
            _conversationId = null;
            await RefreshConversationsAsync();
        }
        catch (Exception exception)
        {
            Conversation.Text = $"Ошибка удаления диалога: {exception.Message}";
        }
    }

    private void SelectConversation(ConversationSummary conversation)
    {
        _conversationId = conversation.Id;
        _updatingPicker = true;
        ConversationPicker.SelectedItem = conversation;
        _updatingPicker = false;
    }

    private async void SendAsync(object sender, RoutedEventArgs args)
    {
        var text = Message.Text.Trim();
        if (string.IsNullOrWhiteSpace(text)) return;

        SendButton.IsEnabled = false;
        Conversation.Text += $"\nЯ: {text}\n";

        try
        {
            if (string.IsNullOrWhiteSpace(_conversationId))
            {
                var created = await CreateConversationAsync();
                _conversations.Insert(0, created);
                SelectConversation(created);
            }

            using var request = CreateRequest(HttpMethod.Post, "/api/chat");
            request.Content = JsonContent.Create(new
            {
                message = text,
                session_id = _conversationId
            });

            using var response = await _http.SendAsync(request);
            var body = await ReadResponseBodyAsync(response);
            var result = JsonSerializer.Deserialize<ChatResponse>(body, JsonOptions);
            Conversation.Text += $"Капри: {result?.Response}\n";
            await RefreshConversationsAsync(loadMessages: false);
        }
        catch (Exception exception)
        {
            Conversation.Text += $"Ошибка: {exception.Message}\n";
        }
        finally
        {
            Message.Text = string.Empty;
            SendButton.IsEnabled = true;
        }
    }

    private HttpRequestMessage CreateRequest(HttpMethod method, string path)
    {
        var baseUrl = ServerUrl.Text.Trim().TrimEnd('/');
        if (string.IsNullOrWhiteSpace(baseUrl))
            throw new InvalidOperationException("Укажи адрес бэкенда.");

        var request = new HttpRequestMessage(method, $"{baseUrl}{path}");
        if (!string.IsNullOrWhiteSpace(ApiKey.Password))
            request.Headers.Add("X-API-Key", ApiKey.Password);
        return request;
    }

    private static async Task<string> ReadResponseBodyAsync(HttpResponseMessage response)
    {
        var body = await response.Content.ReadAsStringAsync();
        if (!response.IsSuccessStatusCode)
            throw new HttpRequestException($"Сервер ответил {(int)response.StatusCode}: {body}");
        return body;
    }

    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        PropertyNameCaseInsensitive = true
    };

    private sealed class ChatResponse
    {
        public string Response { get; init; } = string.Empty;
    }

    private sealed class ConversationSummary
    {
        [JsonPropertyName("id")]
        public string Id { get; init; } = string.Empty;

        [JsonPropertyName("title")]
        public string Title { get; init; } = string.Empty;

        [JsonPropertyName("created_at")]
        public string CreatedAt { get; init; } = string.Empty;

        [JsonPropertyName("updated_at")]
        public string UpdatedAt { get; init; } = string.Empty;
    }

    private sealed class ConversationMessage
    {
        [JsonPropertyName("role")]
        public string Role { get; init; } = string.Empty;

        [JsonPropertyName("content")]
        public string Content { get; init; } = string.Empty;

        [JsonPropertyName("created_at")]
        public string CreatedAt { get; init; } = string.Empty;
    }
}
