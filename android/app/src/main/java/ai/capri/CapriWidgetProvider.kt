package ai.capri

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.RemoteViews
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class CapriWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        appWidgetIds.forEach { updateWidget(context, appWidgetManager, it) }

        val pendingResult = goAsync()
        statusExecutor.execute {
            try {
                refreshBackendStatus(context)
                updateWidgets(context)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "CapriWidget"
        private const val STATUS_ONLINE = "online"
        private const val STATUS_OFFLINE = "offline"
        private const val STATUS_SETUP = "setup"
        private val statusExecutor = Executors.newSingleThreadExecutor()

        internal fun updateWidgets(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val component = ComponentName(context, CapriWidgetProvider::class.java)
            manager.getAppWidgetIds(component).forEach { id ->
                updateWidget(context, manager, id)
            }
        }

        private fun updateWidget(
            context: Context,
            manager: AppWidgetManager,
            appWidgetId: Int
        ) {
            val preferences = encryptedPreferences(context)
            val views = RemoteViews(context.packageName, R.layout.widget_capri)
            val answer = preferences.getString("widget_last_response", null)
                ?.takeIf(String::isNotBlank)
                ?: context.getString(R.string.widget_default_response)
            val serverUrl = preferences.getString("server_url", "").orEmpty()
            val status = when {
                serverUrl.isBlank() -> STATUS_SETUP
                else -> preferences.getString("widget_backend_status", STATUS_OFFLINE)
            }

            views.setTextViewText(R.id.widget_response, answer)
            views.setTextViewText(
                R.id.widget_status_text,
                when (status) {
                    STATUS_ONLINE -> "ONLINE"
                    STATUS_SETUP -> "SETUP"
                    else -> "OFFLINE"
                }
            )
            val statusColor =
                if (status == STATUS_ONLINE) 0xFF45F3E2.toInt() else 0xFFFF3E9D.toInt()
            views.setTextColor(R.id.widget_status_dot, statusColor)
            views.setTextColor(R.id.widget_status_text, statusColor)

            val openAppIntent = PendingIntent.getActivity(
                context,
                appWidgetId,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val composeIntent = PendingIntent.getActivity(
                context,
                appWidgetId + 100_000,
                Intent(context, WidgetInputActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_status, openAppIntent)
            views.setOnClickPendingIntent(R.id.widget_response, openAppIntent)
            views.setOnClickPendingIntent(R.id.widget_input, composeIntent)
            views.setOnClickPendingIntent(R.id.widget_send, composeIntent)
            manager.updateAppWidget(appWidgetId, views)
        }

        private fun refreshBackendStatus(context: Context) {
            val preferences = encryptedPreferences(context)
            val serverUrl = preferences.getString("server_url", "").orEmpty().trimEnd('/')
            if (serverUrl.isBlank()) {
                preferences.edit().putString("widget_backend_status", STATUS_SETUP).apply()
                return
            }

            val apiKey = preferences.getString("api_key", "").orEmpty()
            val connection = URL("$serverUrl/api/health").openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 5_000
                connection.readTimeout = 5_000
                connection.setRequestProperty("X-API-Key", apiKey)
                val response = connection.responseCode
                val body = if (response in 200..299) {
                    connection.inputStream.bufferedReader().use { it.readText() }
                } else {
                    ""
                }
                val online = response in 200..299 &&
                    Regex("\"status\"\\s*:\\s*\"ok\"").containsMatchIn(body)
                preferences.edit()
                    .putString(
                        "widget_backend_status",
                        if (online) STATUS_ONLINE else STATUS_OFFLINE
                    )
                    .apply()
            } catch (error: IOException) {
                preferences.edit().putString("widget_backend_status", STATUS_OFFLINE).apply()
                Log.w(TAG, "Backend status check failed", error)
            } finally {
                connection.disconnect()
            }
        }
    }
}
