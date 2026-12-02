using System.Net.Http;
using System.Net.Http.Json;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace Capri.Windows;

public sealed partial class MainWindow : Window
{
    private readonly HttpClient _http = new();
    private readonly string _sessionId = Guid.NewGuid().ToString();

    public MainWindow()
    {
        InitializeComponent();
    }

    private async void SendAsync(object sender, RoutedEventArgs args)
    {
        var text = Message.Text.Trim();
        if (string.IsNullOrWhiteSpace(text)) return;

        SendButton.IsEnabled = false;
        Conversation.Text += $"\nЯ: {text}\n";

        try
        {
            var baseUrl = ServerUrl.Text.Trim().TrimEnd('/');
            using var request = new HttpRequestMessage(HttpMethod.Post, $"{baseUrl}/api/chat");
            request.Headers.Add("X-API-Key", ApiKey.Password);
            request.Content = JsonContent.Create(new { message = text, session_id = _sessionId });

            using var response = await _http.SendAsync(request);
            var body = await response.Content.ReadAsStringAsync();
            response.EnsureSuccessStatusCode();
            var result = System.Text.Json.JsonSerializer.Deserialize<ChatResponse>(
                body,
                new System.Text.Json.JsonSerializerOptions { PropertyNameCaseInsensitive = true });
            Conversation.Text += $"Капри: {result?.Response}\n";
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

    private sealed class ChatResponse
    {
        public string Response { get; init; } = string.Empty;
    }
}
