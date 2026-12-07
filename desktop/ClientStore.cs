using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace Capri.Windows;

internal sealed class ConversationSummary
{
    [JsonPropertyName("id")]
    public string Id { get; init; } = string.Empty;

    [JsonPropertyName("title")]
    public string Title { get; init; } = string.Empty;

    [JsonPropertyName("created_at")]
    public string CreatedAt { get; init; } = string.Empty;

    [JsonPropertyName("updated_at")]
    public string UpdatedAt { get; init; } = string.Empty;

    [JsonIgnore]
    public string DisplayUpdatedAt =>
        DateTimeOffset.TryParse(UpdatedAt, out var updated)
            ? updated.ToLocalTime().ToString("dd.MM.yyyy HH:mm")
            : UpdatedAt;
}

internal sealed class ConversationMessage
{
    [JsonPropertyName("role")]
    public string Role { get; init; } = string.Empty;

    [JsonPropertyName("content")]
    public string Content { get; init; } = string.Empty;

    [JsonPropertyName("created_at")]
    public string CreatedAt { get; init; } = string.Empty;
}

internal sealed class ClientSettings
{
    public string Name { get; set; } = string.Empty;

    public string ServerUrl { get; set; } = "http://127.0.0.1:8000";

    public string EncryptedApiKey { get; set; } = string.Empty;
}

internal sealed class LocalConversation
{
    public ConversationSummary Summary { get; set; } = new();

    public List<ConversationMessage> Messages { get; set; } = [];
}

internal sealed class ClientStore
{
    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        PropertyNameCaseInsensitive = true,
        WriteIndented = true
    };

    private readonly string _settingsPath;
    private readonly string _conversationsPath;
    private ClientSettings _settings = new();
    private Dictionary<string, LocalConversation> _conversations = new();

    public ClientStore()
    {
        var localAppData = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
        var legacyDirectory = Path.Combine(localAppData, "Kapri AI");
        var directory = Path.Combine(localAppData, "Capri AI");
        Directory.CreateDirectory(directory);
        foreach (var fileName in new[] { "settings.json", "conversations.json" })
        {
            var oldPath = Path.Combine(legacyDirectory, fileName);
            var newPath = Path.Combine(directory, fileName);
            if (!File.Exists(newPath) && File.Exists(oldPath))
                File.Move(oldPath, newPath);
        }
        _settingsPath = Path.Combine(directory, "settings.json");
        _conversationsPath = Path.Combine(directory, "conversations.json");
    }

    public ClientSettings LoadSettings()
    {
        if (File.Exists(_settingsPath))
        {
            _settings = JsonSerializer.Deserialize<ClientSettings>(
                File.ReadAllText(_settingsPath),
                JsonOptions
            ) ?? throw new InvalidDataException("Файл настроек Capri AI повреждён.");
        }
        return new ClientSettings
        {
            Name = _settings.Name,
            ServerUrl = _settings.ServerUrl,
            EncryptedApiKey = _settings.EncryptedApiKey
        };
    }

    public string ReadApiKey() =>
        string.IsNullOrEmpty(_settings.EncryptedApiKey)
            ? string.Empty
            : Dpapi.Unprotect(_settings.EncryptedApiKey);

    public void SaveSettings(string name, string serverUrl, string apiKey)
    {
        _settings = new ClientSettings
        {
            Name = name,
            ServerUrl = serverUrl,
            EncryptedApiKey = string.IsNullOrEmpty(apiKey)
                ? string.Empty
                : Dpapi.Protect(apiKey)
        };
        WriteJsonAtomically(_settingsPath, _settings);
    }

    public List<ConversationSummary> LoadConversations()
    {
        if (!File.Exists(_conversationsPath))
        {
            _conversations = new Dictionary<string, LocalConversation>();
            return [];
        }

        _conversations = JsonSerializer.Deserialize<Dictionary<string, LocalConversation>>(
            File.ReadAllText(_conversationsPath),
            JsonOptions
        ) ?? throw new InvalidDataException("Локальная история Capri AI повреждена.");

        return _conversations.Values
            .Select(item => item.Summary)
            .OrderByDescending(item => item.UpdatedAt)
            .ToList();
    }

    public List<ConversationMessage> LoadMessages(string conversationId) =>
        _conversations.TryGetValue(conversationId, out var conversation)
            ? [.. conversation.Messages]
            : [];

    public void ReplaceConversations(IEnumerable<ConversationSummary> summaries)
    {
        var updated = new Dictionary<string, LocalConversation>();
        foreach (var summary in summaries)
        {
            _conversations.TryGetValue(summary.Id, out var existing);
            updated[summary.Id] = new LocalConversation
            {
                Summary = summary,
                Messages = existing?.Messages ?? []
            };
        }

        _conversations = updated;
        SaveConversations();
    }

    public void SaveConversation(ConversationSummary summary)
    {
        _conversations.TryGetValue(summary.Id, out var existing);
        _conversations[summary.Id] = new LocalConversation
        {
            Summary = summary,
            Messages = existing?.Messages ?? []
        };
        SaveConversations();
    }

    public void ReplaceMessages(string conversationId, List<ConversationMessage> messages)
    {
        if (!_conversations.TryGetValue(conversationId, out var conversation)) return;
        conversation.Messages = messages;
        SaveConversations();
    }

    public void AddMessage(string conversationId, string role, string content)
    {
        if (!_conversations.TryGetValue(conversationId, out var conversation)) return;
        var updatedAt = DateTimeOffset.UtcNow.ToString("O");
        conversation.Messages.Add(new ConversationMessage
        {
            Role = role,
            Content = content,
            CreatedAt = updatedAt
        });
        var title = conversation.Summary.Title;
        if (role == "user" && title == "Новый диалог")
            title = content.Length > 80 ? content[..80] : content;
        conversation.Summary = new ConversationSummary
        {
            Id = conversation.Summary.Id,
            Title = title,
            CreatedAt = conversation.Summary.CreatedAt,
            UpdatedAt = updatedAt
        };
        SaveConversations();
    }

    public void DeleteConversation(string conversationId)
    {
        _conversations.Remove(conversationId);
        SaveConversations();
    }

    private void SaveConversations() => WriteJsonAtomically(_conversationsPath, _conversations);

    private static void WriteJsonAtomically<T>(string path, T value)
    {
        var temporaryPath = $"{path}.{Guid.NewGuid():N}.tmp";
        try
        {
            File.WriteAllText(temporaryPath, JsonSerializer.Serialize(value, JsonOptions));
            File.Move(temporaryPath, path, overwrite: true);
        }
        finally
        {
            if (File.Exists(temporaryPath)) File.Delete(temporaryPath);
        }
    }

    private static class Dpapi
    {
        private const uint UiForbidden = 0x1;

        public static string Protect(string value)
        {
            var input = Encoding.UTF8.GetBytes(value);
            var encrypted = Transform(input, protect: true);
            return Convert.ToBase64String(encrypted);
        }

        public static string Unprotect(string value)
        {
            var encrypted = Convert.FromBase64String(value);
            var plaintext = Transform(encrypted, protect: false);
            try
            {
                return Encoding.UTF8.GetString(plaintext);
            }
            finally
            {
                CryptographicOperations.ZeroMemory(plaintext);
            }
        }

        private static byte[] Transform(byte[] input, bool protect)
        {
            var inputPointer = IntPtr.Zero;
            var outputBlob = default(DataBlob);
            try
            {
                inputPointer = Marshal.AllocHGlobal(input.Length);
                Marshal.Copy(input, 0, inputPointer, input.Length);
                var inputBlob = new DataBlob { Length = input.Length, Data = inputPointer };
                var succeeded = protect
                    ? CryptProtectData(
                        ref inputBlob,
                        "Capri AI API key",
                        IntPtr.Zero,
                        IntPtr.Zero,
                        IntPtr.Zero,
                        UiForbidden,
                        out outputBlob
                    )
                    : CryptUnprotectData(
                        ref inputBlob,
                        IntPtr.Zero,
                        IntPtr.Zero,
                        IntPtr.Zero,
                        IntPtr.Zero,
                        UiForbidden,
                        out outputBlob
                    );

                if (!succeeded)
                    throw new CryptographicException(Marshal.GetLastWin32Error());

                var output = new byte[outputBlob.Length];
                Marshal.Copy(outputBlob.Data, output, 0, output.Length);
                return output;
            }
            finally
            {
                CryptographicOperations.ZeroMemory(input);
                if (inputPointer != IntPtr.Zero)
                {
                    for (var index = 0; index < input.Length; index++)
                        Marshal.WriteByte(inputPointer, index, 0);
                    Marshal.FreeHGlobal(inputPointer);
                }
                if (outputBlob.Data != IntPtr.Zero) LocalFree(outputBlob.Data);
            }
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct DataBlob
        {
            public int Length;
            public IntPtr Data;
        }

        [DllImport("crypt32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool CryptProtectData(
            ref DataBlob input,
            string description,
            IntPtr optionalEntropy,
            IntPtr reserved,
            IntPtr prompt,
            uint flags,
            out DataBlob output
        );

        [DllImport("crypt32.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool CryptUnprotectData(
            ref DataBlob input,
            IntPtr description,
            IntPtr optionalEntropy,
            IntPtr reserved,
            IntPtr prompt,
            uint flags,
            out DataBlob output
        );

        [DllImport("kernel32.dll")]
        private static extern IntPtr LocalFree(IntPtr memory);
    }
}
