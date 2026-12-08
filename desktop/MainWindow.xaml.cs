using System.Collections.ObjectModel;
using System.Diagnostics;
using System.Net.Http;
using System.Net.Http.Json;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;
using Microsoft.UI.Dispatching;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Documents;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Animation;
using Microsoft.UI.Xaml.Shapes;
using Windows.Foundation;
using Windows.Globalization;
using Windows.Media.SpeechRecognition;
using Windows.System;

namespace Capri.Windows;

public sealed partial class MainWindow : Window
{
#if VOICE_INPUT_DISABLED
    private static readonly bool VoiceInputAvailable = false;
#else
    private static readonly bool VoiceInputAvailable = true;
#endif

    private const string SendOnlyComposerHint = "НАЖМИ — ОТПРАВИТЬ";
    private const string VoiceComposerHint =
        "НАЖМИ — ОТПРАВИТЬ · УДЕРЖИВАЙ — ГОВОРИТЬ · СВАЙП ВВЕРХ — ОТМЕНА";
    private static readonly TimeSpan BackendHealthCheckInterval = TimeSpan.FromSeconds(30);

    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        PropertyNameCaseInsensitive = true
    };
    private static readonly Regex MessageLinkPattern = new(
        @"\[(?<label>[^\]\r\n]+)\]\((?<markdownUrl>https?://[^)\s]+)\)|(?<url>https?://[^\s<>()]+)",
        RegexOptions.IgnoreCase | RegexOptions.Compiled
    );

    private readonly HttpClient _http = new() { Timeout = TimeSpan.FromMinutes(20) };
    private readonly ClientStore _store = new();
    private readonly ObservableCollection<ConversationSummary> _conversations = [];
    private ClientSettings _settings = new();
    private string _apiKey = string.Empty;
    private string? _conversationId;
    private bool _initialized;
    private bool _updatingHistorySelection;
    private bool _voicePointerDown;
    private bool _voiceCanceled;
    private bool _voiceGestureMoved;
    private bool _voiceHoldStarted;
    private bool _suppressNextVoiceClick;
    private double _voiceLastY;
    private double _voiceVerticalTravel;
    private Point _voiceStartPoint;
    private Task? _voiceStartTask;
    private bool _voiceFinalizing;
    private SpeechRecognizer? _speechRecognizer;
    private readonly StringBuilder _recognizedText = new();
    private readonly Microsoft.UI.Dispatching.DispatcherQueueTimer _glitchTimer;
    private readonly Microsoft.UI.Dispatching.DispatcherQueueTimer _voiceHoldTimer;
    private readonly Microsoft.UI.Dispatching.DispatcherQueueTimer _backendHealthTimer;
    private readonly Microsoft.UI.Xaml.Shapes.Path _backendStatusSweep;
    private readonly Stopwatch _glitchClock = Stopwatch.StartNew();
    private bool _backendHealthCheckInProgress;
    private double _backendStatusSweepPeriod;

    private static readonly (double Milliseconds, double Value)[] GlitchKeyframes =
    [
        (0, 0), (470, 0), (490, 1), (520, -0.65), (550, 0.35), (580, 0),
        (1280, 0), (1300, -1), (1330, 0.55), (1360, 0), (2310, 0),
        (2330, 0.8), (2360, -0.45), (2390, 0), (3200, 0)
    ];

    public MainWindow()
    {
        InitializeComponent();
        _backendStatusSweep = new Microsoft.UI.Xaml.Shapes.Path
        {
            Stroke = GetBrush("Magenta"),
            StrokeThickness = 2,
            StrokeDashCap = PenLineCap.Round,
            StrokeStartLineCap = PenLineCap.Round,
            StrokeEndLineCap = PenLineCap.Round,
            Visibility = Visibility.Collapsed
        };
        BackendStatusSweepCanvas.Children.Add(_backendStatusSweep);
        BackendStatusSweepCanvas.SizeChanged += (_, _) => UpdateBackendStatusSweepGeometry();

        var iconPath = System.IO.Path.Combine(AppContext.BaseDirectory, "Assets", "capri.ico");
        var windowHandle = WinRT.Interop.WindowNative.GetWindowHandle(this);
        var windowId = Microsoft.UI.Win32Interop.GetWindowIdFromWindow(windowHandle);
        var appWindow = Microsoft.UI.Windowing.AppWindow.GetFromWindowId(windowId);
        appWindow.SetIcon(iconPath);
        if (!VoiceInputAvailable)
        {
            ComposerHint.Text = SendOnlyComposerHint;
            ToolTipService.SetToolTip(VoiceButton, "Отправить сообщение");
        }

        var titleBar = appWindow.TitleBar;
        var titleBarColor = global::Windows.UI.Color.FromArgb(255, 17, 21, 34);
        titleBar.BackgroundColor = titleBarColor;
        titleBar.InactiveBackgroundColor = titleBarColor;
        titleBar.ButtonBackgroundColor = titleBarColor;
        titleBar.ButtonInactiveBackgroundColor = titleBarColor;
        titleBar.ButtonForegroundColor = global::Windows.UI.Color.FromArgb(255, 242, 244, 250);
        titleBar.ButtonInactiveForegroundColor = global::Windows.UI.Color.FromArgb(255, 137, 146, 168);
        titleBar.ButtonHoverBackgroundColor = global::Windows.UI.Color.FromArgb(255, 23, 29, 43);
        titleBar.ButtonPressedBackgroundColor = global::Windows.UI.Color.FromArgb(255, 255, 62, 157);
        HistoryList.ItemsSource = _conversations;
        Activated += OnActivated;

        _glitchTimer = Microsoft.UI.Dispatching.DispatcherQueue.GetForCurrentThread().CreateTimer();
        _glitchTimer.Interval = TimeSpan.FromMilliseconds(16);
        _glitchTimer.IsRepeating = true;
        _glitchTimer.Tick += (_, _) => AnimateGlitchBands();
        _glitchTimer.Start();

        _voiceHoldTimer = Microsoft.UI.Dispatching.DispatcherQueue.GetForCurrentThread().CreateTimer();
        _voiceHoldTimer.Interval = TimeSpan.FromMilliseconds(500);
        _voiceHoldTimer.IsRepeating = false;
        _voiceHoldTimer.Tick += (_, _) =>
        {
            _voiceHoldTimer.Stop();
            if (!VoiceInputAvailable || !_voicePointerDown || _voiceGestureMoved) return;
            _voiceHoldStarted = true;
            VoiceButton.Content = "●";
            VoiceButton.Background = GetBrush("VoiceRecordingBackground");
            ComposerHint.Text = "СЛУШАЮ · СВАЙП ВВЕРХ, ЧТОБЫ ОТМЕНИТЬ";
            ComposerHint.Foreground = GetBrush("Magenta");
            _voiceStartTask = StartVoiceRecognitionAsync();
        };
        _backendHealthTimer = Microsoft.UI.Dispatching.DispatcherQueue
            .GetForCurrentThread()
            .CreateTimer();
        _backendHealthTimer.Interval = BackendHealthCheckInterval;
        _backendHealthTimer.IsRepeating = true;
        _backendHealthTimer.Tick += async (_, _) => await CheckBackendHealthAsync();
        _backendHealthTimer.Start();
        GlitchCanvas.SizeChanged += (_, _) =>
        {
            UpdateGlitchLayout();
            AnimateGlitchBands();
        };
    }

    private async void OnActivated(object sender, WindowActivatedEventArgs args)
    {
        if (_initialized) return;
        _initialized = true;
        Activated -= OnActivated;

        try
        {
            _settings = _store.LoadSettings();
            LoadCachedConversations();
            UpdateProfile();
            try
            {
                _apiKey = _store.ReadApiKey();
            }
            catch (Exception exception)
            {
                PopulateSettings();
                ShowStatus($"Не удалось расшифровать API-ключ. Введи его заново в настройках. {exception.Message}");
                return;
            }
            PopulateSettings();

            if (string.IsNullOrWhiteSpace(_settings.Name))
                await PromptForNameAsync();

            try
            {
                await RefreshConversationsAsync();
            }
            catch (Exception exception)
            {
                ShowStatus($"Сервер недоступен. Показан локальный кэш. {exception.Message}");
            }
        }
        catch (Exception exception)
        {
            ShowStatus($"Не удалось загрузить данные Capri AI: {exception.Message}");
        }
    }

    private void ShowChat(object sender, RoutedEventArgs args) => ShowView(ChatView);

    private async void ShowHistory(object sender, RoutedEventArgs args)
    {
        ShowView(HistoryView);
        try
        {
            await RefreshConversationsAsync();
        }
        catch (Exception exception)
        {
            ShowStatus($"Не удалось обновить историю: {exception.Message}");
        }
    }

    private void ShowSettings(object sender, RoutedEventArgs args)
    {
        PopulateSettings();
        ShowView(SettingsView);
    }

    private void ShowView(FrameworkElement view)
    {
        ChatView.Visibility = view == ChatView ? Visibility.Visible : Visibility.Collapsed;
        HistoryView.Visibility = view == HistoryView ? Visibility.Visible : Visibility.Collapsed;
        SettingsView.Visibility = view == SettingsView ? Visibility.Visible : Visibility.Collapsed;
        StatusBar.Visibility = Visibility.Collapsed;
    }

    private void PopulateSettings()
    {
        SettingsName.Text = _settings.Name;
        SettingsUrl.Text = _settings.ServerUrl;
        SettingsApiKey.Password = _apiKey;
    }

    private async void SaveSettings(object sender, RoutedEventArgs args)
    {
        var name = SettingsName.Text.Trim();
        if (name.Length == 0)
        {
            ShowStatus("Укажи имя или ник, чтобы продолжить.");
            return;
        }

        var serverUrl = SettingsUrl.Text.Trim();
        var apiKey = SettingsApiKey.Password;
        try
        {
            _store.SaveSettings(name, serverUrl, apiKey);
            _settings = new ClientSettings
            {
                Name = name,
                ServerUrl = serverUrl,
                EncryptedApiKey = string.Empty
            };
            _apiKey = apiKey;
            UpdateProfile();
            ShowView(ChatView);
        }
        catch (Exception exception)
        {
            ShowStatus($"Не удалось сохранить настройки: {exception.Message}");
            return;
        }

        if (!string.IsNullOrWhiteSpace(_settings.ServerUrl))
        {
            try
            {
                await RefreshConversationsAsync();
            }
            catch (Exception exception)
            {
                SetBackendConnected(false);
                ShowStatus($"Настройки сохранены, но сервер недоступен: {exception.Message}");
                return;
            }
        }
        else
        {
            SetBackendConnected(false);
        }

        ShowStatus("Настройки сохранены на этом компьютере.");
    }

    private async void TestConnection(object sender, RoutedEventArgs args)
    {
        try
        {
            if (!string.Equals(SettingsUrl.Text.Trim(), _settings.ServerUrl, StringComparison.Ordinal)
                || !string.Equals(SettingsApiKey.Password, _apiKey, StringComparison.Ordinal))
            {
                ShowStatus("Сначала сохрани новые адрес и ключ.");
                return;
            }

            await RefreshConversationsAsync();
            ShowStatus("Соединение с сервером установлено.");
        }
        catch (Exception exception)
        {
            ShowStatus($"Проверка соединения не пройдена: {exception.Message}");
        }
    }

    private async Task PromptForNameAsync()
    {
        var nameInput = new TextBox
        {
            PlaceholderText = "Твоё имя или ник",
            MinWidth = 320
        };
        var dialog = new ContentDialog
        {
            Title = "Как к тебе обращаться?",
            Content = nameInput,
            PrimaryButtonText = "Продолжить",
            DefaultButton = ContentDialogButton.Primary,
            XamlRoot = Content.XamlRoot
        };

        while (string.IsNullOrWhiteSpace(nameInput.Text))
        {
            if (await dialog.ShowAsync() != ContentDialogResult.Primary) continue;
        }

        _settings.Name = nameInput.Text.Trim();
        _store.SaveSettings(_settings.Name, _settings.ServerUrl, _apiKey);
        UpdateProfile();
        RenderMessages(_conversationId is null ? [] : _store.LoadMessages(_conversationId));
    }

    private async void RefreshConversations(object sender, RoutedEventArgs args)
    {
        try
        {
            await RefreshConversationsAsync();
            ShowStatus("История обновлена.");
        }
        catch (Exception exception)
        {
            ShowStatus($"Не удалось обновить историю: {exception.Message}");
        }
    }

    private async Task RefreshConversationsAsync()
    {
        try
        {
            using var request = CreateRequest(HttpMethod.Get, "/api/conversations");
            using var response = await _http.SendAsync(request);
            var body = await ReadResponseBodyAsync(response);
            var loaded = JsonSerializer.Deserialize<List<ConversationSummary>>(body, JsonOptions) ?? [];
            SetBackendConnected(true);
            _store.ReplaceConversations(loaded);
            UpdateConversationList(loaded);

            var selected = loaded.FirstOrDefault(item => item.Id == _conversationId)
                ?? loaded.FirstOrDefault();
            if (selected is null)
            {
                _conversationId = null;
                RenderMessages([]);
                return;
            }

            _conversationId = selected.Id;
            await LoadConversationMessagesAsync(selected.Id);
        }
        catch
        {
            SetBackendConnected(false);
            throw;
        }
    }

    private void UpdateConversationList(IEnumerable<ConversationSummary> conversations)
    {
        var selectedId = (HistoryList.SelectedItem as ConversationSummary)?.Id;
        _conversations.Clear();
        foreach (var conversation in conversations) _conversations.Add(conversation);

        var selection = _conversations.FirstOrDefault(item => item.Id == selectedId);
        if (selection is not null)
        {
            _updatingHistorySelection = true;
            HistoryList.SelectedItem = selection;
            _updatingHistorySelection = false;
        }
    }

    private async void CreateConversation(object sender, RoutedEventArgs args)
    {
        try
        {
            var created = await CreateConversationAsync();
            _conversations.Insert(0, created);
            _conversationId = created.Id;
            ShowView(ChatView);
            RenderMessages([]);
            ShowStatus("Новый диалог создан.");
        }
        catch (Exception exception)
        {
            ShowStatus($"Не удалось создать диалог: {exception.Message}");
        }
    }

    private async Task<ConversationSummary> CreateConversationAsync()
    {
        using var request = CreateRequest(HttpMethod.Post, "/api/conversations");
        using var response = await _http.SendAsync(request);
        var body = await ReadResponseBodyAsync(response);
        var created = JsonSerializer.Deserialize<ConversationSummary>(body, JsonOptions)
            ?? throw new InvalidOperationException("Сервер вернул некорректный диалог.");
        _store.SaveConversation(created);
        return created;
    }

    private async void HistorySelectionChanged(object sender, SelectionChangedEventArgs args)
    {
        if (_updatingHistorySelection
            || HistoryList.SelectedItem is not ConversationSummary selected)
            return;

        _conversationId = selected.Id;
        try
        {
            await LoadConversationMessagesAsync(selected.Id);
        }
        catch (Exception exception)
        {
            ShowStatus($"Не удалось открыть диалог: {exception.Message}");
        }
    }

    private async void OpenSelectedConversation(object sender, RoutedEventArgs args)
    {
        if (HistoryList.SelectedItem is not ConversationSummary selected) return;
        _conversationId = selected.Id;
        try
        {
            await LoadConversationMessagesAsync(selected.Id);
            ShowView(ChatView);
        }
        catch (Exception exception)
        {
            ShowStatus($"Не удалось открыть диалог: {exception.Message}");
        }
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
            _store.ReplaceMessages(conversationId, records);
            RenderMessages(records);
        }
        catch (Exception exception)
        {
            SetBackendConnected(false);
            var cached = _store.LoadMessages(conversationId);
            if (cached.Count == 0) throw;
            RenderMessages(cached);
            ShowStatus($"Показана локальная копия диалога. {exception.Message}");
        }
    }

    private async void DeleteConversation(object sender, RoutedEventArgs args)
    {
        if (HistoryList.SelectedItem is not ConversationSummary selected) return;
        var dialog = new ContentDialog
        {
            Title = "Удалить диалог?",
            Content = $"«{selected.Title}» будет удалён с сервера и на всех устройствах.",
            PrimaryButtonText = "Удалить",
            CloseButtonText = "Отмена",
            DefaultButton = ContentDialogButton.Close,
            XamlRoot = HistoryView.XamlRoot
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
            _store.DeleteConversation(selected.Id);
            _conversationId = null;
            await RefreshConversationsAsync();
            ShowStatus("Диалог удалён.");
        }
        catch (Exception exception)
        {
            ShowStatus($"Не удалось удалить диалог: {exception.Message}");
        }
    }

    private async Task SendMessageAsync()
    {
        var text = Message.Text.Trim();
        if (text.Length == 0) return;

        VoiceButton.IsEnabled = false;
        VoiceButton.Content = "…";
        VoiceButton.Background = GetBrush("VoiceSendingBackground");
        ComposerHint.Text = "ОТПРАВЛЯЮ СООБЩЕНИЕ";
        ComposerHint.Foreground = GetBrush("MutedText");
        try
        {
            if (string.IsNullOrWhiteSpace(_conversationId))
            {
                var created = await CreateConversationAsync();
                _conversations.Insert(0, created);
                _conversationId = created.Id;
            }

            var conversationId = _conversationId;
            _store.AddMessage(conversationId, "user", text);
            RenderMessages(_store.LoadMessages(conversationId));
            Message.Text = string.Empty;

            using var request = CreateRequest(HttpMethod.Post, "/api/chat");
            request.Content = JsonContent.Create(new
            {
                message = text,
                session_id = conversationId,
                client_time = DateTimeOffset.Now
            });

            using var response = await _http.SendAsync(request);
            var body = await ReadResponseBodyAsync(response);
            var result = JsonSerializer.Deserialize<ChatResponse>(body, JsonOptions);
            var answer = result?.Response;
            if (string.IsNullOrWhiteSpace(answer))
                throw new InvalidOperationException("Сервер вернул пустой ответ.");

            SetBackendConnected(true);
            _store.AddMessage(conversationId, "assistant", answer);
            RenderMessages(_store.LoadMessages(conversationId));
            await RefreshConversationsAsync();
        }
        catch (Exception exception)
        {
            SetBackendConnected(false);
            ShowStatus($"Не удалось отправить сообщение: {exception.Message}");
        }
        finally
        {
            VoiceButton.IsEnabled = true;
            VoiceButton.Content = "➤";
            VoiceButton.Background = GetBrush("Magenta");
            ComposerHint.Text = GetIdleComposerHint();
            ComposerHint.Foreground = GetBrush("MutedText");
            Message.Focus(FocusState.Programmatic);
        }
    }

    private void RenderMessages(IReadOnlyList<ConversationMessage> messages)
    {
        MessageList.Children.Clear();
        if (messages.Count == 0)
        {
            var welcome = new StackPanel
            {
                Spacing = 8,
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center,
                Margin = new Thickness(12, 72, 12, 48)
            };
            welcome.Children.Add(new TextBlock
            {
                Text = "КАНАЛ ОТКРЫТ",
                FontSize = 12,
                CharacterSpacing = 180,
                HorizontalAlignment = HorizontalAlignment.Center,
                Foreground = GetBrush("Cyan")
            });
            welcome.Children.Add(new TextBlock
            {
                Text = string.IsNullOrWhiteSpace(_settings.Name)
                    ? "Канал открыт — что у нас сегодня?"
                    : $"На связи, {_settings.Name}. Канал открыт — что у нас сегодня?",
                FontSize = 22,
                TextWrapping = TextWrapping.Wrap,
                TextAlignment = TextAlignment.Center,
                Foreground = GetBrush("PrimaryText")
            });
            welcome.Children.Add(new TextBlock
            {
                Text = "Напиши сообщение или удерживай кнопку микрофона для голосового ввода.",
                FontSize = 13,
                TextWrapping = TextWrapping.Wrap,
                TextAlignment = TextAlignment.Center,
                Foreground = GetBrush("MutedText")
            });
            MessageList.Children.Add(welcome);
            return;
        }

        foreach (var message in messages) AddMessageBubble(message);
        ConversationScroll.ChangeView(null, ConversationScroll.ScrollableHeight, null);
    }

    private void AddMessageBubble(ConversationMessage message)
    {
        var isUser = message.Role == "user";
        var content = new StackPanel { Spacing = 6 };
        content.Children.Add(new TextBlock
        {
            Text = isUser ? _settings.Name.ToUpperInvariant() : "CAPRI AI",
            FontSize = 9,
            FontWeight = Microsoft.UI.Text.FontWeights.Bold,
            CharacterSpacing = 140,
            Foreground = GetBrush(isUser ? "Magenta" : "Cyan")
        });
        var messageText = new TextBlock
        {
            FontSize = 14,
            TextWrapping = TextWrapping.Wrap,
            IsTextSelectionEnabled = true,
            Foreground = GetBrush("PrimaryText")
        };
        AddMessageText(messageText, message.Content);
        content.Children.Add(messageText);

        var bubble = new Border
        {
            MaxWidth = 1000,
            Padding = new Thickness(16, 12, 16, 12),
            CornerRadius = new CornerRadius(14),
            BorderThickness = new Thickness(2),
            Background = GetBrush(isUser ? "UserBubbleBackground" : "AssistantBubbleBackground"),
            BorderBrush = GetBrush(isUser ? "UserBubbleBorder" : "AssistantBubbleBorder"),
            Child = content,
            Opacity = 0,
            RenderTransform = new TranslateTransform()
        };
        var row = new StackPanel
        {
            HorizontalAlignment = isUser ? HorizontalAlignment.Right : HorizontalAlignment.Left,
            Children = { bubble }
        };
        MessageList.Children.Add(row);

        var fade = new DoubleAnimation
        {
            From = 0,
            To = 1,
            Duration = TimeSpan.FromMilliseconds(150)
        };
        Storyboard.SetTarget(fade, bubble);
        Storyboard.SetTargetProperty(fade, "Opacity");
        var storyboard = new Storyboard();
        storyboard.Children.Add(fade);
        var stutter = new DoubleAnimationUsingKeyFrames();
        stutter.KeyFrames.Add(new DiscreteDoubleKeyFrame
        {
            KeyTime = KeyTime.FromTimeSpan(TimeSpan.FromMilliseconds(35)),
            Value = isUser ? 3 : -3
        });
        stutter.KeyFrames.Add(new DiscreteDoubleKeyFrame
        {
            KeyTime = KeyTime.FromTimeSpan(TimeSpan.FromMilliseconds(65)),
            Value = isUser ? -2 : 2
        });
        stutter.KeyFrames.Add(new DiscreteDoubleKeyFrame
        {
            KeyTime = KeyTime.FromTimeSpan(TimeSpan.FromMilliseconds(95)),
            Value = 0
        });
        Storyboard.SetTarget(stutter, bubble.RenderTransform);
        Storyboard.SetTargetProperty(stutter, "X");
        storyboard.Children.Add(stutter);
        storyboard.Begin();
    }

    private static void AddMessageText(TextBlock textBlock, string text)
    {
        var offset = 0;
        foreach (Match match in MessageLinkPattern.Matches(text))
        {
            AddPlainTextInlines(textBlock, text[offset..match.Index]);
            var rawUrl = match.Groups["markdownUrl"].Success
                ? match.Groups["markdownUrl"].Value
                : match.Groups["url"].Value;
            var url = rawUrl.TrimEnd('.', ',', '!', '?', ':', ';');
            if (!Uri.TryCreate(url, UriKind.Absolute, out var uri)
                || (uri.Scheme != Uri.UriSchemeHttp && uri.Scheme != Uri.UriSchemeHttps)
                || string.IsNullOrWhiteSpace(uri.Host))
            {
                AddPlainTextInlines(textBlock, match.Value);
                offset = match.Index + match.Length;
                continue;
            }

            var label = match.Groups["label"].Success
                ? match.Groups["label"].Value
                : url;
            var hyperlink = new Hyperlink
            {
                NavigateUri = uri,
                Foreground = GetBrush("Cyan")
            };
            hyperlink.Inlines.Add(new Run { Text = label });
            textBlock.Inlines.Add(hyperlink);
            AddPlainTextInlines(textBlock, rawUrl[url.Length..]);
            offset = match.Index + match.Length;
        }

        AddPlainTextInlines(textBlock, text[offset..]);
    }

    private static void AddPlainTextInlines(TextBlock textBlock, string text)
    {
        var lines = text.Split('\n');
        for (var index = 0; index < lines.Length; index++)
        {
            if (index > 0) textBlock.Inlines.Add(new LineBreak());
            var line = lines[index].TrimEnd('\r');
            if (line.Length > 0) textBlock.Inlines.Add(new Run { Text = line });
        }
    }

    private void LoadCachedConversations()
    {
        var cached = _store.LoadConversations();
        UpdateConversationList(cached);
        if (cached.Count == 0)
        {
            _conversationId = null;
            RenderMessages([]);
            return;
        }
        _conversationId = cached[0].Id;
        RenderMessages(_store.LoadMessages(_conversationId));
    }

    private void UpdateProfile()
    {
        UserGreeting.Text = string.IsNullOrWhiteSpace(_settings.Name)
            ? "A I  //  ЛИЧНЫЙ КАНАЛ"
            : $"НА СВЯЗИ, {_settings.Name.ToUpperInvariant()}";
    }

    private void SetBackendConnected(bool connected)
    {
        BackendStatusText.Text = connected ? "BACKEND" : "LOCAL";
        var color = GetBrush(connected ? "Cyan" : "MutedText");
        BackendStatusText.Foreground = color;
        BackendStatusDot.Fill = color;
        BackendStatusBadge.BorderBrush = GetBrush(connected ? "Cyan" : "PanelBorder");
        _backendStatusSweep.Visibility = connected ? Visibility.Visible : Visibility.Collapsed;
    }

    private void UpdateBackendStatusSweepGeometry()
    {
        const double strokeThickness = 2;
        var width = BackendStatusSweepCanvas.ActualWidth - strokeThickness;
        var height = BackendStatusSweepCanvas.ActualHeight - strokeThickness;
        if (width <= 0 || height <= 0) return;

        var left = strokeThickness / 2;
        var top = strokeThickness / 2;
        var right = left + width;
        var bottom = top + height;
        var radius = height / 2;
        var figure = new PathFigure
        {
            StartPoint = new Point(left + radius, top),
            IsClosed = true,
            IsFilled = false
        };
        figure.Segments.Add(new LineSegment { Point = new Point(right - radius, top) });
        figure.Segments.Add(new ArcSegment
        {
            Point = new Point(right, top + radius),
            Size = new Size(radius, radius),
            SweepDirection = SweepDirection.Clockwise
        });
        figure.Segments.Add(new LineSegment { Point = new Point(right, bottom - radius) });
        figure.Segments.Add(new ArcSegment
        {
            Point = new Point(right - radius, bottom),
            Size = new Size(radius, radius),
            SweepDirection = SweepDirection.Clockwise
        });
        figure.Segments.Add(new LineSegment { Point = new Point(left + radius, bottom) });
        figure.Segments.Add(new ArcSegment
        {
            Point = new Point(left, bottom - radius),
            Size = new Size(radius, radius),
            SweepDirection = SweepDirection.Clockwise
        });
        figure.Segments.Add(new LineSegment { Point = new Point(left, top + radius) });
        figure.Segments.Add(new ArcSegment
        {
            Point = new Point(left + radius, top),
            Size = new Size(radius, radius),
            SweepDirection = SweepDirection.Clockwise
        });

        var geometry = new PathGeometry();
        geometry.Figures.Add(figure);
        _backendStatusSweep.Data = geometry;
        _backendStatusSweepPeriod = (2 * (width - height) + Math.PI * height) / strokeThickness;
        var segmentLength = _backendStatusSweepPeriod * 0.5;
        _backendStatusSweep.StrokeDashArray = new DoubleCollection
        {
            segmentLength,
            _backendStatusSweepPeriod - segmentLength
        };
    }

    private async Task CheckBackendHealthAsync()
    {
        if (_backendHealthCheckInProgress) return;
        _backendHealthCheckInProgress = true;

        try
        {
            if (string.IsNullOrWhiteSpace(_settings.ServerUrl))
            {
                SetBackendConnected(false);
                return;
            }

            var serverUrl = _settings.ServerUrl;
            using var request = CreateRequest(HttpMethod.Get, "/api/health");
            using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(5));
            using var response = await _http.SendAsync(request, timeout.Token);
            if (!response.IsSuccessStatusCode)
            {
                SetBackendConnected(false);
                return;
            }

            var body = await response.Content.ReadAsStringAsync(timeout.Token);
            using var document = JsonDocument.Parse(body);
            var healthy = document.RootElement.TryGetProperty("status", out var status)
                && status.GetString() == "ok";
            if (string.Equals(serverUrl, _settings.ServerUrl, StringComparison.Ordinal))
                SetBackendConnected(healthy);
        }
        catch (Exception exception) when (
            exception is HttpRequestException
                or OperationCanceledException
                or UriFormatException
                or JsonException
                or IOException
                or InvalidOperationException)
        {
            SetBackendConnected(false);
        }
        finally
        {
            _backendHealthCheckInProgress = false;
        }
    }

    private void ShowStatus(string message)
    {
        StatusText.Text = message;
        StatusBar.Visibility = Visibility.Visible;
    }

    private static Brush GetBrush(string name) =>
        (Brush)Application.Current.Resources[name];

    private HttpRequestMessage CreateRequest(HttpMethod method, string path)
    {
        var baseUrl = _settings.ServerUrl.Trim().TrimEnd('/');
        if (string.IsNullOrWhiteSpace(baseUrl))
            throw new InvalidOperationException("Укажи адрес сервера в настройках.");

        var request = new HttpRequestMessage(method, $"{baseUrl}{path}");
        if (!string.IsNullOrWhiteSpace(_apiKey))
            request.Headers.Add("X-API-Key", _apiKey);
        return request;
    }

    private static async Task<string> ReadResponseBodyAsync(HttpResponseMessage response)
    {
        var body = await response.Content.ReadAsStringAsync();
        if (!response.IsSuccessStatusCode)
            throw new HttpRequestException($"Сервер ответил {(int)response.StatusCode}: {body}");
        return body;
    }

    private void MessageKeyDown(object sender, KeyRoutedEventArgs args)
    {
        if (args.Key != VirtualKey.Enter
            || Microsoft.UI.Input.InputKeyboardSource.GetKeyStateForCurrentThread(VirtualKey.Shift)
                .HasFlag(global::Windows.UI.Core.CoreVirtualKeyStates.Down))
            return;

        args.Handled = true;
        _ = SendMessageAsync();
    }

    private void VoicePointerPressed(object sender, PointerRoutedEventArgs args)
    {
        if (_voicePointerDown || !VoiceButton.IsEnabled) return;
        _suppressNextVoiceClick = false;
        _voicePointerDown = true;
        _voiceCanceled = false;
        _voiceGestureMoved = false;
        _voiceHoldStarted = false;
        _voiceVerticalTravel = 0;
        _recognizedText.Clear();
        _voiceStartPoint = args.GetCurrentPoint(VoiceButton).Position;
        _voiceLastY = _voiceStartPoint.Y;
        if (VoiceInputAvailable) _voiceHoldTimer.Start();
    }

    private async void VoiceButtonClick(object sender, RoutedEventArgs args)
    {
        if (_suppressNextVoiceClick)
        {
            _suppressNextVoiceClick = false;
            return;
        }

        await SendMessageAsync();
    }

    private void VoicePointerMoved(object sender, PointerRoutedEventArgs args)
    {
        if (!VoiceInputAvailable || !_voicePointerDown || _voiceCanceled) return;
        var current = args.GetCurrentPoint(VoiceButton).Position;
        if (!_voiceHoldStarted)
        {
            if (Math.Abs(current.X - _voiceStartPoint.X) > 40
                || Math.Abs(current.Y - _voiceStartPoint.Y) > 40)
            {
                _voiceGestureMoved = true;
                _voiceHoldTimer.Stop();
            }
            return;
        }

        _voiceVerticalTravel += current.Y - _voiceLastY;
        _voiceLastY = current.Y;
        if (_voiceVerticalTravel > -80) return;

        _voiceCanceled = true;
        _voiceGestureMoved = true;
        ComposerHint.Text = "ГОЛОСОВОЙ ВВОД ОТМЕНЁН";
        ComposerHint.Foreground = GetBrush("Magenta");
        _ = FinishVoiceRecognitionAsync();
    }

    private async void VoicePointerReleased(object sender, PointerRoutedEventArgs args)
    {
        _voicePointerDown = false;
        _voiceHoldTimer.Stop();
        try
        {
            if (_voiceHoldStarted)
            {
                _suppressNextVoiceClick = true;
                await FinishVoiceRecognitionAsync();
            }
        }
        finally
        {
            ResetVoiceComposer();
        }
    }

    private async void VoicePointerCanceled(object sender, PointerRoutedEventArgs args)
    {
        _voicePointerDown = false;
        _voiceHoldTimer.Stop();
        if (_voiceHoldStarted)
        {
            _voiceCanceled = true;
            await FinishVoiceRecognitionAsync();
        }
        ResetVoiceComposer();
    }

    private async Task StartVoiceRecognitionAsync()
    {
        try
        {
            var recognizer = new SpeechRecognizer(new Language("ru-RU"));
            recognizer.Constraints.Add(
                new SpeechRecognitionTopicConstraint(
                    SpeechRecognitionScenario.Dictation,
                    "dictation"
                )
            );
            _speechRecognizer = recognizer;
            var compileResult = await recognizer.CompileConstraintsAsync();
            if (compileResult.Status != SpeechRecognitionResultStatus.Success)
                throw new InvalidOperationException(
                    $"Не удалось подготовить распознавание речи: {compileResult.Status}."
                );

            recognizer.ContinuousRecognitionSession.ResultGenerated += OnSpeechResultGenerated;
            await recognizer.ContinuousRecognitionSession.StartAsync();
        }
        catch (Exception exception)
        {
            _speechRecognizer?.Dispose();
            _speechRecognizer = null;
            ShowStatus($"Голосовой ввод недоступен: {exception.Message}");
        }
    }

    private void OnSpeechResultGenerated(
        SpeechContinuousRecognitionSession sender,
        SpeechContinuousRecognitionResultGeneratedEventArgs args)
    {
        var recognized = args.Result?.Text?.Trim();
        if (string.IsNullOrWhiteSpace(recognized)) return;
        DispatcherQueue.TryEnqueue(() =>
        {
            if (_recognizedText.Length > 0) _recognizedText.Append(' ');
            _recognizedText.Append(recognized);
        });
    }

    private async Task FinishVoiceRecognitionAsync()
    {
        if (_voiceFinalizing) return;
        _voiceFinalizing = true;
        try
        {
            await FinishVoiceRecognitionCoreAsync();
        }
        finally
        {
            _voiceFinalizing = false;
        }
    }

    private async Task FinishVoiceRecognitionCoreAsync()
    {
        try
        {
            if (_voiceStartTask is not null)
            {
                var startTask = _voiceStartTask;
                await startTask;
                _voiceStartTask = null;
            }

            var recognizer = _speechRecognizer;
            if (recognizer is null) return;
            _speechRecognizer = null;

            try
            {
                await recognizer.ContinuousRecognitionSession.StopAsync();
            }
            catch (Exception exception)
            {
                if (!_voiceCanceled)
                    ShowStatus($"Не удалось завершить распознавание: {exception.Message}");
            }
            finally
            {
                recognizer.ContinuousRecognitionSession.ResultGenerated -= OnSpeechResultGenerated;
                recognizer.Dispose();
            }

            if (_voiceCanceled) return;
            await Task.Delay(120);
            var transcript = _recognizedText.ToString().Trim();
            if (transcript.Length == 0)
            {
                ShowStatus("Речь не распознана. Попробуй ещё раз.");
                return;
            }

            var existing = Message.Text.Trim();
            Message.Text = string.Join(" ", new[] { existing, transcript }.Where(text => text.Length > 0));
            await SendMessageAsync();
        }
        finally
        {
            _voiceStartTask = null;
        }
    }

    private void ResetVoiceComposer()
    {
        _voiceHoldStarted = false;
        VoiceButton.Content = "➤";
        VoiceButton.Background = GetBrush("Magenta");
        ComposerHint.Text = GetIdleComposerHint();
        ComposerHint.Foreground = GetBrush("MutedText");
    }

    private static string GetIdleComposerHint() =>
        VoiceInputAvailable ? VoiceComposerHint : SendOnlyComposerHint;

    private void UpdateGlitchLayout()
    {
        var width = GlitchCanvas.ActualWidth;
        var height = GlitchCanvas.ActualHeight;
        ScanlinesCanvas.Children.Clear();
        for (var y = 0d; y < height; y += 5)
        {
            var scanline = new Rectangle
            {
                Width = width,
                Height = 1,
                Fill = GetBrush("PrimaryText"),
                Opacity = 0.018
            };
            Canvas.SetTop(scanline, y);
            ScanlinesCanvas.Children.Add(scanline);
        }
    }

    private void AnimateGlitchBands()
    {
        if (_backendStatusSweep.Visibility == Visibility.Visible
            && _backendStatusSweepPeriod > 0)
        {
            _backendStatusSweep.StrokeDashOffset =
                -_backendStatusSweepPeriod * (_glitchClock.Elapsed.TotalSeconds % 2.4) / 2.4;
        }

        var width = GlitchCanvas.ActualWidth;
        var height = GlitchCanvas.ActualHeight;
        if (width <= 0 || height <= 0) return;

        var elapsed = _glitchClock.Elapsed.TotalMilliseconds;
        var phase = (elapsed % 4200) / 4200;
        var cyanY = height * phase;
        var magentaY = height * ((phase + 0.38) % 1);
        CyanGlitchBand.Width = width;
        Canvas.SetLeft(CyanGlitchBand, 0);
        Canvas.SetTop(CyanGlitchBand, cyanY);
        MagentaGlitchBand.Width = width * 0.45;
        Canvas.SetLeft(MagentaGlitchBand, width * 0.55);
        Canvas.SetTop(MagentaGlitchBand, magentaY);

        var stutter = GetGlitchStutter(elapsed % 3200);
        var intensity = Math.Abs(stutter);
        var jitter = stutter * 18;
        var burstY = height * ((phase + 0.17) % 1);

        MagentaGlitchBurst.Width = width * 0.76;
        Canvas.SetLeft(MagentaGlitchBurst, width * 0.08 + jitter);
        Canvas.SetTop(MagentaGlitchBurst, burstY);
        MagentaGlitchBurst.Opacity = 0.28 * intensity;

        CyanGlitchBurst.Width = width * 0.9;
        Canvas.SetLeft(CyanGlitchBurst, width * 0.2 - jitter);
        Canvas.SetTop(CyanGlitchBurst, burstY + 5);
        CyanGlitchBurst.Opacity = 0.24 * intensity;

        WhiteGlitchBurst.Width = width * 0.3;
        Canvas.SetLeft(WhiteGlitchBurst, width * 0.56 + jitter / 2);
        Canvas.SetTop(WhiteGlitchBurst, burstY + 11);
        WhiteGlitchBurst.Opacity = 0.12 * intensity;
    }

    private static double GetGlitchStutter(double elapsedMilliseconds)
    {
        for (var index = 1; index < GlitchKeyframes.Length; index++)
        {
            var previous = GlitchKeyframes[index - 1];
            var next = GlitchKeyframes[index];
            if (elapsedMilliseconds > next.Milliseconds) continue;

            var progress = (elapsedMilliseconds - previous.Milliseconds)
                / (next.Milliseconds - previous.Milliseconds);
            return previous.Value + (next.Value - previous.Value) * progress;
        }

        return 0;
    }

    private sealed class ChatResponse
    {
        public string Response { get; init; } = string.Empty;
    }
}
