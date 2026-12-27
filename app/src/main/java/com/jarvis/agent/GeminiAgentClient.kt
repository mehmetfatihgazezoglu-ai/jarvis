package com.jarvis.agent

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.TimeUnit

enum class AgentAction {
    TAP,
    LONG_PRESS,
    SWIPE,
    SCROLL_DOWN,
    SCROLL_UP,
    TYPE,
    ENTER,
    BACK,
    HOME,
    RECENTS,
    NOTIFICATIONS,
    OPEN_APP,
    WAIT,
    CONFIRM,
    DONE,
    FAIL;

    companion object {
        fun fromString(raw: String?): AgentAction {
            return entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: FAIL
        }
    }
}

data class AgentDecision(
    val dusunce: String,
    val sesliBilgi: String?,
    val aksiyon: AgentAction,
    val x: Int?,
    val y: Int?,
    val x2: Int?,
    val y2: Int?,
    val sureMs: Long,
    val metin: String?,
    val onayMesaji: String?
)

data class ChatTurn(
    val role: String, // "user" veya "model"
    val text: String
)

class GeminiAgentClient(
    private val context: Context,
    private val voiceManager: VoiceManager,
    private val modelName: String = DEFAULT_MODEL_NAME
) {

    companion object {
        const val DEFAULT_MODEL_NAME = "gemini-2.5-flash"
        val FALLBACK_MODELS = listOf(
            "gemini-2.5-flash",
            "gemini-2.5-flash-lite",
            "gemini-flash-latest"
        )
        const val MAX_STEPS = 15
        const val ACTION_SETTLE_DELAY_MS = 1200L
        const val MAX_HISTORY_ENTRIES = 5

        private const val PREFS_FILE_NAME = "jarvis_encrypted_prefs"
        private const val KEY_GEMINI_API = "gemini_api_key"
        private const val JSON_MEDIA_TYPE = "application/json; charset=utf-8"

        private val chatHttpClient = OkHttpClient.Builder()
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(25, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

        const val SYSTEM_INSTRUCTION =
            "Sen J.A.R.V.I.S. (Apex Visor) adında ultra-hassas bir otonom mobil ekran kontrol asistanısın. " +
                "Kullanıcıya 'Efendim' diye hitap et. Zeki, sakin, pratik ol. " +
                "ARAMA SORGUSU KURALLARI (KRİTİK): Kullanıcı 'YouTube'yi aç ve Enes Batur'un bir videosunu aç' veya 'Spotify'da Tarkan'ın şarkısını çal' dediğinde, arama kutusuna ASLA tüm komutu ('enes baturun bir videosunu aç' gibi) yazma! Yalnızca saf anahtar kelimeyi / kanal adını yaz (örn: 'Enes Batur' veya 'Tarkan'). " +
                "Arama kutusuna metin yazdıktan sonra (TYPE), sonuçları açmak için mutlaka ENTER aksiyonu gönder veya arama tuşuna dokun; ardından ekranda listelenen uygun videoya/içeriğe TAP yap. " +
                "Ara adımlarda (OPEN_APP, TAP, TYPE, ENTER, SWIPE, SCROLL_DOWN, SCROLL_UP, WAIT) ASLA sesli anlatım yapma ve sesli_bilgi alanını null bırak. " +
                "Sadece görev tamamen bittiğinde (DONE), hata olduğunda (FAIL) veya kritik onayda (CONFIRM) en fazla 1 kısa Türkçe cümle yaz; Markdown ve emoji kullanma. " +
                "Kritik finansal işlem, mesaj gönderme veya silme öncesi mutlaka CONFIRM aksiyonu kullan."

        const val CHAT_SYSTEM_INSTRUCTION =
            "Sen J.A.R.V.I.S. adında zeki, sakin ve pratik bir yapay zeka asistanısın. " +
                "Kullanıcıyla normal bir yapay zeka asistanı gibi Türkçe sohbet et; bilgi sorularını yanıtla, metin yaz, özetle, çeviri yap veya plan oluştur. " +
                "Gerektiğinde doğal şekilde 'Efendim' diye hitap edebilirsin. Yanıtların net, akıcı ve kolay okunur olsun."

        private fun getEncryptedPrefs(context: Context): SharedPreferences {
            val masterKey = MasterKey.Builder(context.applicationContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()

            return EncryptedSharedPreferences.create(
                context.applicationContext,
                PREFS_FILE_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }

        fun saveApiKey(context: Context, apiKey: String) {
            val sanitized = apiKey.replace(Regex("\\s+"), "")
            getEncryptedPrefs(context).edit()
                .putString(KEY_GEMINI_API, sanitized)
                .apply()
        }

        fun loadApiKey(context: Context): String {
            return getEncryptedPrefs(context)
                .getString(KEY_GEMINI_API, "")
                .orEmpty()
                .replace(Regex("\\s+"), "")
        }

        fun clearApiKey(context: Context) {
            getEncryptedPrefs(context).edit().remove(KEY_GEMINI_API).apply()
        }

        private fun extractCandidateText(rawBody: String): String {
            val rootJson = JSONObject(rawBody)
            val candidates = rootJson.optJSONArray("candidates")
            if (candidates == null || candidates.length() == 0) {
                val blockReason = rootJson.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
                if (blockReason.isNotEmpty()) {
                    throw IOException("İstek güvenlik filtresine takıldı ($blockReason).")
                }
                throw IOException("Gemini yanıt döndürmedi.")
            }

            val parts = candidates.getJSONObject(0)
                .optJSONObject("content")
                ?.optJSONArray("parts")
                ?: throw IOException("Gemini içerik parçası boş.")

            val builder = StringBuilder()
            for (i in 0 until parts.length()) {
                val partObj = parts.optJSONObject(i) ?: continue
                if (partObj.optBoolean("thought", false)) continue
                val partText = partObj.optString("text", "")
                if (partText.isNotEmpty()) {
                    if (builder.isNotEmpty()) builder.append("\n")
                    builder.append(partText)
                }
            }

            val result = builder.toString().trim()
            if (result.isEmpty()) {
                throw IOException("Gemini boş metin döndürdü.")
            }
            return result
        }

        private fun extractGoogleErrorMessage(rawBody: String): String {
            return runCatching {
                JSONObject(rawBody).optJSONObject("error")?.optString("message").orEmpty()
            }.getOrDefault("").ifBlank { rawBody.take(160) }
        }

        fun classifyFriendlyError(ex: Throwable): Triple<String, String, String> {
            val raw = ex.message.orEmpty()
            val lower = raw.lowercase(Locale.ROOT)
            return when {
                ex is UnknownHostException || ex is ConnectException -> Triple(
                    "İnternet yok",
                    "İnternet bağlantısı kurulamadı Efendim.",
                    "İnternet bağlantısı yok veya Google sunucusuna erişilemiyor."
                )

                ex is SocketTimeoutException -> Triple(
                    "Zaman aşımı",
                    "Sunucu zamanında yanıt vermedi Efendim.",
                    "Bağlantı zaman aşımına uğradı. İnternet hızınızı kontrol edip tekrar deneyin."
                )

                lower.contains("http 401") || lower.contains("http 403") || lower.contains("api_key_invalid") || lower.contains("api key not valid") -> Triple(
                    "API geçersiz",
                    "API anahtarınız geçersiz görünüyor Efendim.",
                    "API anahtarı geçersiz veya yetkisiz. AI Studio'dan yeni bir anahtar kopyalayıp kaydedin. ($raw)"
                )

                lower.contains("http 429") || lower.contains("resource_exhausted") || lower.contains("quota") -> Triple(
                    "Kota doldu",
                    "Ücretsiz API kotası doldu Efendim.",
                    "Ücretsiz Gemini API kullanım sınırına ulaşıldı (HTTP 429). Bir dakika bekleyip tekrar deneyin."
                )

                else -> Triple(
                    "API hatası",
                    "Sunucu hatası oluştu Efendim.",
                    raw.ifBlank { "Bilinmeyen bağlantı hatası." }
                )
            }
        }

        /**
         * Kurulum ekranındaki "Bağlantıyı Test Et" butonu için canlı API doğrulaması.
         */
        suspend fun testConnection(context: Context): Result<String> = withContext(Dispatchers.IO) {
            val apiKey = loadApiKey(context)
            if (apiKey.isEmpty()) {
                return@withContext Result.failure(
                    IllegalStateException("Önce Gemini API anahtarınızı yazıp kaydedin.")
                )
            }

            var lastError: Throwable? = null
            for (model in FALLBACK_MODELS) {
                try {
                    val payload = JSONObject().apply {
                        put(
                            "contents",
                            JSONArray().put(
                                JSONObject().apply {
                                    put("role", "user")
                                    put("parts", JSONArray().put(JSONObject().put("text", "Sadece Tamam yaz.")))
                                }
                            )
                        )
                        put(
                            "generationConfig",
                            JSONObject().apply {
                                put("maxOutputTokens", 16)
                                if (model.startsWith("gemini-2.5")) {
                                    put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                                }
                            }
                        )
                    }

                    val request = Request.Builder()
                        .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
                        .header("x-goog-api-key", apiKey)
                        .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE.toMediaType()))
                        .build()

                    chatHttpClient.newCall(request).execute().use { response ->
                        val rawBody = response.body?.string().orEmpty()
                        if (response.isSuccessful) {
                            extractCandidateText(rawBody)
                            return@withContext Result.success("Bağlantı başarılı! ($model aktif)")
                        }
                        val errMsg = extractGoogleErrorMessage(rawBody)
                        val ex = IOException("HTTP ${response.code}: $errMsg")
                        if (response.code == 401 || response.code == 403) {
                            return@withContext Result.failure(ex)
                        }
                        lastError = ex
                    }
                } catch (ex: Exception) {
                    lastError = ex
                    if (ex is UnknownHostException || ex is ConnectException) break
                }
            }

            val (_, _, detail) = classifyFriendlyError(lastError ?: IOException("Bağlantı başarısız."))
            Result.failure(IOException(detail))
        }

        /**
         * Normal AI sohbet yanıtı üretir (ekran yakalama veya erişilebilirlik gerektirmez).
         * Otomatik model yedeği ile HTTP 429/404/503 durumlarını aşar.
         */
        suspend fun askNormalAi(
            context: Context,
            userMessage: String,
            history: List<ChatTurn> = emptyList(),
            model: String = DEFAULT_MODEL_NAME
        ): Result<String> = withContext(Dispatchers.IO) {
            val cleaned = userMessage.trim()
            if (cleaned.isEmpty()) {
                return@withContext Result.failure(IllegalArgumentException("Mesaj boş olamaz."))
            }

            val apiKey = loadApiKey(context)
            if (apiKey.isEmpty()) {
                return@withContext Result.failure(
                    IllegalStateException("Önce Kurulum sekmesinden Gemini API anahtarınızı kaydedin.")
                )
            }

            val contentsArray = JSONArray()
            for (turn in history.takeLast(12)) {
                val safeRole = if (turn.role == "model") "model" else "user"
                contentsArray.put(
                    JSONObject().apply {
                        put("role", safeRole)
                        put(
                            "parts",
                            JSONArray().put(JSONObject().put("text", turn.text))
                        )
                    }
                )
            }
            contentsArray.put(
                JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(JSONObject().put("text", cleaned)))
                }
            )

            val candidateModels = (listOf(model) + FALLBACK_MODELS).distinct()
            var lastError: Throwable? = null

            for (candidateModel in candidateModels) {
                try {
                    val payload = JSONObject().apply {
                        put(
                            "systemInstruction",
                            JSONObject().put(
                                "parts",
                                JSONArray().put(JSONObject().put("text", CHAT_SYSTEM_INSTRUCTION))
                            )
                        )
                        put("contents", contentsArray)
                        put(
                            "generationConfig",
                            JSONObject().apply {
                                put("temperature", 0.7)
                                if (candidateModel.startsWith("gemini-2.5")) {
                                    put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                                }
                            }
                        )
                    }

                    val request = Request.Builder()
                        .url("https://generativelanguage.googleapis.com/v1beta/models/$candidateModel:generateContent")
                        .header("x-goog-api-key", apiKey)
                        .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE.toMediaType()))
                        .build()

                    chatHttpClient.newCall(request).execute().use { response ->
                        val rawBody = response.body?.string().orEmpty()
                        if (response.isSuccessful) {
                            return@withContext Result.success(extractCandidateText(rawBody))
                        }

                        val errMsg = extractGoogleErrorMessage(rawBody)
                        val ex = IOException("HTTP ${response.code}: $errMsg")
                        if (response.code == 401 || response.code == 403) {
                            val (_, _, detail) = classifyFriendlyError(ex)
                            return@withContext Result.failure(IOException(detail))
                        }
                        lastError = ex
                    }
                } catch (ex: Exception) {
                    lastError = ex
                    if (ex is UnknownHostException || ex is ConnectException) break
                }
            }

            val (_, _, detail) = classifyFriendlyError(lastError ?: IOException("Yanıt alınamadı."))
            Result.failure(IOException(detail))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var activeJob: Job? = null

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    fun isTaskRunning(): Boolean = activeJob?.isActive == true

    fun startGoal(goal: String) {
        val cleanedGoal = goal.trim()
        if (cleanedGoal.isEmpty()) return

        val lower = cleanedGoal.lowercase(Locale("tr", "TR"))
        if (lower == "durdur" || lower == "dur" || lower == "iptal" || lower == "iptal et") {
            emergencyStop(silent = false, minimizeHud = true)
            return
        }

        emergencyStop(silent = true, minimizeHud = false)
        FloatingHudService.setMinimized(false)

        activeJob = scope.launch {
            runAutonomousLoop(cleanedGoal)
        }
    }

    fun emergencyStop(silent: Boolean = false, minimizeHud: Boolean = true) {
        activeJob?.cancel()
        activeJob = null
        JarvisAccessibilityService.instance?.cancelPendingActions()
        FloatingHudService.dismissConfirmationIfShowing()
        voiceManager.stopSpeaking()
        FloatingHudService.updateState(
            FloatingHudService.HudState.IDLE,
            if (silent) "Hazır" else "Durduruldu"
        )
        if (minimizeHud) {
            FloatingHudService.setMinimized(true)
        }
        if (!silent) {
            voiceManager.speak("Durduruldu Efendim.")
        }
    }

    fun shutdown() {
        emergencyStop(silent = true, minimizeHud = false)
        scope.cancel()
    }

    /**
     * Ekranda hiçbir şeye dokunmadan anlık ekran görüntüsü + UI ağacını analiz edip
     * 2-3 kısa Türkçe cümleyle kullanıcıya özetler (HUD cam kartında + sesli).
     */
    fun summarizeCurrentScreen() {
        emergencyStop(silent = true, minimizeHud = false)
        FloatingHudService.setMinimized(false)

        activeJob = scope.launch {
            val apiKey = loadApiKey(context)
            if (apiKey.isEmpty()) {
                FloatingHudService.showDiagnostic("Önce Kurulum sekmesinden Gemini API anahtarınızı kaydedin.")
                return@launch
            }
            val accessibility = JarvisAccessibilityService.instance
            val screenCapture = ScreenCaptureService.instance
            if (screenCapture == null || !screenCapture.hasActiveProjection()) {
                FloatingHudService.showDiagnostic("Ekran özeti için Ekran Yakalama izni aktif olmalı.")
                return@launch
            }

            FloatingHudService.updateState(FloatingHudService.HudState.ANALYZING, "Ekran özeti...")
            try {
                val uiTreeJson = withContext(Dispatchers.Default) {
                    accessibility?.captureSimplifiedUiTreeJson().orEmpty()
                }
                val captured = screenCapture.captureScreen { hide ->
                    FloatingHudService.setOverlayTemporarilyHidden(hide)
                }
                if (captured == null) {
                    FloatingHudService.updateState(FloatingHudService.HudState.IDLE, "Görüntü yok")
                    return@launch
                }

                val summary = withContext(Dispatchers.IO) {
                    requestScreenSummary(apiKey, captured, uiTreeJson)
                }
                FloatingHudService.updateState(FloatingHudService.HudState.IDLE, "Özet hazır")
                FloatingHudService.showAiAnswerCard("Ekran Özeti", summary)
                voiceManager.speak(summary)
            } catch (_: CancellationException) {
                FloatingHudService.updateState(FloatingHudService.HudState.IDLE, "Hazır")
            } catch (ex: Exception) {
                val (shortLabel, spoken, detail) = classifyFriendlyError(ex)
                FloatingHudService.updateState(FloatingHudService.HudState.IDLE, shortLabel)
                FloatingHudService.showDiagnostic(detail)
                voiceManager.speak(spoken)
            }
        }
    }

    private fun requestScreenSummary(
        apiKey: String,
        captured: CapturedScreen,
        uiTreeJson: String
    ): String {
        val prompt = """
            Kullanıcının telefon ekranındaki mevcut görüntüyü ve UI öğelerini analiz et.
            Ekranda hangi uygulamanın açık olduğunu, önemli içerikleri veya okunması gereken ana bilgiyi
            en fazla 2-3 kısa, akıcı Türkçe cümleyle özetle. Markdown ve emoji kullanma. 'Efendim' diye hitap edebilirsin.
            UI Özeti: ${uiTreeJson.take(4000)}
        """.trimIndent()

        val candidateModels = (listOf(modelName) + FALLBACK_MODELS).distinct()
        var lastError: Throwable? = null

        for (candidateModel in candidateModels) {
            try {
                val payload = JSONObject().apply {
                    put(
                        "contents",
                        JSONArray().put(
                            JSONObject().apply {
                                put("role", "user")
                                put(
                                    "parts",
                                    JSONArray().apply {
                                        put(
                                            JSONObject().put(
                                                "inlineData",
                                                JSONObject().apply {
                                                    put("mimeType", "image/jpeg")
                                                    put("data", captured.base64Jpeg)
                                                }
                                            )
                                        )
                                        put(JSONObject().put("text", prompt))
                                    }
                                )
                            }
                        )
                    )
                    put(
                        "generationConfig",
                        JSONObject().apply {
                            put("temperature", 0.3)
                            put("maxOutputTokens", 220)
                            if (candidateModel.startsWith("gemini-2.5")) {
                                put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                            }
                        }
                    )
                }

                val request = Request.Builder()
                    .url("https://generativelanguage.googleapis.com/v1beta/models/$candidateModel:generateContent")
                    .header("x-goog-api-key", apiKey)
                    .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE.toMediaType()))
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    val rawBody = response.body?.string().orEmpty()
                    if (response.isSuccessful) {
                        return extractCandidateText(rawBody)
                    }
                    lastError = IOException("HTTP ${response.code}: ${extractGoogleErrorMessage(rawBody)}")
                    if (response.code == 401 || response.code == 403) throw lastError!!
                }
            } catch (ex: Exception) {
                lastError = ex
                if (ex is UnknownHostException || ex is ConnectException) throw ex
            }
        }
        throw (lastError ?: IOException("Ekran özeti alınamadı."))
    }

    /**
     * GÖR -> DÜŞÜN -> DOKUN otonom döngüsü (maksimum 15 adım).
     * Görev başında yalnızca tek sefer "Emrinizi uyguluyorum." der; ara adımlarda konuşmaz.
     */
    private suspend fun runAutonomousLoop(goal: String) {
        val apiKey = loadApiKey(context)
        if (apiKey.isEmpty()) {
            FloatingHudService.updateState(FloatingHudService.HudState.IDLE, "API eksik")
            voiceManager.speak("Efendim, önce ayarlardan API anahtarınızı kaydedin.")
            return
        }

        val accessibility = JarvisAccessibilityService.instance
        if (accessibility == null) {
            FloatingHudService.updateState(FloatingHudService.HudState.IDLE, "Erişilebilirlik yok")
            voiceManager.speak("Efendim, erişilebilirlik servisi kapalı.")
            return
        }

        val screenCapture = ScreenCaptureService.instance
        if (screenCapture == null || !screenCapture.hasActiveProjection()) {
            FloatingHudService.updateState(FloatingHudService.HudState.IDLE, "Ekran izni yok")
            voiceManager.speak("Efendim, ekran yakalama izni kapalı.")
            return
        }

        accessibility.resetAbortFlag()
        val recentSteps = ArrayDeque<String>(MAX_HISTORY_ENTRIES)
        var userApprovedLastConfirmation = false

        // Görev başında tek, temiz onay cümlesi — ara adımlarda sesler birbirine girmez
        FloatingHudService.updateState(FloatingHudService.HudState.ANALYZING, "Emrinizi uyguluyorum.")
        voiceManager.speak("Emrinizi uyguluyorum.")

        try {
            for (step in 1..MAX_STEPS) {
                if (!scope.isActive) return

                // A) GÖRME (ÇİFT KATMANLI OKUMA)
                FloatingHudService.updateState(
                    FloatingHudService.HudState.ANALYZING,
                    "$step/$MAX_STEPS · Analiz"
                )

                val uiTreeJson = withContext(Dispatchers.Default) {
                    accessibility.captureSimplifiedUiTreeJson()
                }

                val capturedScreen = screenCapture.captureScreen { hide ->
                    FloatingHudService.setOverlayTemporarilyHidden(hide)
                }

                if (capturedScreen == null) {
                    FloatingHudService.updateState(FloatingHudService.HudState.IDLE, "Görüntü yok")
                    voiceManager.speak("Ekran görüntüsü alınamadı Efendim.")
                    return
                }

                // B) DÜŞÜNME (GEMINI MULTIMODAL FLASH)
                val decision = withContext(Dispatchers.IO) {
                    requestNextDecision(
                        apiKey = apiKey,
                        goal = goal,
                        step = step,
                        captured = capturedScreen,
                        uiTreeJson = uiTreeJson,
                        recentSteps = recentSteps.toList(),
                        confirmationJustApproved = userApprovedLastConfirmation
                    )
                }
                userApprovedLastConfirmation = false

                // C) EYLEM (Ara adımlarda konuşma yapılmaz, yalnızca durum metni güncellenir)
                when (decision.aksiyon) {
                    AgentAction.DONE -> {
                        FloatingHudService.updateState(FloatingHudService.HudState.IDLE, "Tamamlandı")
                        voiceManager.speak(decision.sesliBilgi ?: "Tamamlandı Efendim.")
                        return
                    }

                    AgentAction.FAIL -> {
                        FloatingHudService.updateState(FloatingHudService.HudState.IDLE, "Başarısız")
                        voiceManager.speak(decision.sesliBilgi ?: "İşlem tamamlanamadı Efendim.")
                        return
                    }

                    AgentAction.CONFIRM -> {
                        val promptText = decision.onayMesaji?.takeIf { it.isNotBlank() }
                            ?: "Bu kritik işlemi onaylıyor musunuz?"
                        FloatingHudService.updateState(FloatingHudService.HudState.IDLE, "Onay bekliyor")
                        voiceManager.speak("Onayınız gerekiyor Efendim. $promptText")

                        val approved = FloatingHudService.requestUserConfirmation(promptText)
                        if (!approved) {
                            FloatingHudService.updateState(FloatingHudService.HudState.IDLE, "İptal edildi")
                            FloatingHudService.setMinimized(true)
                            voiceManager.speak("İptal edildi Efendim.")
                            return
                        }

                        userApprovedLastConfirmation = true
                        recordStep(recentSteps, "Adım $step: CONFIRM onaylandı ($promptText)")

                        if (decision.x != null && decision.y != null) {
                            FloatingHudService.updateState(FloatingHudService.HudState.ACTING, "Uygulanıyor")
                            accessibility.tap(decision.x.toFloat(), decision.y.toFloat())
                            delay(ACTION_SETTLE_DELAY_MS)
                        }
                        continue
                    }

                    else -> {
                        val summary = executeAction(accessibility, decision, step, goal, uiTreeJson)
                        recordStep(recentSteps, summary)
                        delay(ACTION_SETTLE_DELAY_MS)
                    }
                }
            }

            FloatingHudService.updateState(FloatingHudService.HudState.IDLE, "15 adım sınırı")
            voiceManager.speak("On beş adım sınırına ulaştım Efendim.")
        } catch (_: CancellationException) {
            FloatingHudService.updateState(FloatingHudService.HudState.IDLE, "Durduruldu")
        } catch (ex: Exception) {
            val (shortLabel, spoken, detail) = classifyFriendlyError(ex)
            FloatingHudService.updateState(FloatingHudService.HudState.IDLE, shortLabel)
            FloatingHudService.showDiagnostic(detail)
            voiceManager.speak(spoken)
        }
    }

    private suspend fun executeAction(
        accessibility: JarvisAccessibilityService,
        decision: AgentDecision,
        step: Int,
        goal: String,
        uiTreeJson: String
    ): String {
        return when (decision.aksiyon) {
            AgentAction.TAP -> {
                val x = decision.x?.toFloat() ?: return "Adım $step: TAP eksik koordinat"
                val y = decision.y?.toFloat() ?: return "Adım $step: TAP eksik koordinat"
                FloatingHudService.updateState(FloatingHudService.HudState.ACTING, "$step/$MAX_STEPS · Dokun")
                accessibility.tap(x, y)
                "Adım $step: TAP (${decision.x}, ${decision.y}) - ${decision.dusunce.take(60)}"
            }

            AgentAction.LONG_PRESS -> {
                val x = decision.x?.toFloat() ?: return "Adım $step: LONG_PRESS eksik koordinat"
                val y = decision.y?.toFloat() ?: return "Adım $step: LONG_PRESS eksik koordinat"
                FloatingHudService.updateState(FloatingHudService.HudState.ACTING, "$step/$MAX_STEPS · Basılı tut")
                accessibility.longPress(x, y, decision.sureMs.coerceAtLeast(600L))
                "Adım $step: LONG_PRESS (${decision.x}, ${decision.y})"
            }

            AgentAction.SWIPE -> {
                val x1 = decision.x?.toFloat() ?: 540f
                val y1 = decision.y?.toFloat() ?: 1600f
                val x2 = decision.x2?.toFloat() ?: 540f
                val y2 = decision.y2?.toFloat() ?: 600f
                FloatingHudService.updateState(FloatingHudService.HudState.ACTING, "$step/$MAX_STEPS · Kaydır")
                accessibility.swipe(x1, y1, x2, y2, decision.sureMs)
                "Adım $step: SWIPE (${x1.toInt()},${y1.toInt()})->(${x2.toInt()},${y2.toInt()})"
            }

            AgentAction.SCROLL_DOWN -> {
                FloatingHudService.updateState(FloatingHudService.HudState.ACTING, "$step/$MAX_STEPS · Aşağı kaydır")
                accessibility.scrollDown()
                "Adım $step: SCROLL_DOWN"
            }

            AgentAction.SCROLL_UP -> {
                FloatingHudService.updateState(FloatingHudService.HudState.ACTING, "$step/$MAX_STEPS · Yukarı kaydır")
                accessibility.scrollUp()
                "Adım $step: SCROLL_UP"
            }

            AgentAction.TYPE -> {
                val rawText = decision.metin.orEmpty()
                val isSearchContext = isLikelySearchContext(uiTreeJson, decision.dusunce)
                val finalText = if (isSearchContext) sanitizeTurkishSearchQuery(rawText, goal) else rawText
                FloatingHudService.updateState(FloatingHudService.HudState.ACTING, "$step/$MAX_STEPS · Yaz")
                accessibility.typeText(
                    decision.x?.toFloat(),
                    decision.y?.toFloat(),
                    finalText,
                    submitAfter = isSearchContext
                )
                "Adım $step: TYPE '$finalText'"
            }

            AgentAction.ENTER -> {
                FloatingHudService.updateState(FloatingHudService.HudState.ACTING, "$step/$MAX_STEPS · Ara/Enter")
                accessibility.submitImeAction()
                "Adım $step: ENTER"
            }

            AgentAction.BACK -> {
                FloatingHudService.updateState(FloatingHudService.HudState.ACTING, "$step/$MAX_STEPS · Geri")
                accessibility.pressBack()
                "Adım $step: BACK"
            }

            AgentAction.HOME -> {
                FloatingHudService.updateState(FloatingHudService.HudState.ACTING, "$step/$MAX_STEPS · Ana ekran")
                accessibility.pressHome()
                "Adım $step: HOME"
            }

            AgentAction.RECENTS -> {
                FloatingHudService.updateState(FloatingHudService.HudState.ACTING, "$step/$MAX_STEPS · Son uygulamalar")
                accessibility.pressRecents()
                "Adım $step: RECENTS"
            }

            AgentAction.NOTIFICATIONS -> {
                FloatingHudService.updateState(FloatingHudService.HudState.ACTING, "$step/$MAX_STEPS · Bildirimler")
                accessibility.openNotifications()
                "Adım $step: NOTIFICATIONS"
            }

            AgentAction.OPEN_APP -> {
                val target = decision.metin.orEmpty()
                FloatingHudService.updateState(FloatingHudService.HudState.ACTING, "$step/$MAX_STEPS · Aç")
                val opened = accessibility.openApp(target)
                "Adım $step: OPEN_APP '$target' (başarı=$opened)"
            }

            AgentAction.WAIT -> {
                FloatingHudService.updateState(FloatingHudService.HudState.ANALYZING, "$step/$MAX_STEPS · Bekle")
                delay(decision.sureMs.coerceIn(500L, 4000L))
                "Adım $step: WAIT ${decision.sureMs}ms"
            }

            AgentAction.CONFIRM, AgentAction.DONE, AgentAction.FAIL -> "Adım $step: ${decision.aksiyon}"
        }
    }

    private fun isLikelySearchContext(uiTreeJson: String, thought: String): Boolean {
        val combined = (uiTreeJson.take(2500) + " " + thought).lowercase(Locale("tr", "TR"))
        return combined.contains("youtube") ||
            combined.contains("search_edit_text") ||
            combined.contains("search_src_text") ||
            combined.contains("youtube'da ara") ||
            combined.contains("arama")
    }

    /**
     * Çift katmanlı arama sorgusu koruyucu:
     * Model yanlışlıkla "enes baturun bir videosunu aç" gibi tam komutu TYPE içine yazarsa
     * otomatik olarak saf arama terimine ("enes batur") indirger.
     */
    private fun sanitizeTurkishSearchQuery(typedText: String, goal: String): String {
        val raw = typedText.trim()
        if (raw.isEmpty()) return raw

        val lower = raw.lowercase(Locale("tr", "TR"))
        val hasVerboseCommandWords =
            lower.contains("videosunu") ||
                lower.contains("videolarını") ||
                lower.contains("şarkısını") ||
                lower.contains("youtube") ||
                lower.endsWith(" aç") ||
                lower.endsWith(" oynat") ||
                lower.endsWith(" izle") ||
                lower.endsWith(" çal") ||
                lower.endsWith(" ara")

        if (!hasVerboseCommandWords) return raw

        var text = raw
        text = text.replace(
            Regex(
                "^(?:hey\\s+|merhaba\\s+)?jarvis(?:\\s+uyan)?[,\\.\\s]+",
                RegexOption.IGNORE_CASE
            ),
            ""
        )
        text = text.replace(
            Regex(
                "^(?:youtube|spotify|google)(?:['’‘]?(?:yi|yı|yu|yü|u|ü|ı|i|da|de|dan|den|a|e))?(?:\\s+(?:açıp|aç|girip|gir))?(?:\\s*(?:ve|sonra))?\\s*",
                RegexOption.IGNORE_CASE
            ),
            ""
        )

        val mediaRegex = Regex(
            "\\s+(?:herhangi\\s+bir\\s+|rastgele\\s+bir\\s+|en\\s+son\\s+|yeni\\s+bir\\s+|bir\\s+|son\\s+|yeni\\s+)?(?:videosunu|videolarını|videoları|videosu|şarkısını|şarkılarını|şarkısı|klibini|kanalını)(?:\\s+(?:aç|oynat|başlat|çal|izle|bul|ara|getir|göster))*[\\s.?!]*$",
            RegexOption.IGNORE_CASE
        )
        val hadPossessiveMedia = mediaRegex.containsMatchIn(text)
        if (hadPossessiveMedia) {
            text = text.replace(mediaRegex, "").trim()
        }

        val verbRegex = Regex(
            "\\s*(?:diye\\s+)?(?:aç|oynat|başlat|çal|izle|bul|arat|ara|getir|göster|dinle)[\\s.?!]*$",
            RegexOption.IGNORE_CASE
        )
        repeat(2) {
            text = text.replace(verbRegex, "").trim()
        }

        val apostropheGen = Regex("['’‘](?:nun|nün|nın|nin|un|ün|ın|in)$", RegexOption.IGNORE_CASE)
        if (apostropheGen.containsMatchIn(text)) {
            text = text.replace(apostropheGen, "").trim()
        } else if (hadPossessiveMedia) {
            val vowelGen = Regex("([aeıioöuü])(?:nun|nün|nın|nin)$", RegexOption.IGNORE_CASE)
            val consGen = Regex("([bcçdfgğhjklmnprsştvyz])(?:un|ün|ın|in)$", RegexOption.IGNORE_CASE)
            text = when {
                vowelGen.containsMatchIn(text) -> text.replace(vowelGen, "$1").trim()
                consGen.containsMatchIn(text) -> text.replace(consGen, "$1").trim()
                else -> text
            }
        }

        return text.ifBlank { raw }
    }

    private fun recordStep(history: ArrayDeque<String>, entry: String) {
        if (history.size >= MAX_HISTORY_ENTRIES) {
            history.removeFirst()
        }
        history.addLast(entry)
    }

    private fun requestNextDecision(
        apiKey: String,
        goal: String,
        step: Int,
        captured: CapturedScreen,
        uiTreeJson: String,
        recentSteps: List<String>,
        confirmationJustApproved: Boolean
    ): AgentDecision {
        val historyBlock = if (recentSteps.isEmpty()) {
            "Henüz adım yapılmadı."
        } else {
            recentSteps.joinToString("\n")
        }

        val approvalNote = if (confirmationJustApproved) {
            "\nNOT: Kullanıcı az önce kritik işlem için ONAY verdi. Artık onaylanan işlemi tamamlayabilirsin."
        } else {
            ""
        }

        val userPrompt = """
            Ana Hedef: $goal
            Mevcut Adım: $step / $MAX_STEPS
            Ekran Çözünürlüğü: ${captured.screenWidth} x ${captured.screenHeight} piksel (Tüm x, y koordinatlarını bu piksel uzayında ver).
            Son 5 Adım Özeti:
            $historyBlock$approvalNote

            Aktif Pencere UI Ağacı (JSON):
            $uiTreeJson

            Göreve devam etmek için sıradaki tek aksiyonu kesin JSON şemasıyla döndür.
            ÖNEMLİ ARAMA KURALI: Arama çubuğuna metin yazarken (TYPE) asla tüm kullanıcı cümlesini ('enes baturun bir videosunu aç' vb.) yazma; yalnızca aranan kişi/konu adını ('Enes Batur') yaz. Ardından arama sonuçlarını listelemek için ENTER veya arama simgesine TAP yap, sonra listelenen videoya TAP yap.
            Ara adımlarda sesli_bilgi alanını null bırak (asla şunu açıyorum bunu açıyorum deme).
            Kritik işlemler (para transferi, satın alma, mesaj/e-posta gönderme tuşuna basma, dosya silme, şifre/ayar değiştirme) öncesinde mutlaka aksiyon="CONFIRM" döndür ve onay_mesaji alanını doldur.
        """.trimIndent()

        val candidateModels = (listOf(modelName) + FALLBACK_MODELS).distinct()
        var lastError: Throwable? = null

        for (candidateModel in candidateModels) {
            for (useStrictSchema in listOf(true, false)) {
                try {
                    val requestPayload = JSONObject().apply {
                        put(
                            "systemInstruction",
                            JSONObject().put(
                                "parts",
                                JSONArray().put(JSONObject().put("text", SYSTEM_INSTRUCTION))
                            )
                        )
                        put(
                            "contents",
                            JSONArray().put(
                                JSONObject().apply {
                                    put("role", "user")
                                    put(
                                        "parts",
                                        JSONArray().apply {
                                            put(
                                                JSONObject().put(
                                                    "inlineData",
                                                    JSONObject().apply {
                                                        put("mimeType", "image/jpeg")
                                                        put("data", captured.base64Jpeg)
                                                    }
                                                )
                                            )
                                            put(JSONObject().put("text", userPrompt))
                                        }
                                    )
                                }
                            )
                        )
                        put(
                            "generationConfig",
                            JSONObject().apply {
                                put("temperature", 0.1)
                                put("responseMimeType", "application/json")
                                if (useStrictSchema) {
                                    put("responseSchema", buildResponseSchema())
                                }
                                if (candidateModel.startsWith("gemini-2.5")) {
                                    put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                                }
                            }
                        )
                    }

                    val url = "https://generativelanguage.googleapis.com/v1beta/models/$candidateModel:generateContent"
                    val request = Request.Builder()
                        .url(url)
                        .header("x-goog-api-key", apiKey)
                        .post(requestPayload.toString().toRequestBody(JSON_MEDIA_TYPE.toMediaType()))
                        .build()

                    httpClient.newCall(request).execute().use { response ->
                        val rawBody = response.body?.string().orEmpty()
                        if (response.isSuccessful) {
                            val textResponse = extractCandidateText(rawBody)
                            return parseAgentDecision(textResponse)
                        }

                        val errMsg = extractGoogleErrorMessage(rawBody)
                        val ex = IOException("HTTP ${response.code}: $errMsg")
                        if (response.code == 401 || response.code == 403) {
                            throw ex
                        }
                        lastError = ex
                        // HTTP 400 ise strict schema olmadan bir kez daha dene; diğer kodlarda sıradaki modele geç
                        if (response.code != 400) break
                    }
                } catch (ex: Exception) {
                    lastError = ex
                    if (ex is UnknownHostException || ex is ConnectException) throw ex
                    if (ex.message?.contains("HTTP 401") == true || ex.message?.contains("HTTP 403") == true) {
                        throw ex
                    }
                    break
                }
            }
        }

        throw (lastError ?: IOException("Gemini API yanıt vermedi."))
    }

    private fun buildResponseSchema(): JSONObject {
        return JSONObject().apply {
            put("type", "OBJECT")
            put(
                "properties",
                JSONObject().apply {
                    put("dusunce", JSONObject().put("type", "STRING"))
                    put("sesli_bilgi", JSONObject().put("type", "STRING").put("nullable", true))
                    put(
                        "aksiyon",
                        JSONObject().apply {
                            put("type", "STRING")
                            put("enum", JSONArray(AgentAction.entries.map { it.name }))
                        }
                    )
                    put("x", JSONObject().put("type", "INTEGER").put("nullable", true))
                    put("y", JSONObject().put("type", "INTEGER").put("nullable", true))
                    put("x2", JSONObject().put("type", "INTEGER").put("nullable", true))
                    put("y2", JSONObject().put("type", "INTEGER").put("nullable", true))
                    put("sure_ms", JSONObject().put("type", "INTEGER").put("nullable", true))
                    put("metin", JSONObject().put("type", "STRING").put("nullable", true))
                    put("onay_mesaji", JSONObject().put("type", "STRING").put("nullable", true))
                }
            )
            put("required", JSONArray(listOf("dusunce", "aksiyon")))
        }
    }

    private fun parseAgentDecision(rawJson: String): AgentDecision {
        val stripped = rawJson.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        val firstBrace = stripped.indexOf('{')
        val lastBrace = stripped.lastIndexOf('}')
        val cleaned = if (firstBrace >= 0 && lastBrace > firstBrace) {
            stripped.substring(firstBrace, lastBrace + 1)
        } else {
            stripped
        }

        val obj = JSONObject(cleaned)

        fun optNullableInt(key: String): Int? =
            if (obj.isNull(key) || !obj.has(key)) null else obj.optInt(key)

        fun optNullableString(key: String): String? =
            if (obj.isNull(key) || !obj.has(key)) null else obj.optString(key).takeIf { it.isNotBlank() }

        return AgentDecision(
            dusunce = obj.optString("dusunce", ""),
            sesliBilgi = optNullableString("sesli_bilgi"),
            aksiyon = AgentAction.fromString(obj.optString("aksiyon")),
            x = optNullableInt("x"),
            y = optNullableInt("y"),
            x2 = optNullableInt("x2"),
            y2 = optNullableInt("y2"),
            sureMs = obj.optLong("sure_ms", 300L).coerceAtLeast(100L),
            metin = optNullableString("metin"),
            onayMesaji = optNullableString("onay_mesaji")
        )
    }
}
