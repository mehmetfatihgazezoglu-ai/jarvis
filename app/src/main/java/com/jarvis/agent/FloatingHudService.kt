package com.jarvis.agent

import android.animation.ValueAnimator
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class FloatingHudService : Service() {

    enum class HudState {
        IDLE,
        LISTENING,
        ANALYZING,
        ACTING
    }

    companion object {
        private const val CHANNEL_ID = "jarvis_floating_hud"
        private const val NOTIFICATION_ID = 1002
        const val EXTRA_PENDING_COMMAND = "com.jarvis.agent.EXTRA_PENDING_COMMAND"
        const val EXTRA_WAKE_AND_LISTEN = "com.jarvis.agent.EXTRA_WAKE_AND_LISTEN"
        const val EXTRA_WAKE_COMMAND = "com.jarvis.agent.EXTRA_WAKE_COMMAND"

        @Volatile
        var instance: FloatingHudService? = null
            private set

        fun isRunning(): Boolean = instance != null

        fun updateState(state: HudState, statusText: String) {
            instance?.applyHudState(state, statusText)
        }

        fun setMinimized(minimized: Boolean) {
            instance?.applyMinimizedState(minimized)
        }

        fun submitTextCommand(command: String) {
            instance?.handleTextCommand(command)
        }

        fun showDiagnostic(message: String) {
            instance?.displayAiCard("Sistem Bilgisi", message)
        }

        fun showAiAnswerCard(title: String, body: String) {
            instance?.displayAiCard(title, body)
        }

        fun showTapFeedback(x: Float, y: Float) {
            instance?.triggerTapLaser(x, y)
        }

        fun showSwipeFeedback(x1: Float, y1: Float, x2: Float, y2: Float) {
            instance?.triggerSwipeLaser(x1, y1, x2, y2)
        }

        suspend fun setOverlayTemporarilyHidden(hidden: Boolean) {
            val service = instance ?: return
            withContext(Dispatchers.Main.immediate) {
                val visibility = if (hidden) View.INVISIBLE else View.VISIBLE
                service.hudContainer?.visibility = visibility
                service.tapOverlayView?.visibility = visibility
                service.confirmContainer?.visibility =
                    if (hidden) View.INVISIBLE else service.confirmVisibilityBeforeHide
            }
        }

        suspend fun requestUserConfirmation(message: String): Boolean {
            val service = instance ?: return false
            return service.showConfirmationDialog(message)
        }

        fun dismissConfirmationIfShowing() {
            instance?.dismissConfirmation(approved = false)
        }
    }

    private lateinit var windowManager: WindowManager
    private lateinit var voiceManager: VoiceManager
    private lateinit var agentClient: GeminiAgentClient

    private val mainHandler = Handler(Looper.getMainLooper())
    private val hudScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val quickChatHistory = mutableListOf<ChatTurn>()

    private var hudContainer: LinearLayout? = null
    private var hudParams: WindowManager.LayoutParams? = null
    private var coreView: ApexVisorReticleView? = null
    private var expandedStrip: LinearLayout? = null
    private var statusTextView: TextView? = null
    private var textInputRow: LinearLayout? = null
    private var hudModeToggleBtn: Button? = null
    private var commandEditText: EditText? = null
    private var aiAnswerContainer: LinearLayout? = null
    private var aiAnswerTitleView: TextView? = null
    private var aiAnswerTextView: TextView? = null

    private var isMinimized: Boolean = false
    private var isTextInputVisible: Boolean = false
    private var isAiChatMode: Boolean = false
    private val opacityPresets = listOf(0.40f, 0.65f, 0.88f)
    private var opacityPresetIndex = 0

    private var tapOverlayView: TapFeedbackOverlayView? = null
    private var confirmContainer: LinearLayout? = null
    private var confirmVisibilityBeforeHide: Int = View.GONE
    private var pendingConfirmation: CompletableDeferred<Boolean>? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        createNotificationChannel()
        startHudForeground()

        voiceManager = VoiceManager(
            context = this,
            onCommandRecognized = { command ->
                applyMinimizedState(false)
                agentClient.startGoal(command)
            },
            onListeningChanged = { listening ->
                if (listening) {
                    applyMinimizedState(false)
                    applyHudState(HudState.LISTENING, "Dinliyor")
                } else if (!agentClient.isTaskRunning()) {
                    applyHudState(HudState.IDLE, "Hazır")
                }
            },
            onErrorMessage = { error ->
                applyHudState(HudState.IDLE, error)
            },
            onRmsChanged = { level ->
                mainHandler.post {
                    coreView?.setAudioLevel(level)
                }
            }
        )

        agentClient = GeminiAgentClient(this, voiceManager)

        attachTapFeedbackLayer()
        attachApexVisorHud()
        JarvisHomeWidgetProvider.requestUpdateAll(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val pendingCommand = intent?.getStringExtra(EXTRA_PENDING_COMMAND)?.trim().orEmpty()
        val wakeCommand = intent?.getStringExtra(EXTRA_WAKE_COMMAND)?.trim().orEmpty()
        val wakeAndListen = intent?.getBooleanExtra(EXTRA_WAKE_AND_LISTEN, false) == true

        when {
            wakeCommand.isNotEmpty() -> {
                mainHandler.postDelayed({
                    triggerWakeAnimation()
                    handleTextCommand(wakeCommand)
                }, 250L)
            }

            wakeAndListen -> {
                mainHandler.postDelayed({
                    triggerWakeAnimation()
                    applyMinimizedState(false)
                    applyHudState(HudState.LISTENING, "Uyanıyor...")
                    voiceManager.speak("Buyurun Efendim.")
                    mainHandler.postDelayed({
                        voiceManager.startListening()
                    }, 950L)
                }, 220L)
            }

            pendingCommand.isNotEmpty() -> {
                mainHandler.postDelayed({
                    handleTextCommand(pendingCommand)
                }, 300L)
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        dismissConfirmation(approved = false)
        hudScope.cancel()
        agentClient.shutdown()
        voiceManager.release()
        removeViewsSafely()
        instance = null
        JarvisHomeWidgetProvider.requestUpdateAll(this)
        super.onDestroy()
    }

    private fun startHudForeground() {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("J.A.R.V.I.S. Apex Visor HUD")
            .setContentText("Şeffaf optik kontrol çekirdeği aktif.")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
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

    private fun attachTapFeedbackLayer() {
        val overlay = TapFeedbackOverlayView(this)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        tapOverlayView = overlay
        windowManager.addView(overlay, params)
    }

    /**
     * Apex Visor Mikro HUD (Skydive ötesi nesil):
     * - Çift ters-dönen jiroskopik optik halka + 45° taktik köşeler + canlı ses dalgası ekolayzırı
     * - "Jarvis Uyan" şok dalgası animasyonu
     * - Kenara mıknatıslı yapışma + şeffaflık döngüsü (◎)
     * - Tek dokunuş Ekranı Özetle (Özet), Yaz (Ajan/AI) ve Kırmızı Acil DUR
     */
    private fun attachApexVisorHud() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(5), dp(4), dp(6), dp(4))
            background = buildTransparentGlassBackground(radiusDp = 18)
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val core = ApexVisorReticleView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            contentDescription = "J.A.R.V.I.S. Apex Optik Çekirdek"
        }

        val strip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(6)
            }
        }

        val statusText = TextView(this).apply {
            text = "Hazır"
            setTextColor(Color.parseColor("#E4FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            maxLines = 1
            maxWidth = dp(92)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(5)
            }
        }

        val summaryBtn = createMicroHudButton("Özet") {
            toggleTextInputBar(false)
            agentClient.summarizeCurrentScreen()
        }

        val typeToggleBtn = createMicroHudButton("Yaz") {
            toggleTextInputBar(!isTextInputVisible)
        }

        val opacityBtn = createMicroHudButton("◎") {
            cycleGlassOpacity()
        }

        val stopButton = Button(this).apply {
            text = "DUR"
            isAllCaps = true
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setPadding(dp(7), dp(4), dp(7), dp(4))
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CCDC2626"))
                cornerRadius = dp(10).toFloat()
            }
            setOnClickListener {
                toggleTextInputBar(false)
                voiceManager.stopListening()
                agentClient.emergencyStop(silent = false, minimizeHud = true)
            }
        }

        strip.addView(statusText)
        strip.addView(summaryBtn)
        strip.addView(typeToggleBtn)
        strip.addView(opacityBtn)
        strip.addView(stopButton)

        topRow.addView(core)
        topRow.addView(strip)

        // Yazılı komut / Normal AI giriş satırı
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(2), dp(6), dp(2), dp(2))
        }

        val modeToggleBtn = Button(this).apply {
            text = "Ajan"
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(7), dp(6), dp(7), dp(6))
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#6618181B"))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.parseColor("#4DFFFFFF"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(5)
            }
            setOnClickListener {
                isAiChatMode = !isAiChatMode
                updateHudInputModeUi()
            }
        }

        val inputField = EditText(this).apply {
            hint = "Komut yazın..."
            setHintTextColor(Color.parseColor("#99A1A1AA"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPadding(dp(9), dp(6), dp(9), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#99000000"))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.parseColor("#4DFFFFFF"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(166), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(5)
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    submitFromFloatingInput()
                    true
                } else {
                    false
                }
            }
        }

        val sendTextBtn = Button(this).apply {
            text = "Gönder"
            isAllCaps = false
            setTextColor(Color.BLACK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setPadding(dp(9), dp(6), dp(9), dp(6))
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E6FFFFFF"))
                cornerRadius = dp(8).toFloat()
            }
            setOnClickListener { submitFromFloatingInput() }
        }

        inputRow.addView(modeToggleBtn)
        inputRow.addView(inputField)
        inputRow.addView(sendTextBtn)

        // Normal AI / Ekran Özeti cam yanıt kartı
        val answerCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(9), dp(7), dp(9), dp(7))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC09090B"))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor("#40FFFFFF"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(274), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        }

        val answerHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val answerTitle = TextView(this).apply {
            text = "J.A.R.V.I.S. AI"
            setTextColor(Color.parseColor("#A1A1AA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val closeAnswerBtn = Button(this).apply {
            text = "×"
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(6), dp(0), dp(6), dp(0))
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            background = null
            setOnClickListener {
                answerCard.visibility = View.GONE
            }
        }

        answerHeader.addView(answerTitle)
        answerHeader.addView(closeAnswerBtn)

        val answerScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val answerBody = TextView(this).apply {
            text = ""
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 8
            setPadding(0, dp(3), 0, 0)
        }
        answerScroll.addView(answerBody)

        answerCard.addView(answerHeader)
        answerCard.addView(answerScroll)

        root.addView(topRow)
        root.addView(inputRow)
        root.addView(answerCard)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(10)
            y = dp(96)
        }

        setupDragAndTapTouchListener(core, params, root)

        hudContainer = root
        hudParams = params
        coreView = core
        expandedStrip = strip
        statusTextView = statusText
        textInputRow = inputRow
        hudModeToggleBtn = modeToggleBtn
        commandEditText = inputField
        aiAnswerContainer = answerCard
        aiAnswerTitleView = answerTitle
        aiAnswerTextView = answerBody

        windowManager.addView(root, params)
    }

    private fun createMicroHudButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.parseColor("#F4F4F5"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(7), dp(4), dp(7), dp(4))
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#5918181B"))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor("#4DFFFFFF"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(4)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun cycleGlassOpacity() {
        opacityPresetIndex = (opacityPresetIndex + 1) % opacityPresets.size
        val radius = if (isMinimized) 24 else 18
        hudContainer?.background = buildTransparentGlassBackground(radius)
    }

    private fun triggerWakeAnimation() {
        mainHandler.post {
            coreView?.triggerWakeShockwave()
        }
    }

    private fun updateHudInputModeUi() {
        val btn = hudModeToggleBtn ?: return
        val field = commandEditText ?: return
        if (isAiChatMode) {
            btn.text = "AI"
            btn.setTextColor(Color.BLACK)
            btn.background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(8).toFloat()
            }
            field.hint = "AI'ye sor..."
        } else {
            btn.text = "Ajan"
            btn.setTextColor(Color.WHITE)
            btn.background = GradientDrawable().apply {
                setColor(Color.parseColor("#6618181B"))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.parseColor("#4DFFFFFF"))
            }
            field.hint = "Komut yazın..."
        }
    }

    private fun buildTransparentGlassBackground(radiusDp: Int): GradientDrawable {
        val alphaFloat = opacityPresets[opacityPresetIndex]
        val bgAlpha = (alphaFloat * 255).toInt().coerceIn(70, 230)
        return GradientDrawable().apply {
            setColor(Color.argb(bgAlpha, 9, 9, 11))
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1), Color.parseColor("#47FFFFFF"))
        }
    }

    private fun submitFromFloatingInput() {
        val text = commandEditText?.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) {
            toggleTextInputBar(false)
            return
        }
        commandEditText?.setText("")
        toggleTextInputBar(false)
        if (isAiChatMode) {
            askQuickAiFromHud(text)
        } else {
            handleTextCommand(text)
        }
    }

    private fun askQuickAiFromHud(question: String) {
        applyHudState(HudState.ANALYZING, "AI düşünüyor")
        displayAiCard("J.A.R.V.I.S. AI", "Düşünüyor...")

        val snapshot = quickChatHistory.toList()
        quickChatHistory.add(ChatTurn(role = "user", text = question))

        hudScope.launch {
            val result = GeminiAgentClient.askNormalAi(
                context = this@FloatingHudService,
                userMessage = question,
                history = snapshot
            )
            applyHudState(HudState.IDLE, "Hazır")
            result.onSuccess { reply ->
                quickChatHistory.add(ChatTurn(role = "model", text = reply))
                displayAiCard("J.A.R.V.I.S. AI", reply)
            }.onFailure { err ->
                displayAiCard("Bağlantı Bilgisi", err.message ?: "AI yanıt veremedi.")
            }
        }
    }

    private fun handleTextCommand(command: String) {
        mainHandler.post {
            val cleaned = command.trim()
            if (cleaned.isEmpty()) return@post
            aiAnswerContainer?.visibility = View.GONE
            agentClient.startGoal(cleaned)
        }
    }

    private fun displayAiCard(title: String, message: String) {
        mainHandler.post {
            val cleaned = message.trim()
            if (cleaned.isEmpty()) return@post
            if (isMinimized) {
                applyMinimizedState(false)
            }
            aiAnswerTitleView?.text = title
            aiAnswerTextView?.text = cleaned
            aiAnswerContainer?.visibility = View.VISIBLE
        }
    }

    private fun toggleTextInputBar(show: Boolean) {
        mainHandler.post {
            isTextInputVisible = show
            if (show && isMinimized) {
                isMinimized = false
                expandedStrip?.visibility = View.VISIBLE
            }
            textInputRow?.visibility = if (show) View.VISIBLE else View.GONE

            val params = hudParams ?: return@post
            val container = hudContainer ?: return@post

            params.flags = if (show) {
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            } else {
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            }
            windowManager.updateViewLayout(container, params)

            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            if (show) {
                commandEditText?.requestFocus()
                commandEditText?.postDelayed({
                    commandEditText?.let { imm.showSoftInput(it, InputMethodManager.SHOW_IMPLICIT) }
                }, 80L)
            } else {
                commandEditText?.windowToken?.let { token ->
                    imm.hideSoftInputFromWindow(token, 0)
                }
            }
        }
    }

    private fun applyMinimizedState(minimized: Boolean) {
        mainHandler.post {
            isMinimized = minimized
            if (minimized) {
                isTextInputVisible = false
                textInputRow?.visibility = View.GONE
                aiAnswerContainer?.visibility = View.GONE
                expandedStrip?.visibility = View.GONE
                hudContainer?.setPadding(dp(3), dp(3), dp(3), dp(3))
                hudContainer?.background = buildTransparentGlassBackground(radiusDp = 24)
                val params = hudParams
                val container = hudContainer
                if (params != null && container != null) {
                    params.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                    windowManager.updateViewLayout(container, params)
                }
            } else {
                expandedStrip?.visibility = View.VISIBLE
                hudContainer?.setPadding(dp(5), dp(4), dp(6), dp(4))
                hudContainer?.background = buildTransparentGlassBackground(radiusDp = 18)
            }
        }
    }

    private fun setupDragAndTapTouchListener(
        dragHandle: View,
        params: WindowManager.LayoutParams,
        container: View
    ) {
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var moved = false

        dragHandle.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    moved = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > dp(6) || abs(dy) > dp(6)) {
                        moved = true
                    }
                    params.x = initialX + dx
                    params.y = initialY + dy
                    runCatching { windowManager.updateViewLayout(container, params) }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        if (isMinimized) {
                            applyMinimizedState(false)
                            triggerWakeAnimation()
                        } else if (agentClient.isTaskRunning()) {
                            agentClient.emergencyStop(silent = false, minimizeHud = true)
                        } else {
                            voiceManager.startListening()
                        }
                    } else {
                        snapHudToNearestEdge(params, container)
                    }
                    true
                }

                else -> false
            }
        }
    }

    /**
     * Sürükleme bırakıldığında HUD'ı yumuşak animasyonla en yakın ekran kenarına mıknatıslar.
     */
    private fun snapHudToNearestEdge(params: WindowManager.LayoutParams, container: View) {
        val screenWidth = resources.displayMetrics.widthPixels
        val hudWidth = container.width.coerceAtLeast(dp(44))
        val margin = dp(10)
        val center = params.x + hudWidth / 2
        val targetX = if (center < screenWidth / 2) {
            margin
        } else {
            (screenWidth - hudWidth - margin).coerceAtLeast(margin)
        }

        val startX = params.x
        ValueAnimator.ofInt(startX, targetX).apply {
            duration = 220L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                params.x = anim.animatedValue as Int
                runCatching { windowManager.updateViewLayout(container, params) }
            }
            start()
        }
    }

    private fun applyHudState(state: HudState, statusText: String) {
        mainHandler.post {
            coreView?.setState(state)
            statusTextView?.text = statusText
        }
    }

    private fun triggerTapLaser(x: Float, y: Float) {
        mainHandler.post {
            tapOverlayView?.triggerTapLock(x, y)
        }
    }

    private fun triggerSwipeLaser(x1: Float, y1: Float, x2: Float, y2: Float) {
        mainHandler.post {
            tapOverlayView?.triggerSwipeVector(x1, y1, x2, y2)
        }
    }

    private suspend fun showConfirmationDialog(message: String): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        pendingConfirmation = deferred

        withContext(Dispatchers.Main.immediate) {
            removeConfirmView()

            val dialogCard = LinearLayout(this@FloatingHudService).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(20), dp(20), dp(20))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#E609090B"))
                    cornerRadius = dp(10).toFloat()
                    setStroke(dp(1), Color.WHITE)
                }
            }

            val titleView = TextView(this@FloatingHudService).apply {
                text = "Kritik İşlem Onayı"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            }

            val bodyView = TextView(this@FloatingHudService).apply {
                text = message
                setTextColor(Color.parseColor("#D4D4D8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setPadding(0, dp(8), 0, dp(16))
            }

            val buttonRow = LinearLayout(this@FloatingHudService).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }

            val cancelBtn = Button(this@FloatingHudService).apply {
                text = "İptal"
                isAllCaps = false
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#18181B"))
                    cornerRadius = dp(6).toFloat()
                    setStroke(dp(1), Color.parseColor("#52525B"))
                }
                setPadding(dp(16), dp(8), dp(16), dp(8))
                setOnClickListener { dismissConfirmation(approved = false) }
            }

            val approveBtn = Button(this@FloatingHudService).apply {
                text = "Onayla"
                isAllCaps = false
                setTextColor(Color.BLACK)
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                background = GradientDrawable().apply {
                    setColor(Color.WHITE)
                    cornerRadius = dp(6).toFloat()
                }
                setPadding(dp(18), dp(8), dp(18), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(10) }
                setOnClickListener { dismissConfirmation(approved = true) }
            }

            buttonRow.addView(cancelBtn)
            buttonRow.addView(approveBtn)

            dialogCard.addView(titleView)
            dialogCard.addView(bodyView)
            dialogCard.addView(buttonRow)

            val params = WindowManager.LayoutParams(
                dp(300),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_DIM_BEHIND,
                PixelFormat.TRANSLUCENT
            ).apply {
                dimAmount = 0.55f
                gravity = Gravity.CENTER
            }

            confirmContainer = dialogCard
            confirmVisibilityBeforeHide = View.VISIBLE
            windowManager.addView(dialogCard, params)
        }

        return deferred.await()
    }

    private fun dismissConfirmation(approved: Boolean) {
        mainHandler.post {
            removeConfirmView()
            pendingConfirmation?.complete(approved)
            pendingConfirmation = null
        }
    }

    private fun removeConfirmView() {
        confirmContainer?.let { view ->
            runCatching { windowManager.removeView(view) }
        }
        confirmContainer = null
        confirmVisibilityBeforeHide = View.GONE
    }

    private fun removeViewsSafely() {
        removeConfirmView()
        hudContainer?.let { runCatching { windowManager.removeView(it) } }
        tapOverlayView?.let { runCatching { windowManager.removeView(it) } }
        hudContainer = null
        tapOverlayView = null
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "J.A.R.V.I.S. Apex Visor HUD",
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    /**
     * Apex Visor Çift Jiroskopik Optik Çekirdek:
     * - Dış ve iç ters yönde dönen hassas yaylar
     * - 4 yönlü optik nişangah + 45° taktik mikro çentikler
     * - Dinleme sırasında 5 çubuklu canlı ses dalgası ekolayzırı
     * - "Jarvis Uyan" tetiklendiğinde genişleyen şok dalgası darbesi
     */
    private class ApexVisorReticleView(context: Context) : View(context) {
        private var currentState: HudState = HudState.IDLE
        private var outerAngle = 0f
        private var innerAngle = 0f
        private var pulseAlpha = 235
        private var audioLevel = 0f
        private var shockwaveProgress = 1f
        private var shockwaveAnimator: ValueAnimator? = null

        private val outerArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3.2f
            strokeCap = Paint.Cap.ROUND
        }

        private val innerArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.0f
            strokeCap = Paint.Cap.ROUND
        }

        private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.4f
            color = Color.parseColor("#88FFFFFF")
        }

        private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.4f
            strokeCap = Paint.Cap.ROUND
        }

        private val centerDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        private val shockPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.6f
            color = Color.WHITE
        }

        private val outerBounds = RectF()
        private val innerBounds = RectF()

        private val rotationAnimator = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 3000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                val angle = it.animatedValue as Float
                outerAngle = angle
                innerAngle = -angle * 1.5f
                pulseAlpha = if (currentState == HudState.ACTING) {
                    val wave = sin(Math.toRadians(angle.toDouble() * 4))
                    (145 + (95 * wave)).toInt().coerceIn(80, 245)
                } else {
                    235
                }
                invalidate()
            }
            start()
        }

        fun setState(state: HudState) {
            currentState = state
            rotationAnimator.duration = when (state) {
                HudState.IDLE -> 3200L
                HudState.LISTENING -> 1300L
                HudState.ANALYZING -> 950L
                HudState.ACTING -> 750L
            }
            invalidate()
        }

        fun setAudioLevel(level: Float) {
            audioLevel = level.coerceIn(0f, 1f)
            invalidate()
        }

        fun triggerWakeShockwave() {
            shockwaveAnimator?.cancel()
            shockwaveAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 650L
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    shockwaveProgress = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        override fun onDetachedFromWindow() {
            rotationAnimator.cancel()
            shockwaveAnimator?.cancel()
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val outerR = (minOf(width, height) / 2f) - 4f
            val innerR = outerR * 0.68f

            val activeColor = when (currentState) {
                HudState.IDLE -> Color.parseColor("#38BDF8")       // Sakin mavi
                HudState.LISTENING -> Color.parseColor("#2DD4BF")  // Parlak turkuaz
                HudState.ANALYZING -> Color.parseColor("#A855F7")  // Mor
                HudState.ACTING -> Color.parseColor("#22D3EE")     // Camgöbeği
            }

            // 4 ana yön optik nişangah çentikleri
            val tickLen = 4.2f
            canvas.drawLine(cx, cy - outerR, cx, cy - outerR + tickLen, tickPaint)
            canvas.drawLine(cx, cy + outerR - tickLen, cx, cy + outerR, tickPaint)
            canvas.drawLine(cx - outerR, cy, cx - outerR + tickLen, cy, tickPaint)
            canvas.drawLine(cx + outerR - tickLen, cy, cx + outerR, cy, tickPaint)

            // 45° taktik köşe mikro izleri
            for (deg in listOf(45.0, 135.0, 225.0, 315.0)) {
                val rad = Math.toRadians(deg)
                val sx = cx + (cos(rad) * (outerR - 2.5f)).toFloat()
                val sy = cy + (sin(rad) * (outerR - 2.5f)).toFloat()
                val ex = cx + (cos(rad) * outerR).toFloat()
                val ey = cy + (sin(rad) * outerR).toFloat()
                canvas.drawLine(sx, sy, ex, ey, tickPaint)
            }

            // Dış jiroskop yayı (saat yönü)
            outerArcPaint.color = activeColor
            outerArcPaint.alpha = pulseAlpha
            outerBounds.set(cx - outerR, cy - outerR, cx + outerR, cy + outerR)
            canvas.drawArc(outerBounds, outerAngle, 86f, false, outerArcPaint)
            canvas.drawArc(outerBounds, outerAngle + 180f, 86f, false, outerArcPaint)

            // İç ters-dönen jiroskop yayı (saat yönü tersi)
            innerArcPaint.color = Color.WHITE
            innerArcPaint.alpha = (pulseAlpha * 0.55f).toInt()
            innerBounds.set(cx - innerR, cy - innerR, cx + innerR, cy + innerR)
            canvas.drawArc(innerBounds, innerAngle, 58f, false, innerArcPaint)
            canvas.drawArc(innerBounds, innerAngle + 180f, 58f, false, innerArcPaint)

            // Dinleme modunda 5 çubuklu canlı ses dalgası ekolayzırı
            if (currentState == HudState.LISTENING) {
                wavePaint.color = activeColor
                wavePaint.alpha = 240
                val barSpacing = 4.2f
                val basePhase = Math.toRadians(outerAngle.toDouble() * 3.0)
                for (i in -2..2) {
                    val bx = cx + i * barSpacing
                    val waveFactor = 0.45f + 0.55f * abs(sin(basePhase + i * 0.9)).toFloat()
                    val energy = (0.28f + audioLevel * 0.72f) * waveFactor
                    val halfH = (innerR * 0.55f * energy).coerceAtLeast(2.2f)
                    canvas.drawLine(bx, cy - halfH, bx, cy + halfH, wavePaint)
                }
            } else {
                centerDotPaint.color = activeColor
                centerDotPaint.alpha = pulseAlpha
                canvas.drawCircle(cx, cy, outerR * 0.21f, centerDotPaint)
            }

            // "Jarvis Uyan" şok dalgası darbesi
            if (shockwaveProgress < 1f) {
                shockPaint.alpha = ((1f - shockwaveProgress) * 230).toInt().coerceIn(0, 230)
                val shockR = innerR * 0.4f + shockwaveProgress * (outerR * 0.72f)
                canvas.drawCircle(cx, cy, shockR, shockPaint)
            }
        }
    }

    /**
     * Taktik Lazer Hedef Kilitlenme & Kaydırma Vektörü Katmanı:
     * - Dokunuşta çift eş merkezli lazer halkası + 4 yönlü nişangah + [x, y] koordinat etiketi
     * - Kaydırmada yönlü ışın izi + hareketli başlık darbesi
     */
    private class TapFeedbackOverlayView(context: Context) : View(context) {
        private var modeSwipe = false
        private var tapX = -1f
        private var tapY = -1f
        private var endX = -1f
        private var endY = -1f
        private var progress = 1f
        private var animator: ValueAnimator? = null

        private val outerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5.5f
            color = Color.parseColor("#38BDF8")
        }

        private val innerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.5f
            color = Color.WHITE
        }

        private val crosshairPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.2f
            color = Color.parseColor("#22D3EE")
        }

        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#38BDF8")
        }

        private val coordTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 26f
            typeface = Typeface.MONOSPACE
        }

        fun triggerTapLock(x: Float, y: Float) {
            modeSwipe = false
            tapX = x
            tapY = y
            startProgressAnim(560L)
        }

        fun triggerSwipeVector(x1: Float, y1: Float, x2: Float, y2: Float) {
            modeSwipe = true
            tapX = x1
            tapY = y1
            endX = x2
            endY = y2
            startProgressAnim(520L)
        }

        private fun startProgressAnim(durationMs: Long) {
            animator?.cancel()
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = durationMs
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    progress = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (tapX < 0f || tapY < 0f || progress >= 1f) return

            val alpha = ((1f - progress) * 255).toInt().coerceIn(0, 255)

            if (modeSwipe) {
                val curX = tapX + (endX - tapX) * progress
                val curY = tapY + (endY - tapY) * progress
                outerRingPaint.alpha = alpha
                dotPaint.alpha = alpha
                canvas.drawLine(tapX, tapY, curX, curY, outerRingPaint)
                canvas.drawCircle(curX, curY, 14f, dotPaint)
                innerRingPaint.alpha = alpha
                canvas.drawCircle(curX, curY, 24f, innerRingPaint)
                return
            }

            val outerRadius = 18f + (progress * 66f)
            val innerRadius = 10f + (progress * 32f)

            outerRingPaint.alpha = alpha
            innerRingPaint.alpha = (alpha * 0.85f).toInt()
            crosshairPaint.alpha = (alpha * 0.75f).toInt()
            dotPaint.alpha = (alpha * 0.55f).toInt()
            coordTextPaint.alpha = alpha

            // Çift eş merkezli lazer hedef halkası
            canvas.drawCircle(tapX, tapY, outerRadius, outerRingPaint)
            canvas.drawCircle(tapX, tapY, innerRadius, innerRingPaint)
            canvas.drawCircle(tapX, tapY, 8f * (1f - progress * 0.4f), dotPaint)

            // 4 yönlü nişangah çizgileri
            val gap = 14f
            val arm = 36f + progress * 18f
            canvas.drawLine(tapX - arm, tapY, tapX - gap, tapY, crosshairPaint)
            canvas.drawLine(tapX + gap, tapY, tapX + arm, tapY, crosshairPaint)
            canvas.drawLine(tapX, tapY - arm, tapX, tapY - gap, crosshairPaint)
            canvas.drawLine(tapX, tapY + gap, tapX, tapY + arm, crosshairPaint)

            // Monospace koordinat etiketi
            val label = "[${tapX.toInt()}, ${tapY.toInt()}]"
            canvas.drawText(label, tapX + 26f, (tapY - 24f).coerceAtLeast(44f), coordTextPaint)
        }
    }
}
