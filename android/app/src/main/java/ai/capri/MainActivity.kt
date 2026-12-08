package ai.capri

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.content.ContextCompat
import com.google.gson.Gson
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

private val Night = Color(0xFF090A12)
private val Panel = Color(0xFF111522)
private val Magenta = Color(0xFFFF3E9D)
private val Cyan = Color(0xFF45F3E2)
private val TextPrimary = Color(0xFFF4F4FA)
private val TextMuted = Color(0xFF858BA0)
private const val BackendHealthCheckIntervalMs = 30_000L
private val messageLinkPattern = Regex(
    """\[([^\]\r\n]+)\]\((https?://[^)\s]+)\)|(https?://[^\s<>()]+)""",
    RegexOption.IGNORE_CASE
)

data class ChatMessage(val role: String, val text: String)
data class ChatRequest(val message: String, val session_id: String)
data class ChatResponse(val response: String, val session_id: String)
data class ConversationSummary(
    val id: String,
    val title: String,
    val created_at: String,
    val updated_at: String
)
data class StoredMessage(val role: String, val content: String, val created_at: String)
private data class HealthResponse(val status: String)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightNavigationBars = false
            isAppearanceLightStatusBars = false
        }
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Magenta,
                    secondary = Cyan,
                    background = Night,
                    surface = Panel,
                    onPrimary = Color.White,
                    onBackground = TextPrimary,
                    onSurface = TextPrimary
                )
            ) {
                CapriScreen()
            }
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun CapriScreen() {
    val context = LocalContext.current.applicationContext
    val preferences = remember { encryptedPreferences(context) }
    val conversationStore = remember { ConversationStore(context) }
    DisposableEffect(conversationStore) {
        onDispose { conversationStore.close() }
    }
    var userName by remember {
        mutableStateOf(preferences.getString("user_name", "").orEmpty())
    }
    var serverUrl by remember {
        mutableStateOf(preferences.getString("server_url", "").orEmpty())
    }
    var apiKey by remember {
        mutableStateOf(preferences.getString("api_key", "").orEmpty())
    }
    var message by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var showHistory by remember { mutableStateOf(false) }
    var showNamePrompt by remember { mutableStateOf(userName.isBlank()) }
    var conversationId by remember {
        mutableStateOf(preferences.getString("conversation_id", null))
    }
    val conversations = remember { mutableStateListOf<ConversationSummary>() }
    var historyLoading by remember { mutableStateOf(false) }
    var historyError by remember { mutableStateOf("") }
    var initialHistoryLoadComplete by remember { mutableStateOf(false) }
    var offlineMode by remember { mutableStateOf(false) }
    var backendConnected by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<ConversationSummary?>(null) }
    val messages = remember {
        mutableStateListOf(
            ChatMessage(
                "assistant",
                if (userName.isBlank()) {
                    "Канал открыт. Сначала познакомимся?"
                } else {
                    "На связи, $userName. Канал открыт — что у нас сегодня?"
                }
            )
        )
    }
    val scope = rememberCoroutineScope()
    val gson = remember { Gson() }

    LaunchedEffect(serverUrl, apiKey) {
        val cached = withContext(Dispatchers.IO) { conversationStore.conversations() }
        conversations.clear()
        conversations.addAll(cached)
        val preferredId = preferences.getString("conversation_id", null)
        val cachedSelected = cached.firstOrNull { it.id == preferredId } ?: cached.firstOrNull()
        if (cachedSelected != null) {
            conversationId = cachedSelected.id
            preferences.edit().putString("conversation_id", cachedSelected.id).apply()
            val cachedMessages = withContext(Dispatchers.IO) {
                conversationStore.messages(cachedSelected.id)
            }
            messages.clear()
            messages.addAll(cachedMessages.map { ChatMessage(it.role, it.content) })
            if (messages.isEmpty()) {
                messages += ChatMessage("assistant", "Новый диалог. С чего начнём?")
            }
        }

        if (serverUrl.isBlank()) {
            backendConnected = false
            offlineMode = cachedSelected != null
            if (cachedSelected != null) {
                historyError = "Сервер не настроен. Показаны сохранённые на устройстве диалоги."
            }
            initialHistoryLoadComplete = true
            return@LaunchedEffect
        }

        historyLoading = true
        backendConnected = false
        try {
            val loaded = refreshAndCacheConversations(
                serverUrl,
                apiKey,
                gson,
                conversationStore
            )
            conversations.clear()
            conversations.addAll(loaded)
            val selected = loaded.firstOrNull { it.id == preferredId } ?: loaded.firstOrNull()
            if (selected != null) {
                val transcript = fetchConversationMessages(serverUrl, apiKey, selected.id, gson)
                withContext(Dispatchers.IO) {
                    conversationStore.replaceMessages(selected.id, transcript)
                }
                conversationId = selected.id
                preferences.edit().putString("conversation_id", selected.id).apply()
                messages.clear()
                messages.addAll(transcript.map { ChatMessage(it.role, it.content) })
                if (messages.isEmpty()) {
                    messages += ChatMessage("assistant", "Новый диалог. С чего начнём?")
                }
            } else {
                val created = createAndCacheConversation(
                    serverUrl,
                    apiKey,
                    gson,
                    conversationStore
                )
                conversations.add(0, created)
                conversationId = created.id
                preferences.edit().putString("conversation_id", created.id).apply()
            }
            offlineMode = false
            backendConnected = true
            historyError = ""
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            backendConnected = false
            if (cachedSelected != null) {
                conversationId = cachedSelected.id
                preferences.edit().putString("conversation_id", cachedSelected.id).apply()
                val cachedMessages = withContext(Dispatchers.IO) {
                    conversationStore.messages(cachedSelected.id)
                }
                messages.clear()
                messages.addAll(cachedMessages.map { ChatMessage(it.role, it.content) })
                if (messages.isEmpty()) {
                    messages += ChatMessage("assistant", "Новый диалог. С чего начнём?")
                }
            } else {
                conversationId = null
                preferences.edit().remove("conversation_id").apply()
            }
            offlineMode = cachedSelected != null
            historyError = error.message ?: "Не удалось загрузить историю."
        } finally {
            historyLoading = false
            initialHistoryLoadComplete = true
        }
    }

    LaunchedEffect(serverUrl, apiKey) {
        if (serverUrl.isBlank()) {
            backendConnected = false
            return@LaunchedEffect
        }

        while (true) {
            backendConnected = try {
                checkBackendHealth(serverUrl, apiKey, gson)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            delay(BackendHealthCheckIntervalMs)
        }
    }

    LaunchedEffect(showHistory, serverUrl, apiKey, initialHistoryLoadComplete) {
        if (!showHistory || serverUrl.isBlank() || !initialHistoryLoadComplete) {
            return@LaunchedEffect
        }
        historyLoading = true
        try {
            val loaded = refreshAndCacheConversations(
                serverUrl,
                apiKey,
                gson,
                conversationStore
            )
            conversations.clear()
            conversations.addAll(loaded)
            offlineMode = false
            val cacheFailures = cacheConversationTranscripts(
                serverUrl,
                apiKey,
                gson,
                conversationStore,
                loaded
            )
            historyError = cacheFailureMessage(cacheFailures)
        } catch (error: Exception) {
            val cached = withContext(Dispatchers.IO) { conversationStore.conversations() }
            conversations.clear()
            conversations.addAll(cached)
            offlineMode = cached.isNotEmpty()
            historyError = error.message ?: "Не удалось обновить историю."
        } finally {
            historyLoading = false
        }
    }
    var recording by remember { mutableStateOf(false) }
    var voiceStatus by remember { mutableStateOf("") }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        voiceStatus = if (granted) {
            "Микрофон разрешён — удержи кнопку ещё раз."
        } else {
            "Без доступа к микрофону голосовой ввод недоступен."
        }
    }
    val voiceController = remember(context) { VoiceInputController(context) }
    DisposableEffect(voiceController) {
        onDispose {
            voiceController.cancel()
            voiceController.destroy()
        }
    }
    voiceController.onError = { error ->
        recording = false
        voiceStatus = error
    }
    val hasAudioPermission = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.RECORD_AUDIO
    ) == PackageManager.PERMISSION_GRANTED

    val submitMessage: (String) -> Unit = { submittedText ->
        val text = submittedText.trim()
        if (text.isNotBlank() && !sending) {
            val endpoint = serverUrl.trim()
            val key = apiKey.trim()
            message = ""
            sending = true
            messages += ChatMessage("user", text)
            scope.launch {
                try {
                    val activeId = conversationId ?: createAndCacheConversation(
                        endpoint,
                        key,
                        gson,
                        conversationStore
                    ).id.also {
                        conversationId = it
                        preferences.edit().putString("conversation_id", it).apply()
                    }
                    val answer = sendMessage(endpoint, key, activeId, text, gson)
                    preferences.edit()
                        .putString("widget_last_response", answer)
                        .putString("widget_backend_status", "online")
                        .apply()
                    CapriWidgetProvider.updateWidgets(context)
                    withContext(Dispatchers.IO) {
                        conversationStore.addMessage(activeId, "user", text)
                        conversationStore.addMessage(activeId, "assistant", answer)
                    }
                    messages += ChatMessage("assistant", answer)
                    offlineMode = false
                    backendConnected = true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    offlineMode = true
                    backendConnected = false
                    val detail = error.message?.takeIf { it.isNotBlank() }
                        ?: error.javaClass.simpleName
                    messages += ChatMessage(
                        "assistant",
                        "Не удалось связаться с сервером: $detail\nПроверь адрес, подключение и API-ключ."
                    )
                } finally {
                    sending = false
                }
            }
        }
    }
    voiceController.onResult = { recognizedText ->
        val existingText = message.trim()
        val textToSend = listOf(existingText, recognizedText.trim())
            .filter { it.isNotBlank() }
            .joinToString(" ")
        message = ""
        recording = false
        voiceStatus = ""
        submitMessage(textToSend)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(Color(0xFF121222), Night, Color(0xFF100B18))))
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .imePadding()
    ) {
        GlitchBackdrop()
        if (showHistory) {
            ConversationHistoryScreen(
                conversations = conversations,
                selectedId = conversationId,
                loading = historyLoading,
                error = historyError,
                onBack = { showHistory = false },
                onRefresh = {
                    scope.launch {
                        historyLoading = true
                        try {
                            val loaded = refreshAndCacheConversations(
                                serverUrl,
                                apiKey,
                                gson,
                                conversationStore
                            )
                            conversations.clear()
                            conversations.addAll(loaded)
                            offlineMode = false
                            val cacheFailures = cacheConversationTranscripts(
                                serverUrl,
                                apiKey,
                                gson,
                                conversationStore,
                                loaded
                            )
                            historyError = cacheFailureMessage(cacheFailures)
                        } catch (error: Exception) {
                            val cached = withContext(Dispatchers.IO) {
                                conversationStore.conversations()
                            }
                            conversations.clear()
                            conversations.addAll(cached)
                            offlineMode = cached.isNotEmpty()
                            historyError = error.message ?: "Не удалось обновить историю."
                        } finally {
                            historyLoading = false
                        }
                    }
                },
                onNew = {
                    scope.launch {
                        historyLoading = true
                        try {
                            val created = createAndCacheConversation(
                                serverUrl,
                                apiKey,
                                gson,
                                conversationStore
                            )
                            conversations.add(0, created)
                            conversationId = created.id
                            preferences.edit().putString("conversation_id", created.id).apply()
                            offlineMode = false
                            messages.clear()
                            messages += ChatMessage("assistant", "Новый диалог. С чего начнём?")
                            historyError = ""
                            showHistory = false
                        } catch (error: Exception) {
                            historyError = error.message ?: "Не удалось создать диалог."
                        } finally {
                            historyLoading = false
                        }
                    }
                },
                onOpen = { selected ->
                    scope.launch {
                        historyLoading = true
                        try {
                            val transcript = try {
                                fetchConversationMessages(
                                    serverUrl,
                                    apiKey,
                                    selected.id,
                                    gson
                                ).also { remoteMessages ->
                                    withContext(Dispatchers.IO) {
                                        conversationStore.replaceMessages(
                                            selected.id,
                                            remoteMessages
                                        )
                                    }
                                    offlineMode = false
                                }
                            } catch (networkError: Exception) {
                                val cachedMessages = withContext(Dispatchers.IO) {
                                    conversationStore.messages(selected.id)
                                }
                                if (cachedMessages.isEmpty()) throw networkError
                                offlineMode = true
                                historyError = "Сервер недоступен. Открыта локальная копия."
                                cachedMessages
                            }
                            conversationId = selected.id
                            preferences.edit().putString("conversation_id", selected.id).apply()
                            messages.clear()
                            messages.addAll(transcript.map { ChatMessage(it.role, it.content) })
                            if (messages.isEmpty()) {
                                messages += ChatMessage("assistant", "Новый диалог. С чего начнём?")
                            }
                            historyError = ""
                            showHistory = false
                        } catch (error: Exception) {
                            historyError = error.message ?: "Не удалось открыть диалог."
                        } finally {
                            historyLoading = false
                        }
                    }
                },
                onDelete = { pendingDelete = it }
            )
        } else if (showSettings) {
            SettingsScreen(
                userName = userName,
                serverUrl = serverUrl,
                apiKey = apiKey,
                onBack = { showSettings = false },
                onSave = { updatedName, updatedUrl, updatedKey ->
                    preferences.edit()
                        .putString("user_name", updatedName)
                        .putString("server_url", updatedUrl)
                        .putString("api_key", updatedKey)
                        .apply()
                    userName = updatedName
                    serverUrl = updatedUrl
                    apiKey = updatedKey
                    showSettings = false
                }
            )
        } else {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                CyberHeader(
                    userName = userName,
                    backendConnected = backendConnected,
                    onHistory = { showHistory = true },
                    onSettings = { showSettings = true }
                )

                if (offlineMode) {
                    Text(
                        "ЛОКАЛЬНАЯ КОПИЯ · СИНХРОНИЗАЦИЯ НЕДОСТУПНА",
                        modifier = Modifier.padding(horizontal = 18.dp),
                        color = Magenta,
                        fontSize = 9.sp,
                        letterSpacing = 0.8.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(vertical = 4.dp),
                    reverseLayout = false
                ) {
                    items(messages) { item -> MessageBubble(item, userName) }
                }

                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = when {
                            recording -> "СЛУШАЮ · СВАЙП ВВЕРХ, ЧТОБЫ ОТМЕНИТЬ"
                            voiceStatus.isNotBlank() -> voiceStatus
                            else -> "НАЖМИ — ОТПРАВИТЬ · УДЕРЖИВАЙ — ГОЛОС"
                        },
                        modifier = Modifier.padding(start = 8.dp),
                        color = if (recording) Magenta else TextMuted,
                        fontSize = 9.sp,
                        letterSpacing = 0.6.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .background(Color(0xEE111522))
                            .border(1.dp, Color(0x5545F3E2), RoundedCornerShape(18.dp))
                            .padding(7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = message,
                            onValueChange = { message = it },
                            modifier = Modifier.weight(1f),
                            placeholder = { Text("Напиши сообщение…", color = TextMuted) },
                            maxLines = 4,
                            shape = RoundedCornerShape(14.dp),
                            colors = cyberFieldColors()
                        )
                        HoldToTalkButton(
                            sending = sending,
                            recording = recording,
                            onTap = { submitMessage(message) },
                            onHoldStart = {
                                if (!hasAudioPermission) {
                                    voiceStatus = "Запрашиваю доступ к микрофону…"
                                    permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                } else if (!voiceController.start()) {
                                    if (voiceStatus.isBlank()) {
                                        voiceStatus = "Сервис распознавания речи недоступен."
                                    }
                                } else {
                                    recording = true
                                    voiceStatus = ""
                                }
                            },
                            onHoldEnd = {
                                if (recording) {
                                    voiceStatus = "Распознаю речь…"
                                    voiceController.stop()
                                }
                            },
                            onHoldCancel = {
                                if (recording) {
                                    voiceController.cancel()
                                    recording = false
                                    voiceStatus = "Голосовой ввод отменён."
                                }
                            }
                        )
                    }
                }
            }
        }

        if (showNamePrompt) {
            NamePromptDialog(
                onSave = { name ->
                    val normalizedName = name.trim()
                    preferences.edit().putString("user_name", normalizedName).apply()
                    userName = normalizedName
                    messages[0] = ChatMessage(
                        "assistant",
                        "На связи, $normalizedName. Канал открыт — что у нас сегодня?"
                    )
                    showNamePrompt = false
                }
            )
        }
        pendingDelete?.let { target ->
            AlertDialog(
                onDismissRequest = { pendingDelete = null },
                title = { Text("Удалить диалог?") },
                text = { Text("«${target.title}» будет удалён с сервера и исчезнет на всех устройствах.") },
                confirmButton = {
                    TextButton(
                        onClick = {
                            pendingDelete = null
                            scope.launch {
                                try {
                                    deleteConversation(serverUrl, apiKey, target.id)
                                    withContext(Dispatchers.IO) {
                                        conversationStore.deleteConversation(target.id)
                                    }
                                    conversations.removeAll { it.id == target.id }
                                    if (conversationId == target.id) {
                                        conversationId = null
                                        preferences.edit().remove("conversation_id").apply()
                                        messages.clear()
                                        messages += ChatMessage(
                                            "assistant",
                                            "Диалог удалён. Создай новый или выбери другой из истории."
                                        )
                                    }
                                    historyError = ""
                                } catch (error: Exception) {
                                    historyError = error.message ?: "Не удалось удалить диалог."
                                }
                            }
                        }
                    ) {
                        Text("Удалить", color = Magenta)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { pendingDelete = null }) {
                        Text("Отмена", color = TextMuted)
                    }
                },
                containerColor = Panel
            )
        }
    }
}

@Composable
private fun ConversationHistoryScreen(
    conversations: List<ConversationSummary>,
    selectedId: String?,
    loading: Boolean,
    error: String,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onNew: () -> Unit,
    onOpen: (ConversationSummary) -> Unit,
    onDelete: (ConversationSummary) -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().height(62.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = onBack) { Text("‹ ЧАТ", color = Cyan) }
            Text(
                "ИСТОРИЯ",
                modifier = Modifier.weight(1f),
                color = TextPrimary,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 2.sp
            )
            IconButton(onClick = onRefresh, enabled = !loading) {
                Text("↻", color = Cyan, fontSize = 21.sp)
            }
        }
        Button(
            onClick = onNew,
            enabled = !loading,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Magenta)
        ) {
            Text("+  НОВЫЙ ДИАЛОГ", fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
        }
        if (error.isNotBlank()) {
            Text(error, color = Color(0xFFFF9DAF), fontSize = 12.sp)
        }
        when {
            loading -> Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = Cyan)
            }
            conversations.isEmpty() -> Text(
                "Сохранённых диалогов пока нет.",
                color = TextMuted,
                modifier = Modifier.padding(12.dp)
            )
            else -> LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(conversations, key = { it.id }) { conversation ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(
                                if (conversation.id == selectedId) Color(0xFF211B2C)
                                else Color(0xDD111522)
                            )
                            .border(
                                1.dp,
                                if (conversation.id == selectedId) Color(0x99FF3E9D)
                                else Color(0x5545F3E2),
                                RoundedCornerShape(14.dp)
                            )
                            .clickable(onClick = { onOpen(conversation) })
                            .padding(start = 14.dp, end = 4.dp, top = 7.dp, bottom = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                            Text(
                                conversation.title.ifBlank { "Новый диалог" },
                                color = TextPrimary,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                "Обновлён ${conversation.updated_at.take(16)}",
                                color = TextMuted,
                                fontSize = 10.sp
                            )
                        }
                        IconButton(
                            onClick = { onDelete(conversation) },
                            enabled = !loading
                        ) {
                            Text("×", color = Magenta, fontSize = 23.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HoldToTalkButton(
    sending: Boolean,
    recording: Boolean,
    onTap: () -> Unit,
    onHoldStart: () -> Unit,
    onHoldEnd: () -> Unit,
    onHoldCancel: () -> Unit
) {
    val currentOnTap by rememberUpdatedState(onTap)
    val currentOnHoldStart by rememberUpdatedState(onHoldStart)
    val currentOnHoldEnd by rememberUpdatedState(onHoldEnd)
    val currentOnHoldCancel by rememberUpdatedState(onHoldCancel)

    Box(
        modifier = Modifier
            .size(52.dp)
            .clip(RoundedCornerShape(15.dp))
            .background(
                when {
                    sending -> Color(0xFF513048)
                    recording -> Color(0xFFB82264)
                    else -> Magenta
                }
            )
            .semantics {
                role = Role.Button
                contentDescription = when {
                    recording -> "Запись голоса. Свайп вверх для отмены."
                    else -> "Отправить сообщение. Удерживайте для голосового ввода."
                }
            }
            .pointerInput(sending) {
                if (sending) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown()
                    var releasedBeforeHold = false
                    var movedBeforeHold = false

                    val completedBeforeLongPress = withTimeoutOrNull(
                        viewConfiguration.longPressTimeoutMillis
                    ) {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                releasedBeforeHold = true
                                break
                            }
                            if ((change.position - down.position).getDistance() >
                                viewConfiguration.touchSlop
                            ) {
                                movedBeforeHold = true
                                break
                            }
                        }
                        false
                    } != null

                    if (!completedBeforeLongPress && !releasedBeforeHold && !movedBeforeHold) {
                        currentOnHoldStart()
                        val cancelDistance = 80.dp.toPx()
                        var lastY = down.position.y
                        var verticalTravel = 0f
                        var cancelled = false

                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                change.consume()
                                if (!cancelled) currentOnHoldEnd()
                                break
                            }

                            verticalTravel += change.position.y - lastY
                            lastY = change.position.y
                            if (!cancelled && verticalTravel <= -cancelDistance) {
                                cancelled = true
                                currentOnHoldCancel()
                            }
                            change.consume()
                        }
                    } else if (releasedBeforeHold && !movedBeforeHold) {
                        currentOnTap()
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        when {
            sending -> CircularProgressIndicator(
                modifier = Modifier.size(21.dp),
                color = Color.White,
                strokeWidth = 2.dp
            )
            recording -> Text("●", fontSize = 21.sp, color = Color.White)
            else -> Text("➤", fontSize = 20.sp, color = Color.White)
        }
    }
}

private class VoiceInputController(context: Context) : RecognitionListener {
    private val recognizer = if (SpeechRecognizer.isRecognitionAvailable(context)) {
        SpeechRecognizer.createSpeechRecognizer(context)
    } else {
        null
    }

    var onResult: ((String) -> Unit)? = null
    var onError: ((String) -> Unit)? = null
    private var cancelled = false

    fun start(): Boolean {
        val service = recognizer
        if (service == null) {
            onError?.invoke("На устройстве не найден сервис распознавания речи.")
            return false
        }

        return try {
            cancelled = false
            service.setRecognitionListener(this)
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            }
            service.startListening(intent)
            true
        } catch (error: Exception) {
            onError?.invoke(error.message ?: "Не удалось начать запись.")
            false
        }
    }

    fun stop() {
        recognizer?.stopListening()
    }

    fun cancel() {
        cancelled = true
        recognizer?.cancel()
    }

    fun destroy() {
        cancelled = true
        onResult = null
        onError = null
        recognizer?.destroy()
    }

    override fun onResults(results: Bundle?) {
        if (cancelled) return
        val text = results
            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull()
        if (text.isNullOrBlank()) {
            onError?.invoke("Речь не распознана. Попробуй ещё раз.")
        } else {
            onResult?.invoke(text)
        }
    }

    override fun onError(error: Int) {
        if (cancelled) return
        val message = when (error) {
            SpeechRecognizer.ERROR_AUDIO -> "Не удалось получить звук с микрофона."
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Нет разрешения на микрофон."
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Сервис распознавания недоступен по сети."
            SpeechRecognizer.ERROR_NO_MATCH,
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Речь не распознана. Попробуй ещё раз."
            else -> "Ошибка распознавания речи ($error)."
        }
        onError?.invoke(message)
    }

    override fun onReadyForSpeech(params: Bundle?) = Unit
    override fun onBeginningOfSpeech() = Unit
    override fun onRmsChanged(rmsdB: Float) = Unit
    override fun onBufferReceived(buffer: ByteArray?) = Unit
    override fun onEndOfSpeech() = Unit
    override fun onPartialResults(partialResults: Bundle?) = Unit
    override fun onEvent(eventType: Int, params: Bundle?) = Unit
}

internal fun encryptedPreferences(context: Context): SharedPreferences {
    val masterKey = MasterKey.Builder(context)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()
    return EncryptedSharedPreferences.create(
        context,
        "kapri_settings",
        masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )
}

@Composable
private fun NamePromptDialog(onSave: (String) -> Unit) {
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = {},
        title = { Text("Как к тебе обращаться?", color = TextPrimary) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                placeholder = { Text("Твоё имя или ник") },
                colors = cyberFieldColors()
            )
        },
        confirmButton = {
            TextButton(
                enabled = name.isNotBlank(),
                onClick = { onSave(name) }
            ) {
                Text("Продолжить", color = Cyan)
            }
        },
        containerColor = Panel,
        titleContentColor = TextPrimary,
        textContentColor = TextMuted
    )
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun SettingsScreen(
    userName: String,
    serverUrl: String,
    apiKey: String,
    onBack: () -> Unit,
    onSave: (String, String, String) -> Unit
) {
    var editedName by remember(userName) { mutableStateOf(userName) }
    var editedUrl by remember(serverUrl) { mutableStateOf(serverUrl) }
    var editedKey by remember(apiKey) { mutableStateOf(apiKey) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().height(64.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = onBack) { Text("‹  ЧАТ", color = Cyan) }
            Text(
                "НАСТРОЙКИ",
                modifier = Modifier.weight(1f),
                color = TextPrimary,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 2.sp
            )
        }
        Text(
            "ПРОФИЛЬ И СОЕДИНЕНИЕ",
            color = Magenta,
            fontSize = 10.sp,
            letterSpacing = 2.sp,
            fontWeight = FontWeight.Bold
        )
        OutlinedTextField(
            value = editedName,
            onValueChange = { editedName = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("Как к тебе обращаться") },
            placeholder = { Text("Имя или ник") },
            shape = RoundedCornerShape(12.dp),
            colors = cyberFieldColors()
        )
        OutlinedTextField(
            value = editedUrl,
            onValueChange = { editedUrl = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("Адрес сервера на ПК") },
            placeholder = { Text("http://адрес-ПК:8000") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            shape = RoundedCornerShape(12.dp),
            colors = cyberFieldColors()
        )
        OutlinedTextField(
            value = editedKey,
            onValueChange = { editedKey = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("API-ключ") },
            placeholder = { Text("Вставьте ключ доступа") },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            shape = RoundedCornerShape(12.dp),
            colors = cyberFieldColors()
        )
        Text(
            "Адрес, имя и ключ сохраняются на этом устройстве. Ключ хранится в зашифрованном виде.",
            color = TextMuted,
            fontSize = 12.sp,
            lineHeight = 18.sp
        )
        Button(
            enabled = editedName.isNotBlank(),
            onClick = { onSave(editedName.trim(), editedUrl.trim(), editedKey) },
            modifier = Modifier.fillMaxWidth().height(50.dp),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Magenta)
        ) {
            Text("СОХРАНИТЬ", fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
        }
    }
}

@Composable
private fun cyberFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = TextPrimary,
    unfocusedTextColor = TextPrimary,
    focusedBorderColor = Cyan,
    unfocusedBorderColor = Color(0x554F5A70),
    focusedLabelColor = Cyan,
    unfocusedLabelColor = TextMuted,
    cursorColor = Magenta,
    focusedContainerColor = Color(0xFF0C101A),
    unfocusedContainerColor = Color(0xFF0C101A)
)

@Composable
private fun CyberHeader(
    userName: String,
    backendConnected: Boolean,
    onHistory: () -> Unit,
    onSettings: () -> Unit
) {
    val connectionColor = if (backendConnected) Cyan else TextMuted
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 18.dp, end = 10.dp, top = 8.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(Modifier.weight(1f)) {
            Box {
                Text(
                    "CAPRI AI",
                    modifier = Modifier.offset(x = 2.dp, y = 1.dp),
                    color = Magenta.copy(alpha = 0.75f),
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Black,
                    letterSpacing = 3.sp
                )
                Text(
                    "CAPRI AI",
                    color = TextPrimary,
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Black,
                    letterSpacing = 3.sp
                )
            }
            Text(
                if (userName.isBlank()) "A I   //   ЛИЧНЫЙ КАНАЛ" else "НА СВЯЗИ, ${userName.uppercase()}",
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = TextMuted,
                fontSize = 8.sp,
                letterSpacing = 1.sp,
                fontWeight = FontWeight.Bold
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onHistory, modifier = Modifier.size(40.dp)) {
                Text("☷", color = Cyan, fontSize = 20.sp)
            }
            Box(contentAlignment = Alignment.Center) {
                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(connectionColor.copy(alpha = 0.2f))
                        .border(1.dp, connectionColor.copy(alpha = 0.55f), CircleShape)
                        .padding(horizontal = 9.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(Modifier.size(6.dp).clip(CircleShape).background(connectionColor))
                    Text(
                        if (backendConnected) "BACKEND" else "LOCAL",
                        color = connectionColor,
                        fontSize = 8.sp,
                        letterSpacing = 1.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                if (backendConnected) RotatingStatusBorder()
            }
            IconButton(onClick = onSettings, modifier = Modifier.size(42.dp)) {
                Text("⚙", color = Cyan, fontSize = 20.sp)
            }
        }
    }
}

@Composable
private fun BoxScope.RotatingStatusBorder() {
    val transition = rememberInfiniteTransition(label = "status-border")
    val progress by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2400, easing = LinearEasing)
        ),
        label = "status-border-progress"
    )

    Canvas(Modifier.matchParentSize()) {
        val strokeWidth = 2.dp.toPx()
        val width = size.width - strokeWidth
        val height = size.height - strokeWidth
        if (width <= height) return@Canvas

        val perimeter = 2 * (width - height) + Math.PI.toFloat() * height
        val segmentLength = perimeter * 0.5f
        drawRoundRect(
            color = Magenta,
            topLeft = Offset(strokeWidth / 2, strokeWidth / 2),
            size = Size(width, height),
            cornerRadius = CornerRadius(height / 2, height / 2),
            style = Stroke(
                width = strokeWidth,
                pathEffect = PathEffect.dashPathEffect(
                    floatArrayOf(segmentLength, perimeter - segmentLength),
                    -progress * perimeter
                )
            )
        )
    }
}

@Composable
private fun MessageBubble(item: ChatMessage, userName: String) {
    val isUser = item.role == "user"
    var visible by remember(item) { mutableStateOf(false) }
    val jitterOffset = with(LocalDensity.current) {
        if (isUser) 3.dp.roundToPx() else (-3).dp.roundToPx()
    }
    LaunchedEffect(item) { visible = true }
    AnimatedVisibility(
        visible = visible,
        enter = slideInHorizontally(
            initialOffsetX = { width -> if (isUser) width / 8 else -width / 8 },
            animationSpec = keyframes {
                durationMillis = 230
                IntOffset(jitterOffset, 0) at 60
                IntOffset(-jitterOffset / 2, 0) at 95
                IntOffset.Zero at 135
            }
        ) + fadeIn(tween(durationMillis = 105))
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth(0.88f)
                    .clip(
                        RoundedCornerShape(
                            topStart = 16.dp,
                            topEnd = 16.dp,
                            bottomEnd = if (isUser) 4.dp else 16.dp,
                            bottomStart = if (isUser) 16.dp else 4.dp
                        )
                    )
                    .background(if (isUser) Color(0xFF291B32) else Color(0xEE111522))
                    .border(
                        1.dp,
                        if (isUser) Color(0x77FF3E9D) else Color(0x6645F3E2),
                        RoundedCornerShape(16.dp)
                    )
                    .padding(horizontal = 14.dp, vertical = 11.dp)
            ) {
                Text(
                    if (isUser) userName.ifBlank { "ПОЛЬЗОВАТЕЛЬ" }.uppercase() else "CAPRI AI",
                    color = if (isUser) Magenta else Cyan,
                    fontSize = 9.sp,
                    letterSpacing = 1.5.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(5.dp))
                val uriHandler = LocalUriHandler.current
                val linkedText = remember(item.text, uriHandler) {
                    linkifyMessage(item.text) { uriHandler.openUri(it) }
                }
                Text(linkedText, color = TextPrimary, fontSize = 14.sp, lineHeight = 20.sp)
            }
        }
    }
}

private fun linkifyMessage(text: String, openUrl: (String) -> Unit) = buildAnnotatedString {
    var offset = 0
    messageLinkPattern.findAll(text).forEach { match ->
        append(text.substring(offset, match.range.first))
        val rawUrl = match.groups[2]?.value ?: match.groups[3]?.value.orEmpty()
        val url = rawUrl.trimEnd('.', ',', '!', '?', ':', ';')
        val uri = Uri.parse(url)
        if (uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrBlank()) {
            val label = match.groups[1]?.value ?: url
            withLink(
                LinkAnnotation.Url(
                    url = url,
                    styles = TextLinkStyles(
                        style = SpanStyle(
                            color = Cyan,
                            textDecoration = TextDecoration.Underline
                        )
                    ),
                    linkInteractionListener = { openUrl(url) }
                )
            ) {
                append(label)
            }
            append(rawUrl.substring(url.length))
        } else {
            append(match.value)
        }
        offset = match.range.last + 1
    }
    append(text.substring(offset))
}

@Composable
private fun GlitchBackdrop() {
    val transition = rememberInfiniteTransition(label = "glitch")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 4200, easing = LinearEasing)
        ),
        label = "scan"
    )
    val stutter by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = keyframes {
                durationMillis = 3200
                0f at 0
                0f at 470
                1f at 490
                (-0.65f) at 520
                0.35f at 550
                0f at 580
                0f at 1280
                (-1f) at 1300
                0.55f at 1330
                0f at 1360
                0f at 2310
                0.8f at 2330
                (-0.45f) at 2360
                0f at 2390
                0f at 3200
            }
        ),
        label = "stutter"
    )
    Canvas(Modifier.fillMaxSize()) {
        var y = 0f
        while (y < size.height) {
            drawLine(
                color = Color.White.copy(alpha = 0.018f),
                start = Offset(0f, y),
                end = Offset(size.width, y),
                strokeWidth = 1f
            )
            y += 5.dp.toPx()
        }
        val scanY = size.height * phase
        drawLine(
            color = Cyan.copy(alpha = 0.16f),
            start = Offset(0f, scanY),
            end = Offset(size.width, scanY),
            strokeWidth = 1.dp.toPx(),
            cap = StrokeCap.Square
        )
        val glitchY = size.height * ((phase + 0.38f) % 1f)
        drawLine(
            color = Magenta.copy(alpha = 0.14f),
            start = Offset(size.width * 0.55f, glitchY),
            end = Offset(size.width, glitchY),
            strokeWidth = 2.dp.toPx(),
            cap = StrokeCap.Square
        )
        val intensity = kotlin.math.abs(stutter)
        if (intensity > 0.01f) {
            val jitter = stutter * 18.dp.toPx()
            val burstY = size.height * ((phase + 0.17f) % 1f)
            drawRect(
                color = Magenta.copy(alpha = 0.28f * intensity),
                topLeft = Offset(size.width * 0.08f + jitter, burstY),
                size = Size(size.width * 0.76f, 2.dp.toPx())
            )
            drawRect(
                color = Cyan.copy(alpha = 0.24f * intensity),
                topLeft = Offset(size.width * 0.2f - jitter, burstY + 5.dp.toPx()),
                size = Size(size.width * 0.9f, 1.dp.toPx())
            )
            drawRect(
                color = Color.White.copy(alpha = 0.12f * intensity),
                topLeft = Offset(size.width * 0.56f + jitter / 2, burstY + 11.dp.toPx()),
                size = Size(size.width * 0.3f, 3.dp.toPx())
            )
        }
    }
}

private val httpClient: OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(300, TimeUnit.SECONDS)
    .writeTimeout(30, TimeUnit.SECONDS)
    .build()

private suspend fun checkBackendHealth(
    serverUrl: String,
    apiKey: String,
    gson: Gson
): Boolean = withContext(Dispatchers.IO) {
    val request = Request.Builder()
        .url("${serverUrl.trimEnd('/')}/api/health")
        .header("X-API-Key", apiKey)
        .get()
        .build()
    val call = httpClient.newCall(request)
    call.timeout().timeout(5, TimeUnit.SECONDS)

    call.execute().use { response ->
        if (!response.isSuccessful) return@withContext false
        val health = gson.fromJson(response.body?.string().orEmpty(), HealthResponse::class.java)
        health?.status == "ok"
    }
}

private suspend fun cacheConversationTranscripts(
    serverUrl: String,
    apiKey: String,
    gson: Gson,
    store: ConversationStore,
    conversations: List<ConversationSummary>
): List<String> = coroutineScope {
    val semaphore = Semaphore(4)
    conversations.map { conversation ->
        async {
            semaphore.withPermit {
                try {
                    val transcript = fetchConversationMessages(
                        serverUrl,
                        apiKey,
                        conversation.id,
                        gson
                    )
                    withContext(Dispatchers.IO) {
                        store.replaceMessages(conversation.id, transcript)
                    }
                    null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    conversation.title.ifBlank { conversation.id }
                }
            }
        }
    }.awaitAll().filterNotNull()
}

private fun cacheFailureMessage(failures: List<String>): String {
    if (failures.isEmpty()) return ""
    val sample = failures.take(2).joinToString(", ")
    return "Не удалось сохранить локально диалогов: ${failures.size} ($sample)."
}

private suspend fun refreshAndCacheConversations(
    serverUrl: String,
    apiKey: String,
    gson: Gson,
    store: ConversationStore
): List<ConversationSummary> {
    val loaded = fetchConversations(serverUrl, apiKey, gson)
    withContext(Dispatchers.IO) { store.replaceConversations(loaded) }
    return loaded
}

private suspend fun createAndCacheConversation(
    serverUrl: String,
    apiKey: String,
    gson: Gson,
    store: ConversationStore
): ConversationSummary {
    val created = createConversation(serverUrl, apiKey, gson)
    withContext(Dispatchers.IO) { store.saveConversation(created) }
    return created
}

internal suspend fun sendMessage(
    serverUrl: String,
    apiKey: String,
    sessionId: String,
    text: String,
    gson: Gson
): String = withContext(Dispatchers.IO) {
    require(serverUrl.isNotBlank()) { "Сначала укажи адрес сервера." }
    val json = gson.toJson(ChatRequest(text, sessionId))
    val body = json.toRequestBody("application/json".toMediaType())
    val request = Request.Builder()
        .url("${serverUrl.trimEnd('/')}/api/chat")
        .header("X-API-Key", apiKey)
        .post(body)
        .build()

    httpClient.newCall(request).execute().use { response ->
        val responseBody = response.body?.string().orEmpty()
        if (!response.isSuccessful) {
            throw IllegalStateException(
                "Сервер ответил ${response.code}: ${responseBody.take(400)}"
            )
        }
        val answer = gson.fromJson(responseBody, ChatResponse::class.java)?.response
        answer?.takeIf { it.isNotBlank() } ?: "Сервер вернул пустой ответ."
    }
}

private suspend fun fetchConversations(
    serverUrl: String,
    apiKey: String,
    gson: Gson
): List<ConversationSummary> {
    val body = conversationApiRequest(serverUrl, apiKey, "/api/conversations", "GET")
    return gson.fromJson(body, Array<ConversationSummary>::class.java)?.toList().orEmpty()
}

internal suspend fun createConversation(
    serverUrl: String,
    apiKey: String,
    gson: Gson
): ConversationSummary {
    val body = conversationApiRequest(serverUrl, apiKey, "/api/conversations", "POST")
    return gson.fromJson(body, ConversationSummary::class.java)
        ?: error("Сервер вернул некорректный диалог.")
}

private suspend fun fetchConversationMessages(
    serverUrl: String,
    apiKey: String,
    conversationId: String,
    gson: Gson
): List<StoredMessage> {
    val body = conversationApiRequest(
        serverUrl,
        apiKey,
        "/api/conversations/$conversationId/messages",
        "GET"
    )
    return gson.fromJson(body, Array<StoredMessage>::class.java)?.toList().orEmpty()
}

private suspend fun deleteConversation(
    serverUrl: String,
    apiKey: String,
    conversationId: String
) {
    conversationApiRequest(
        serverUrl,
        apiKey,
        "/api/conversations/$conversationId",
        "DELETE"
    )
}

private suspend fun conversationApiRequest(
    serverUrl: String,
    apiKey: String,
    path: String,
    method: String
): String = withContext(Dispatchers.IO) {
    require(serverUrl.isNotBlank()) { "Сначала укажи адрес сервера в настройках." }
    val builder = Request.Builder()
        .url("${serverUrl.trimEnd('/')}$path")
        .header("X-API-Key", apiKey)
    when (method) {
        "GET" -> builder.get()
        "POST" -> builder.post(ByteArray(0).toRequestBody("application/json".toMediaType()))
        "DELETE" -> builder.delete()
        else -> error("Неподдерживаемый метод API.")
    }

    httpClient.newCall(builder.build()).execute().use { response ->
        val responseBody = response.body?.string().orEmpty()
        if (!response.isSuccessful) {
            throw IllegalStateException("Сервер ответил ${response.code}: ${responseBody.take(400)}")
        }
        responseBody
    }
}
