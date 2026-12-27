package com.jarvis.agent

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * %100 Gemini Ücretsiz TTS Zinciri & Türkçe Ses Tanıma Yöneticisi
 * (Ücretsiz Bulut / Google Translate TTS KESİNLİKLE KULLANILMAZ):
 *   1) Yerel Gemini Disk Önbelleği (0 ms gecikme, sıfır kota)
 *   2) Gemini 2.5 Flash TTS        (gemini-2.5-flash-preview-tts)
 *   3) Gemini 2.5 Flash Lite TTS   (gemini-2.5-flash-lite-tts)
 *   4) Gemini 3.8 Flash Lite TTS   (gemini-3.8-flash-lite-tts)
 *   5) Gemini 3.8 Flash TTS        (gemini-3.8-flash-tts)
 *   6) Gemini 2.5 Pro TTS          (gemini-2.5-pro-preview-tts)
 *   Herhangi biri kota limitine (HTTP 429) ulaştığında 60 dk soğumaya alınır ve anında sıradaki Gemini TTS motoruna geçilir.
 *   Yalnızca internet tamamen yoksa veya tüm 5 Gemini TTS motorunun kotası dolduysa çevrimdışı cihaz TTS (tr-TR) devreye girer.
 */
private enum class GeminiTtsMode { INTERACTIONS, GENERATE_CONTENT, BOTH }

private data class GeminiTtsTarget(
    val modelId: String,
    val label: String,
    val mode: GeminiTtsMode
)

class VoiceManager(
    private val context: Context,
    private val onCommandRecognized: (String) -> Unit,
    private val onListeningChanged: (Boolean) -> Unit,
    private val onErrorMessage: (String) -> Unit,
    private val onRmsChanged: (Float) -> Unit = {}
) : TextToSpeech.OnInitListener {

    companion object {
        const val TTS_VOICE = "Charon"

        private val GEMINI_TTS_TARGETS = listOf(
            GeminiTtsTarget(
                modelId = "gemini-2.5-flash-preview-tts",
                label = "Gemini 2.5 Flash TTS",
                mode = GeminiTtsMode.GENERATE_CONTENT
            ),
            GeminiTtsTarget(
                modelId = "gemini-2.5-flash-lite-tts",
                label = "Gemini 2.5 Flash Lite TTS",
                mode = GeminiTtsMode.BOTH
            ),
            GeminiTtsTarget(
                modelId = "gemini-3.8-flash-lite-tts",
                label = "Gemini 3.8 Flash Lite TTS",
                mode = GeminiTtsMode.INTERACTIONS
            ),
            GeminiTtsTarget(
                modelId = "gemini-3.8-flash-tts",
                label = "Gemini 3.8 Flash TTS",
                mode = GeminiTtsMode.INTERACTIONS
            ),
            GeminiTtsTarget(
                modelId = "gemini-2.5-pro-preview-tts",
                label = "Gemini 2.5 Pro TTS",
                mode = GeminiTtsMode.GENERATE_CONTENT
            )
        )

        private const val INTERACTIONS_ENDPOINT =
            "https://generativelanguage.googleapis.com/v1beta/interactions"
        private const val GENERATE_CONTENT_BASE =
            "https://generativelanguage.googleapis.com/v1beta/models/"
        private const val JSON_MEDIA_TYPE = "application/json; charset=utf-8"
        private const val GEMINI_429_COOLDOWN_MS = 60L * 60L * 1000L // 60 dakika
        private const val CACHE_VERSION_PREFIX = "gemini_v2"

        private val modelCooldownUntilMs = ConcurrentHashMap<String, Long>()

        @Volatile
        var activeTtsTierName: String = "Gemini 2.5 Flash TTS"
            private set
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ttsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(28, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private var speechRecognizer: SpeechRecognizer? = null
    private var fallbackTts: TextToSpeech? = null
    private var fallbackTtsReady: Boolean = false
    private var isListening: Boolean = false

    private val playerLock = Any()
    private var activeMediaPlayer: MediaPlayer? = null
    private var activeSpeakJob: Job? = null
    private val ttsCacheDir: File by lazy {
        File(context.cacheDir, "jarvis_gemini_tts_v2").apply { mkdirs() }
    }

    init {
        fallbackTts = TextToSpeech(context.applicationContext, this)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val turkishLocale = Locale("tr", "TR")
            val result = fallbackTts?.setLanguage(turkishLocale)
            fallbackTtsReady = result != TextToSpeech.LANG_MISSING_DATA &&
                result != TextToSpeech.LANG_NOT_SUPPORTED
            fallbackTts?.setSpeechRate(1.04f)
            fallbackTts?.setPitch(0.95f)
            fallbackTts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    WakeWordService.setPaused(true)
                }

                override fun onDone(utteranceId: String?) {
                    WakeWordService.setPaused(false)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    WakeWordService.setPaused(false)
                }
            })
        }
    }

    fun startListening() {
        mainHandler.post {
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                onErrorMessage("Ses tanıma servisi bulunamadı")
                return@post
            }

            WakeWordService.setPaused(true)
            stopSpeaking()
            destroyRecognizer()

            val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    isListening = true
                    onListeningChanged(true)
                }

                override fun onBeginningOfSpeech() = Unit

                override fun onRmsChanged(rmsdB: Float) {
                    val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                    onRmsChanged(normalized)
                }

                override fun onBufferReceived(buffer: ByteArray?) = Unit

                override fun onEndOfSpeech() {
                    isListening = false
                    onRmsChanged(0f)
                    onListeningChanged(false)
                }

                override fun onError(error: Int) {
                    isListening = false
                    onRmsChanged(0f)
                    onListeningChanged(false)
                    WakeWordService.setPaused(false)
                    val message = when (error) {
                        SpeechRecognizer.ERROR_AUDIO -> "Mikrofon hatası"
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Mikrofon izni gerekli"
                        SpeechRecognizer.ERROR_NETWORK,
                        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Ağ hatası"
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Komut algılanamadı"
                        else -> "Ses hatası ($error)"
                    }
                    onErrorMessage(message)
                }

                override fun onResults(results: Bundle?) {
                    isListening = false
                    onRmsChanged(0f)
                    onListeningChanged(false)
                    WakeWordService.setPaused(false)
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val command = matches?.firstOrNull()?.trim().orEmpty()
                    if (command.isNotEmpty()) {
                        onCommandRecognized(command)
                    } else {
                        onErrorMessage("Komut algılanamadı")
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "tr-TR")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "tr-TR")
                putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }

            speechRecognizer = recognizer
            recognizer.startListening(intent)
        }
    }

    fun stopListening() {
        mainHandler.post {
            if (isListening) {
                speechRecognizer?.stopListening()
                isListening = false
                onRmsChanged(0f)
                onListeningChanged(false)
                WakeWordService.setPaused(false)
            }
        }
    }

    /**
     * Tek kanallı %100 Gemini TTS konuşma motoru:
     * Önbellek -> 5 Ücretsiz Gemini TTS Motoru (2.5 Flash, 2.5 Flash Lite, 3.8 Flash Lite, 3.8 Flash, 2.5 Pro)
     * Ücretsiz bulut (Google Translate) ASLA kullanılmaz.
     */
    fun speak(rawText: String) {
        val cleanText = sanitizeSpeechText(rawText)
        if (cleanText.isEmpty()) return

        stopSpeaking()

        activeSpeakJob = ttsScope.launch {
            WakeWordService.setPaused(true)
            try {
                // 1) Yerel Gemini Disk Önbelleği (yeni v2 klasörü — eski seslerle karışmaz)
                val cachedWav = getCacheFile(cleanText)
                if (cachedWav.exists() && cachedWav.length() > 44L) {
                    activeTtsTierName = "Önbellek (Gemini TTS)"
                    if (playAudioFileSuspending(cachedWav)) {
                        return@launch
                    }
                }

                // 2) Tüm ücretsiz Gemini TTS motorlarını sırayla dene (kota dolan 60 dk atlanır)
                val apiKey = GeminiAgentClient.loadApiKey(context)
                if (apiKey.isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    for (target in GEMINI_TTS_TARGETS) {
                        val cooldownUntil = modelCooldownUntilMs[target.modelId] ?: 0L
                        if (now < cooldownUntil) continue

                        val wavBytes = runCatching {
                            synthesizeGeminiTtsTarget(apiKey, cleanText, target)
                        }.getOrNull()

                        if (wavBytes != null && wavBytes.size > 44) {
                            runCatching { cachedWav.writeBytes(wavBytes) }
                            activeTtsTierName = target.label
                            if (playAudioFileSuspending(cachedWav)) {
                                return@launch
                            }
                        }
                    }
                }

                // 3) Yalnızca internet yoksa veya tüm 5 Gemini TTS kotası tükendiyse çevrimdışı cihaz sesi
                activeTtsTierName = "Cihaz TTS (tr-TR)"
                withContext(Dispatchers.Main) {
                    speakOfflineFallback(cleanText)
                }
            } finally {
                WakeWordService.setPaused(false)
            }
        }
    }

    private fun getCacheFile(text: String): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$CACHE_VERSION_PREFIX|$TTS_VOICE|$text".toByteArray(Charsets.UTF_8))
        val hash = digest.take(12).joinToString("") { "%02x".format(it) }
        return File(ttsCacheDir, "${CACHE_VERSION_PREFIX}_$hash.wav")
    }

    private fun synthesizeGeminiTtsTarget(
        apiKey: String,
        text: String,
        target: GeminiTtsTarget
    ): ByteArray? {
        if (target.mode == GeminiTtsMode.INTERACTIONS || target.mode == GeminiTtsMode.BOTH) {
            val interactionBytes = synthesizeViaInteractions(apiKey, text, target.modelId)
            if (interactionBytes != null) return interactionBytes
            if (System.currentTimeMillis() < (modelCooldownUntilMs[target.modelId] ?: 0L)) {
                return null
            }
        }

        if (target.mode == GeminiTtsMode.GENERATE_CONTENT || target.mode == GeminiTtsMode.BOTH) {
            val genBytes = synthesizeViaGenerateContent(apiKey, text, target.modelId)
            if (genBytes != null) return genBytes
        }
        return null
    }

    private fun synthesizeViaInteractions(apiKey: String, text: String, modelId: String): ByteArray? {
        val payload = JSONObject().apply {
            put("model", modelId)
            put("input", text)
            put("response_format", JSONObject().put("type", "audio"))
            put(
                "generation_config",
                JSONObject().put(
                    "speech_config",
                    JSONArray().put(
                        JSONObject().put("voice", TTS_VOICE)
                    )
                )
            )
            put("store", false)
        }

        val request = Request.Builder()
            .url(INTERACTIONS_ENDPOINT)
            .header("x-goog-api-key", apiKey)
            .header("User-Agent", "aistudio-build")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE.toMediaType()))
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (response.code == 429) {
                modelCooldownUntilMs[modelId] = System.currentTimeMillis() + GEMINI_429_COOLDOWN_MS
                return null
            }
            if (!response.isSuccessful) return null
            val rawBody = response.body?.string().orEmpty()
            if (rawBody.isBlank()) return null

            val root = JSONObject(rawBody)
            val base64Audio = extractAudioBase64(root) ?: return null
            return ensureWavContainer(Base64.decode(base64Audio, Base64.DEFAULT))
        }
    }

    private fun synthesizeViaGenerateContent(
        apiKey: String,
        text: String,
        modelId: String
    ): ByteArray? {
        val payload = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().apply {
                        put("role", "user")
                        put(
                            "parts",
                            JSONArray().put(JSONObject().put("text", text))
                        )
                    }
                )
            )
            put(
                "generationConfig",
                JSONObject().apply {
                    put("responseModalities", JSONArray().put("AUDIO"))
                    put(
                        "speechConfig",
                        JSONObject().put(
                            "voiceConfig",
                            JSONObject().put(
                                "prebuiltVoiceConfig",
                                JSONObject().put("voiceName", TTS_VOICE)
                            )
                        )
                    )
                }
            )
        }

        val request = Request.Builder()
            .url("$GENERATE_CONTENT_BASE$modelId:generateContent")
            .header("x-goog-api-key", apiKey)
            .header("User-Agent", "aistudio-build")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE.toMediaType()))
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (response.code == 429) {
                modelCooldownUntilMs[modelId] = System.currentTimeMillis() + GEMINI_429_COOLDOWN_MS
                return null
            }
            if (!response.isSuccessful) return null
            val rawBody = response.body?.string().orEmpty()
            if (rawBody.isBlank()) return null

            val root = JSONObject(rawBody)
            val candidates = root.optJSONArray("candidates") ?: return null
            if (candidates.length() == 0) return null
            val parts = candidates.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts") ?: return null

            for (i in 0 until parts.length()) {
                val inlineData = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                val data = inlineData.optString("data", "")
                if (data.isNotBlank()) {
                    val rawBytes = Base64.decode(data, Base64.DEFAULT)
                    return ensureWavContainer(rawBytes)
                }
            }
            return null
        }
    }

    /**
     * Ham PCM (24kHz 16-bit mono L16) verisini gerekirse 44 baytlık RIFF/WAV başlığıyla sarar.
     */
    private fun ensureWavContainer(rawBytes: ByteArray): ByteArray {
        if (rawBytes.size >= 4 &&
            rawBytes[0] == 'R'.code.toByte() &&
            rawBytes[1] == 'I'.code.toByte() &&
            rawBytes[2] == 'F'.code.toByte() &&
            rawBytes[3] == 'F'.code.toByte()
        ) {
            return rawBytes
        }
        val sampleRate = 24000
        val channels = 1
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val dataSize = rawBytes.size
        val chunkSize = 36 + dataSize

        val out = ByteArrayOutputStream(44 + dataSize)
        fun writeIntLE(v: Int) {
            out.write(v and 0xFF)
            out.write((v shr 8) and 0xFF)
            out.write((v shr 16) and 0xFF)
            out.write((v shr 24) and 0xFF)
        }
        fun writeShortLE(v: Int) {
            out.write(v and 0xFF)
            out.write((v shr 8) and 0xFF)
        }
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        writeIntLE(chunkSize)
        out.write("WAVE".toByteArray(Charsets.US_ASCII))
        out.write("fmt ".toByteArray(Charsets.US_ASCII))
        writeIntLE(16)
        writeShortLE(1) // PCM
        writeShortLE(channels)
        writeIntLE(sampleRate)
        writeIntLE(byteRate)
        writeShortLE(channels * bitsPerSample / 8)
        writeShortLE(bitsPerSample)
        out.write("data".toByteArray(Charsets.US_ASCII))
        writeIntLE(dataSize)
        out.write(rawBytes)
        return out.toByteArray()
    }

    private fun extractAudioBase64(root: JSONObject): String? {
        root.optJSONObject("output_audio")?.optString("data")
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }

        val outputs = root.optJSONArray("outputs")
        if (outputs != null) {
            for (i in outputs.length() - 1 downTo 0) {
                val item = outputs.optJSONObject(i) ?: continue
                if (item.optString("type") == "audio") {
                    item.optString("data").takeIf { it.isNotBlank() }?.let { return it }
                }
            }
        }

        val steps = root.optJSONArray("steps")
        if (steps != null) {
            for (i in steps.length() - 1 downTo 0) {
                val step = steps.optJSONObject(i) ?: continue
                val content = step.optJSONArray("content") ?: continue
                for (j in content.length() - 1 downTo 0) {
                    val block = content.optJSONObject(j) ?: continue
                    if (block.optString("type") == "audio") {
                        block.optString("data").takeIf { it.isNotBlank() }?.let { return it }
                    }
                }
            }
        }
        return null
    }

    private suspend fun playAudioFileSuspending(audioFile: File): Boolean {
        return suspendCancellableCoroutine { cont ->
            synchronized(playerLock) {
                releaseActivePlayerLocked()
                try {
                    val player = MediaPlayer().apply {
                        setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        setDataSource(audioFile.absolutePath)
                        setOnCompletionListener {
                            synchronized(playerLock) {
                                releaseActivePlayerLocked()
                            }
                            if (cont.isActive) cont.resume(true)
                        }
                        setOnErrorListener { _, _, _ ->
                            synchronized(playerLock) {
                                releaseActivePlayerLocked()
                            }
                            if (cont.isActive) cont.resume(false)
                            true
                        }
                        prepare()
                        start()
                    }
                    activeMediaPlayer = player
                } catch (_: Exception) {
                    releaseActivePlayerLocked()
                    if (cont.isActive) cont.resume(false)
                }
            }
            cont.invokeOnCancellation {
                synchronized(playerLock) {
                    releaseActivePlayerLocked()
                }
            }
        }
    }

    private fun speakOfflineFallback(cleanText: String) {
        if (!fallbackTtsReady) return
        mainHandler.post {
            fallbackTts?.speak(
                cleanText,
                TextToSpeech.QUEUE_FLUSH,
                null,
                "jarvis_${System.currentTimeMillis()}"
            )
        }
    }

    fun stopSpeaking() {
        activeSpeakJob?.cancel()
        activeSpeakJob = null
        synchronized(playerLock) {
            releaseActivePlayerLocked()
        }
        mainHandler.post {
            fallbackTts?.stop()
        }
    }

    private fun releaseActivePlayerLocked() {
        runCatching {
            activeMediaPlayer?.stop()
        }
        runCatching {
            activeMediaPlayer?.release()
        }
        activeMediaPlayer = null
    }

    fun release() {
        stopSpeaking()
        ttsScope.cancel()
        mainHandler.post {
            destroyRecognizer()
            fallbackTts?.stop()
            fallbackTts?.shutdown()
            fallbackTts = null
            fallbackTtsReady = false
        }
    }

    private fun destroyRecognizer() {
        speechRecognizer?.cancel()
        speechRecognizer?.destroy()
        speechRecognizer = null
        isListening = false
    }

    private fun sanitizeSpeechText(text: String): String {
        return text
            .replace(Regex("[*_`#~>]"), "")
            .replace(Regex("[\\p{So}\\p{Cn}]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
