package com.jarvis.agent

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.widget.RemoteViews
import androidx.core.content.ContextCompat

/**
 * Android Ana Ekran Widget'ı (4x1 Monokrom Apex HUD Kısayol Çubuğu).
 * Uygulama tamamen kapalıyken dahi tek dokunuşla "Jarvis Uyan" sesli komutunu,
 * AI Sohbet ekranını veya Yüzen Mikro HUD'ı başlatır.
 */
class JarvisHomeWidgetProvider : AppWidgetProvider() {

    companion object {
        const val ACTION_WIDGET_WAKE_VOICE = "com.jarvis.agent.widget.WAKE_VOICE"
        const val ACTION_WIDGET_OPEN_CHAT = "com.jarvis.agent.widget.OPEN_CHAT"
        const val ACTION_WIDGET_TOGGLE_HUD = "com.jarvis.agent.widget.TOGGLE_HUD"

        fun requestUpdateAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val component = ComponentName(context, JarvisHomeWidgetProvider::class.java)
            val ids = manager.getAppWidgetIds(component)
            if (ids.isNotEmpty()) {
                val intent = Intent(context, JarvisHomeWidgetProvider::class.java).apply {
                    action = AppWidgetManager.ACTION_APPWIDGET_UPDATE
                    putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
                }
                context.sendBroadcast(intent)
            }
        }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (widgetId in appWidgetIds) {
            updateSingleWidget(context, appWidgetManager, widgetId)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_WIDGET_WAKE_VOICE -> {
                if (Settings.canDrawOverlays(context)) {
                    val hudIntent = Intent(context, FloatingHudService::class.java).apply {
                        putExtra(FloatingHudService.EXTRA_WAKE_AND_LISTEN, true)
                    }
                    ContextCompat.startForegroundService(context, hudIntent)
                } else {
                    openMainActivity(context, tab = "setup")
                }
                requestUpdateAll(context)
            }

            ACTION_WIDGET_OPEN_CHAT -> {
                openMainActivity(context, tab = "chat")
            }

            ACTION_WIDGET_TOGGLE_HUD -> {
                if (FloatingHudService.isRunning()) {
                    context.stopService(Intent(context, FloatingHudService::class.java))
                } else if (Settings.canDrawOverlays(context)) {
                    ContextCompat.startForegroundService(
                        context,
                        Intent(context, FloatingHudService::class.java)
                    )
                } else {
                    openMainActivity(context, tab = "setup")
                }
                requestUpdateAll(context)
            }
        }
    }

    private fun openMainActivity(context: Context, tab: String) {
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(MainActivity.EXTRA_OPEN_TAB, tab)
        }
        context.startActivity(launchIntent)
    }

    private fun updateSingleWidget(
        context: Context,
        appWidgetManager: AppWidgetManager,
        widgetId: Int
    ) {
        val views = RemoteViews(context.packageName, R.layout.jarvis_widget)

        val hudActive = FloatingHudService.isRunning()
        val wakeActive = WakeWordService.isRunning()
        val statusText = when {
            hudActive && wakeActive -> "HUD + Uyan Aktif"
            hudActive -> "Mikro HUD Aktif"
            wakeActive -> "\"Jarvis Uyan\" Hazır"
            else -> "Hazır · Tek Dokunuş"
        }
        views.setTextViewText(R.id.widget_status_text, statusText)
        views.setTextViewText(
            R.id.widget_btn_hud,
            if (hudActive) "HUD Kapat" else "HUD Aç"
        )

        views.setOnClickPendingIntent(
            R.id.widget_btn_voice,
            createActionPendingIntent(context, ACTION_WIDGET_WAKE_VOICE, 201)
        )
        views.setOnClickPendingIntent(
            R.id.widget_btn_chat,
            createActionPendingIntent(context, ACTION_WIDGET_OPEN_CHAT, 202)
        )
        views.setOnClickPendingIntent(
            R.id.widget_btn_hud,
            createActionPendingIntent(context, ACTION_WIDGET_TOGGLE_HUD, 203)
        )

        appWidgetManager.updateAppWidget(widgetId, views)
    }

    private fun createActionPendingIntent(
        context: Context,
        actionName: String,
        requestCode: Int
    ): PendingIntent {
        val intent = Intent(context, JarvisHomeWidgetProvider::class.java).apply {
            action = actionName
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
