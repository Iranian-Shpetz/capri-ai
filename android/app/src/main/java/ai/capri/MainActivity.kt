package ai.capri

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.UUID
import java.util.concurrent.TimeUnit

private val Night = Color(0xFF090A12)
private val Panel = Color(0xFF111522)
private val Magenta = Color(0xFFFF3E9D)
private val Cyan = Color(0xFF45F3E2)
private val TextPrimary = Color(0xFFF4F4FA)
private val TextMuted = Color(0xFF858BA0)

data class ChatMessage(val role: String, val text: String)
data class ChatRequest(val message: String, val session_id: String)
data class ChatResponse(val response: String, val session_id: String)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
    var serverUrl by remember { mutableStateOf("") }
    var apiKey by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    val sessionId = remember { UUID.randomUUID().toString() }
    val messages = remember {
        mutableStateListOf(
            ChatMessage(
                "assistant",
                "Канал открыт. Укажи адрес своего сервера и ключ — дальше разберёмся."
            )
        )
    }
    val scope = rememberCoroutineScope()
    val gson = remember { Gson() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(Color(0xFF121222), Night, Color(0xFF100B18))))
    ) {
        GlitchBackdrop()
        Scaffold(
            containerColor = Color.Transparent,
            topBar = { CyberHeader() }
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Card(
                    modifier = Modifier.fillMaxWidth().border(
                        1.dp, Color(0x3345F3E2), RoundedCornerShape(18.dp)
                    ),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xDD111522))
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            "ПОДКЛЮЧЕНИЕ К УЗЛУ",
                            color = Cyan,
                            fontSize = 10.sp,
                            letterSpacing = 2.sp,
                            fontWeight = FontWeight.Bold
                        )
                        OutlinedTextField(
                            value = serverUrl,
                            onValueChange = { serverUrl = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            placeholder = { Text("http://адрес-ПК:8000") },
                            label = { Text("Адрес сервера") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                            shape = RoundedCornerShape(12.dp),
                            colors = cyberFieldColors()
                        )
                        OutlinedTextField(
                            value = apiKey,
                            onValueChange = { apiKey = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            placeholder = { Text("Вставьте API-ключ") },
                            label = { Text("Ключ доступа") },
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            shape = RoundedCornerShape(12.dp),
                            colors = cyberFieldColors()
                        )
                    }
                }

                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(vertical = 4.dp)
                ) {
                    items(messages) { item -> MessageBubble(item) }
                }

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
                    Button(
                        enabled = !sending && message.isNotBlank(),
                        onClick = {
                            val text = message.trim()
                            val endpoint = serverUrl.trim()
                            val key = apiKey.trim()
                            message = ""
                            sending = true
                            messages += ChatMessage("user", text)
                            scope.launch {
                                try {
                                    val answer = sendMessage(endpoint, key, sessionId, text, gson)
                                    messages += ChatMessage("assistant", answer)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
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
                        },
                        modifier = Modifier.size(52.dp),
                        shape = RoundedCornerShape(15.dp),
                        contentPadding = PaddingValues(0.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Magenta,
                            disabledContainerColor = Color(0xFF513048)
                        )
                    ) {
                        if (sending) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(21.dp),
                                color = Color.White,
                                strokeWidth = 2.dp
                            )
                        } else {
                            Text("➤", fontSize = 20.sp, color = Color.White)
                        }
                    }
                }
            }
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
private fun CyberHeader() {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column {
            Box {
                Text(
                    "KAPRI",
                    modifier = Modifier.offset(x = 2.dp, y = 1.dp),
                    color = Magenta.copy(alpha = 0.75f),
                    fontSize = 30.sp,
                    fontWeight = FontWeight.Black,
                    letterSpacing = 5.sp
                )
                Text(
                    "KAPRI",
                    color = TextPrimary,
                    fontSize = 30.sp,
                    fontWeight = FontWeight.Black,
                    letterSpacing = 5.sp
                )
            }
            Text(
                "A I   //   ЛИЧНЫЙ КАНАЛ",
                color = TextMuted,
                fontSize = 9.sp,
                letterSpacing = 2.sp,
                fontWeight = FontWeight.Bold
            )
        }
        Row(
            modifier = Modifier
                .clip(CircleShape)
                .background(Color(0x3322D6B2))
                .border(1.dp, Color(0x8851E7C7), CircleShape)
                .padding(horizontal = 11.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Box(Modifier.size(7.dp).clip(CircleShape).background(Cyan))
            Text("ЛОКАЛЬНЫЙ РЕЖИМ", color = Cyan, fontSize = 9.sp, letterSpacing = 1.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun MessageBubble(item: ChatMessage) {
    val isUser = item.role == "user"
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
                if (isUser) "ТЫ" else "KAPRI AI",
                color = if (isUser) Magenta else Cyan,
                fontSize = 9.sp,
                letterSpacing = 1.5.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(5.dp))
            Text(item.text, color = TextPrimary, fontSize = 14.sp, lineHeight = 20.sp)
        }
    }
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
    }
}

private val httpClient: OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(300, TimeUnit.SECONDS)
    .writeTimeout(30, TimeUnit.SECONDS)
    .build()

private suspend fun sendMessage(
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
            return@use "Сервер ответил ${response.code}: ${responseBody.take(400)}"
        }
        val answer = gson.fromJson(responseBody, ChatResponse::class.java)?.response
        answer?.takeIf { it.isNotBlank() } ?: "Сервер вернул пустой ответ."
    }
}
