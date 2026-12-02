package ai.capri

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.UUID

data class ChatMessage(val role: String, val text: String)
data class ChatRequest(val message: String, val session_id: String)
data class ChatResponse(val response: String, val session_id: String)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                CapriScreen()
            }
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun CapriScreen() {
    var serverUrl by remember { mutableStateOf("http://100.64.0.1:8000") }
    var apiKey by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    val sessionId = remember { UUID.randomUUID().toString() }
    val messages = remember { mutableStateListOf<ChatMessage>() }
    val scope = rememberCoroutineScope()
    val gson = remember { Gson() }

    Scaffold(
        topBar = { TopAppBar(title = { Text("Капри") }) }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(12.dp)) {
            OutlinedTextField(
                value = serverUrl,
                onValueChange = { serverUrl = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Адрес сервера") }
            )
            OutlinedTextField(
                value = apiKey,
                onValueChange = { apiKey = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("API-ключ") }
            )

            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(messages) { item ->
                    Card(
                        modifier = Modifier.fillMaxWidth(
                            if (item.role == "user") 0.88f else 0.92f
                        )
                    ) {
                        Text(item.text, modifier = Modifier.padding(12.dp))
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = message,
                    onValueChange = { message = it },
                    modifier = Modifier.weight(1f),
                    label = { Text("Сообщение") }
                )
                Button(
                    enabled = !sending && message.isNotBlank(),
                    onClick = {
                        val text = message.trim()
                        message = ""
                        sending = true
                        messages += ChatMessage("user", text)
                        scope.launch {
                            val answer = sendMessage(serverUrl, apiKey, sessionId, text, gson)
                            messages += ChatMessage("assistant", answer)
                            sending = false
                        }
                    }
                ) {
                    Text("Отправить")
                }
            }
        }
    }
}

private suspend fun sendMessage(
    serverUrl: String,
    apiKey: String,
    sessionId: String,
    text: String,
    gson: Gson
): String = withContext(Dispatchers.IO) {
    val json = gson.toJson(ChatRequest(text, sessionId))
    val body = json.toRequestBody("application/json".toMediaType())
    val request = Request.Builder()
        .url("${serverUrl.trimEnd('/')}/api/chat")
        .header("X-API-Key", apiKey)
        .post(body)
        .build()

    OkHttpClient().newCall(request).execute().use { response ->
        val responseBody = response.body?.string().orEmpty()
        if (!response.isSuccessful) return@use "Ошибка ${response.code}: $responseBody"
        gson.fromJson(responseBody, ChatResponse::class.java).response
    }
}
