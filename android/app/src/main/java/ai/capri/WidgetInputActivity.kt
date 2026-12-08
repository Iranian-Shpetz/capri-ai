package ai.capri

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class WidgetInputActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)

        val preferences = encryptedPreferences(applicationContext)
        val serverUrl = preferences.getString("server_url", "").orEmpty()
        val apiKey = preferences.getString("api_key", "").orEmpty()
        val gson = Gson()

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFFFF3E9D),
                    secondary = Color(0xFF45F3E2),
                    background = Color(0xFF090A12),
                    surface = Color(0xFF111522),
                    onSurface = Color(0xFFF4F4FA)
                )
            ) {
                var message by remember { mutableStateOf("") }
                var error by remember { mutableStateOf("") }
                var sending by remember { mutableStateOf(false) }
                val scope = rememberCoroutineScope()

                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = Color(0xFF090A12)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Text("CAPRI AI", color = Color(0xFF45F3E2))
                        if (serverUrl.isBlank()) {
                            Text(
                                "Сначала укажи адрес backend в настройках Capri AI.",
                                color = Color(0xFFFF3E9D)
                            )
                            Button(
                                onClick = {
                                    startActivity(Intent(this@WidgetInputActivity, MainActivity::class.java))
                                    finish()
                                }
                            ) {
                                Text("Открыть приложение")
                            }
                        } else {
                            OutlinedTextField(
                                value = message,
                                onValueChange = { message = it },
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text("Сообщение для Капри") },
                                minLines = 3,
                                maxLines = 6
                            )
                            if (error.isNotBlank()) {
                                Text(error, color = Color(0xFFFF3E9D))
                            }
                            Button(
                                enabled = message.isNotBlank() && !sending,
                                onClick = {
                                    scope.launch {
                                        sending = true
                                        error = ""
                                        try {
                                            val conversationId =
                                                preferences.getString("conversation_id", null)
                                                    ?.takeIf(String::isNotBlank)
                                                    ?: createConversation(serverUrl, apiKey, gson)
                                                        .also {
                                                            preferences.edit()
                                                                .putString("conversation_id", it.id)
                                                                .apply()
                                                        }
                                                        .id
                                            val answer = sendMessage(
                                                serverUrl,
                                                apiKey,
                                                conversationId,
                                                message.trim(),
                                                gson
                                            )
                                            preferences.edit()
                                                .putString("widget_last_response", answer)
                                                .putString("widget_backend_status", "online")
                                                .apply()
                                            CapriWidgetProvider.updateWidgets(applicationContext)
                                            finish()
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (failure: Exception) {
                                            error = failure.message
                                                ?: "Не удалось отправить запрос."
                                            preferences.edit()
                                                .putString("widget_backend_status", "offline")
                                                .apply()
                                            CapriWidgetProvider.updateWidgets(applicationContext)
                                        } finally {
                                            sending = false
                                        }
                                    }
                                }
                            ) {
                                Text(if (sending) "Отправляю…" else "Отправить")
                            }
                        }
                    }
                }
            }
        }
    }
}
