package com.jarvis.agent

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * Uygulama tamamen kapalıyken dahi arka planda çalışan "Jarvis Uyan" sesli uyandırma servisi.
 * Foreground Service (microphone) + START_STICKY ile sistem tarafından ayakta tutulur.
 * TTS konuşurken veya aktif komut dinlenirken çakışmayı önlemek için otomatik duraklatılır.
 */
class WakeWordService : Service() {

    companion object {
        private const val CHANNEL_ID = "jarvis_wake_word"
        private const val NOTIFICATION_ID = 1003
        private const val PREFS_NAME = "jarvis_prefs"
        private const val KEY_WAKE_ENABLED = "wake_word_enabled"

        @Volatile
        var instance: WakeWordService? = null
            private set

        @Volatile
        private var pausedByActiveAudio: Boolean = false

        fun isRunning(): Boolean = instance != null

        fun setEnabledInPrefs(context: Context, enabled: Boolean) {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_WAKE_ENABLED, enabled)
                .apply()
        }

        fun isEnabledInPrefs(context: Context): Boolean {
            return context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_WAKE_ENABLED, false)
        }

        fun setPaused(paused: Boolean) {
            pausedByActiveAudio = paused
            instance?.onPauseStateChanged(paused)
        }

        /**
         * Türkçe ses tanıma çıktısında uyandırma kelimesini tespit eder ve
         * varsa devamındaki zincirleme komutu ayırır.
         * Örn: "Jarvis uyan YouTube'da Enes Batur'un bir videosunu aç" -> Pair(true, "YouTube'da Enes Batur'un bir videosunu aç")
         */
        fun parseWakePhrase(rawTranscript: String): Pair<Boolean, String> {
            val cleaned = rawTranscript.trim()
            if (cleaned.isEmpty()) return Pair(false, "")
            val lower = cleaned.lowercase(Locale("tr", "TR"))

            val wakePatterns = listOf(
                Regex("^(?:hey\\s+|merhaba\\s+)?(?:jarvis|carvis|yarvis)\\s+uyan[,\\.\\s]*", RegexOption.IGNORE_CASE),
                Regex("^uyan\\s+(?:jarvis|carvis|yarvis)[,\\.\\s]*", RegexOption.IGNORE_CASE),
                Regex("^(?:hey|merhaba|selam)\\s+(?:jarvis|carvis|yarvis)[,\\.\\s]*", RegexOption.IGNORE_CASE),
                Regex("^(?:jarvis|carvis|yarvis)[,\\.\\s]*", RegexOption.IGNORE_CASE)
            )

            for (pattern in wakePatterns) {
                val match = pattern.find(cleaned)
                if (match != null) {
                    val remainder = cleaned.substring(match.range.last + 1).trim()
                    return Pair(true, remainder)
                }
            }

            if (lower.contains("jarvis uyan") || lower.contains("uyan jarvis") || lower.contains("hey jarvis")) {
                val idx = lower.indexOf("jarvis")
                val remainder = cleaned.substring((idx + 6).coerceAtMost(cleaned.length))
                    .replace(Regex("^\\s*uyan[,\\.\\s]*", RegexOption.IGNORE_CASE), "")
                    .trim()
                return Pair(true, remainder)
            }

            return Pair(false, "")
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var isListening = false
    private var isDestroyed = false
    private var consecutiveErrors = 0

    private val restartRunnable = Runnable {
        if (!isDestroyed && !pausedByActiveAudio) {
            startWakeListeningInternal()
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        isDestroyed = false
        setEnabledInPrefs(this, true)
        createNotificationChannel()
        startWakeForeground()
        scheduleListening(delayMs = 400L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!pausedByActiveAudio && !isListening) {
            scheduleListening(delayMs = 300L)
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isDestroyed = true
        mainHandler.removeCallbacks(restartRunnable)
        destroyRecognizer()
        instance = null
        super.onDestroy()
    }

    private fun onPauseStateChanged(paused: Boolean) {
        mainHandler.post {
            mainHandler.removeCallbacks(restartRunnable)
            if (paused) {
                destroyRecognizer()
            } else if (!isDestroyed) {
                scheduleListening(delayMs = 700L)
            }
        }
    }

    private fun scheduleListening(delayMs: Long) {
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.postDelayed(restartRunnable, delayMs)
    }

    private fun startWakeListeningInternal() {
        if (isDestroyed || pausedByActiveAudio) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            stopSelf()
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            return
        }

        destroyRecognizer()

        val sr = SpeechRecognizer.createSpeechRecognizer(this)
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                isListening = true
            }

            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit

            override fun onEndOfSpeech() {
                isListening = false
            }

            override fun onError(error: Int) {
                isListening = false
                consecutiveErrors = (consecutiveErrors + 1).coerceAtMost(6)
                val backoffMs = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 600L
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 1500L
                    else -> (900L * consecutiveErrors).coerceAtMost(5000L)
                }
                if (!isDestroyed && !pausedByActiveAudio) {
                    scheduleListening(backoffMs)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val partial = matches?.firstOrNull().orEmpty()
                val (woke, remainder) = parseWakePhrase(partial)
                if (woke && remainder.isEmpty()) {
                    // Tek başına "Jarvis uyan" duyulduğunda hemen yanıt ver
                    consecutiveErrors = 0
                    triggerJarvisWake(chainedCommand = "")
                }
            }

            override fun onResults(results: Bundle?) {
                isListening = false
                consecutiveErrors = 0
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val fullText = matches?.firstOrNull().orEmpty()
                val (woke, remainder) = parseWakePhrase(fullText)
                if (woke) {
                    triggerJarvisWake(chainedCommand = remainder)
                } else if (!isDestroyed && !pausedByActiveAudio) {
                    scheduleListening(450L)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "tr-TR")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "tr-TR")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }

        recognizer = sr
        runCatching { sr.startListening(intent) }.onFailure {
            scheduleListening(2000L)
        }
    }

    private fun triggerJarvisWake(chainedCommand: String) {
        pausedByActiveAudio = true
        destroyRecognizer()

        if (Settings.canDrawOverlays(this)) {
            val hudIntent = Intent(this, FloatingHudService::class.java).apply {
                if (chainedCommand.isNotEmpty()) {
                    putExtra(FloatingHudService.EXTRA_WAKE_COMMAND, chainedCommand)
                } else {
                    putExtra(FloatingHudService.EXTRA_WAKE_AND_LISTEN, true)
                }
            }
            ContextCompat.startForegroundService(this, hudIntent)
        } else {
            val activityIntent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(MainActivity.EXTRA_OPEN_TAB, "chat")
            }
            startActivity(activityIntent)
            pausedByActiveAudio = false
            scheduleListening(2500L)
        }
    }

    private fun destroyRecognizer() {
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
        isListening = false
    }

    private fun startWakeForeground() {
        val openAppIntent = PendingIntent.getActivity(
            this,
            101,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("J.A.R.V.I.S. Uyan Dinleyici")
            .setContentText("\"Jarvis uyan\" dediğinizde anında aktif olur.")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setSilent(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "J.A.R.V.I.S. Sesli Uyandırma",
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)
    }
}
