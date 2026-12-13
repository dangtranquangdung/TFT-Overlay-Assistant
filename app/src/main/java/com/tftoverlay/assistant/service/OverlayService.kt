package com.tftoverlay.assistant.service

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.tftoverlay.assistant.MainActivity
import com.tftoverlay.assistant.R
import com.tftoverlay.assistant.ai.LocalLlamaEngine
import com.tftoverlay.assistant.ai.TftAiClient
import com.tftoverlay.assistant.data.SettingsStore
import com.tftoverlay.assistant.model.AiMode
import com.tftoverlay.assistant.model.AnalysisTaskMode
import com.tftoverlay.assistant.model.AppSettings
import com.tftoverlay.assistant.model.InferenceMetrics
import com.tftoverlay.assistant.model.TftAdvice
import com.tftoverlay.assistant.ocr.ScreenOcrHelper
import com.tftoverlay.assistant.validator.PlanValidator
import com.tftoverlay.assistant.validator.ValidatedPlanResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlin.math.abs

class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var settingsStore: SettingsStore
    private val aiClient = TftAiClient()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var screenOcrHelper: ScreenOcrHelper? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var analyzeJob: Job? = null
    private var qaJob: Job? = null
    private var autoRoundJob: Job? = null

    private var bubbleView: View? = null
    private var bubbleParams: WindowManager.LayoutParams? = null

    private var panelView: View? = null
    private var panelParams: WindowManager.LayoutParams? = null

    @Volatile
    private var isExpanded = false
    private var isSettingsVisible = false
    private var isQaTabActive = false
    private var isOcrRawVisible = false
    private var isThinkingExpanded = false
    private var isListeningVoice = false
    private var isDestroyed = false
    private var autoRoundEnabled = true
    private var lastAnalyzedStage: String? = null
    private var pendingStageCandidate: String? = null

    private var selectedTaskMode: AnalysisTaskMode = AnalysisTaskMode.FULL_ROUND
    private var latestValidatedPlan: ValidatedPlanResult? = null
    private var latestThinkingBlock: String? = null
    private var showingFilteredPlan = true

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        settingsStore = SettingsStore(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val projectionData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_PROJECTION_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_PROJECTION_DATA)
        }

        if (resultCode != Activity.RESULT_OK || projectionData == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        // Android 14/15 requires startForeground with FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        // BEFORE acquiring MediaProjection.
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mediaProjection = projectionManager.getMediaProjection(resultCode, projectionData)
        if (mediaProjection == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        screenOcrHelper?.release()
        screenOcrHelper = ScreenOcrHelper(
            context = this,
            mediaProjection = mediaProjection,
            onProjectionStopped = {
                serviceScope.launch {
                    stopSelf()
                }
            }
        )

        val loadedSettings = settingsStore.load()
        autoRoundEnabled = loadedSettings.autoAnalyzeOnNewRound
        lastAnalyzedStage = null
        pendingStageCandidate = null

        setupOverlayViews()
        _isRunning.value = true

        if (autoRoundEnabled) {
            startAutoRoundWatcher()
        }

        if (loadedSettings.autoLaunchTft) {
            serviceScope.launch {
                delay(250L)
                if (!isDestroyed) {
                    launchTftMobile(this@OverlayService)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    /**
     * Tính kích thước hình chữ nhật nằm ngang chuẩn cho màn hình TFT Mobile.
     * Bắt buộc dùng width/height pixel cố định thay vì WRAP_CONTENT để ScrollView bên trong
     * có viewport giới hạn rõ ràng và cuộn ngón tay lên xuống mượt mà 60fps.
     */
    private fun computeHorizontalPanelSize(): Pair<Int, Int> {
        val screenW = resources.displayMetrics.widthPixels.coerceAtLeast(360)
        val screenH = resources.displayMetrics.heightPixels.coerceAtLeast(360)
        return if (screenW >= screenH) {
            val w = minOf((screenW * 0.66f).toInt(), dp(580)).coerceAtLeast(dp(340))
            val h = minOf((screenH * 0.60f).toInt(), dp(244)).coerceAtLeast(dp(186))
            w to h
        } else {
            val w = (screenW * 0.94f).toInt().coerceAtLeast(dp(300))
            val h = minOf((screenH * 0.36f).toInt(), dp(264)).coerceAtLeast(dp(200))
            w to h
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (isDestroyed) return
        screenOcrHelper?.ensureDisplayMatchesCurrentScreen()

        val screenW = resources.displayMetrics.widthPixels.coerceAtLeast(360)
        val screenH = resources.displayMetrics.heightPixels.coerceAtLeast(360)

        val pView = panelView
        val pParams = panelParams
        if (pView != null && pParams != null) {
            val (newW, newH) = computeHorizontalPanelSize()
            pParams.width = newW
            pParams.height = newH
            pParams.x = pParams.x.coerceIn(dp(8), (screenW - newW - dp(8)).coerceAtLeast(dp(8)))
            pParams.y = pParams.y.coerceIn(dp(8), (screenH - newH - dp(8)).coerceAtLeast(dp(8)))
            runCatching { windowManager.updateViewLayout(pView, pParams) }
        }

        val bView = bubbleView
        val bParams = bubbleParams
        if (bView != null && bParams != null) {
            bParams.x = bParams.x.coerceIn(dp(8), (screenW - dp(68)).coerceAtLeast(dp(8)))
            bParams.y = bParams.y.coerceIn(dp(16), (screenH - dp(80)).coerceAtLeast(dp(16)))
            runCatching { windowManager.updateViewLayout(bView, bParams) }
        }
    }

    private fun setupOverlayViews() {
        removeOverlayViews()

        val themedContext = ContextThemeWrapper(this, R.style.Theme_TftOverlayAssistant)
        val inflater = LayoutInflater.from(themedContext)

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val screenW = resources.displayMetrics.widthPixels.coerceAtLeast(360)

        // 1. Collapsed Floating Bubble (with circular dog avatar — mặc định bám cạnh PHẢI)
        bubbleView = inflater.inflate(R.layout.overlay_bubble, null).apply {
            findViewById<ImageView>(R.id.bubble_icon)?.clipToOutline = true
        }
        bubbleParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screenW - dp(72)).coerceAtLeast(dp(12))
            y = dp(76)
        }
        attachBubbleDragAndClick(bubbleView!!, bubbleParams!!)
        windowManager.addView(bubbleView, bubbleParams)

        // 2. Expanded Landscape Horizontal Tactical HUD (cùng cạnh PHẢI với bóng nổi, không nhảy sang trái!)
        val (panelW, panelH) = computeHorizontalPanelSize()
        panelView = inflater.inflate(R.layout.overlay_panel, null).apply {
            findViewById<ImageView>(R.id.panel_coach_avatar)?.clipToOutline = true
            visibility = View.GONE
        }
        panelParams = WindowManager.LayoutParams(
            panelW,
            panelH,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screenW - panelW - dp(12)).coerceAtLeast(dp(8))
            y = dp(18)
        }
        bindPanelControls(panelView!!, panelParams!!)
        windowManager.addView(panelView, panelParams)
    }

    private fun attachBubbleDragAndClick(view: View, params: WindowManager.LayoutParams) {
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) moved = true
                    params.x = startX + dx
                    params.y = startY + dy
                    windowManager.updateViewLayout(view, params)
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        toggleExpanded(true)
                    } else {
                        val screenWidth = resources.displayMetrics.widthPixels
                        params.x = if (params.x + view.width / 2 < screenWidth / 2) {
                            16
                        } else {
                            (screenWidth - view.width - 16).coerceAtLeast(16)
                        }
                        windowManager.updateViewLayout(view, params)
                    }
                    true
                }

                else -> false
            }
        }
    }

    private fun bindPanelControls(root: View, params: WindowManager.LayoutParams) {
        val dragHandle = root.findViewById<View>(R.id.panel_drag_handle)
        val mainScroll = root.findViewById<ScrollView>(R.id.panel_main_scroll)
        val btnToggleAutoRound = root.findViewById<Button>(R.id.btn_toggle_auto_round)
        val btnMinimize = root.findViewById<Button>(R.id.btn_minimize)
        val btnStop = root.findViewById<Button>(R.id.btn_stop_service)
        val btnToggleSettings = root.findViewById<Button>(R.id.btn_toggle_settings)

        mainScroll.isSmoothScrollingEnabled = true
        mainScroll.isNestedScrollingEnabled = true

        // Tabs
        val btnTabAnalyze = root.findViewById<Button>(R.id.btn_tab_analyze)
        val btnTabQa = root.findViewById<Button>(R.id.btn_tab_qa)
        val analyzeTabContainer = root.findViewById<LinearLayout>(R.id.analyze_tab_container)
        val qaTabContainer = root.findViewById<LinearLayout>(R.id.qa_tab_container)

        // Settings views
        val settingsContainer = root.findViewById<LinearLayout>(R.id.settings_container)
        val radioGroup = root.findViewById<RadioGroup>(R.id.radio_mode_group)
        val radioCloud = root.findViewById<RadioButton>(R.id.radio_mode_cloud)
        val radioLocal = root.findViewById<RadioButton>(R.id.radio_mode_local)
        val inputApiKey = root.findViewById<EditText>(R.id.input_api_key)
        val inputGeminiModel = root.findViewById<EditText>(R.id.input_gemini_model)
        val inputLocalModelPath = root.findViewById<EditText>(R.id.input_local_model_path)
        val inputCpuThreads = root.findViewById<EditText>(R.id.input_cpu_threads)
        val inputLockedUnits = root.findViewById<EditText>(R.id.input_locked_units)
        val inputTemperature = root.findViewById<EditText>(R.id.input_temperature)
        val inputMaxTokens = root.findViewById<EditText>(R.id.input_max_tokens)
        val inputLatencyThreshold = root.findViewById<EditText>(R.id.input_latency_threshold)
        val checkUltraLowLatency = root.findViewById<CheckBox>(R.id.check_ultra_low_latency)
        val checkShowThinking = root.findViewById<CheckBox>(R.id.check_show_thinking)
        val btnSaveSettings = root.findViewById<Button>(R.id.btn_save_settings)

        // Task mode buttons (auto-tune max_tokens)
        val btnTaskFull = root.findViewById<Button>(R.id.btn_task_full)
        val btnTaskEconomy = root.findViewById<Button>(R.id.btn_task_economy)
        val btnTaskAugment = root.findViewById<Button>(R.id.btn_task_augment)
        val btnTaskHolder = root.findViewById<Button>(R.id.btn_task_holder)

        // Analyze views
        val btnAnalyze = root.findViewById<Button>(R.id.btn_analyze_round)
        val btnToggleThinking = root.findViewById<Button>(R.id.btn_toggle_thinking)
        val btnViewFiltered = root.findViewById<Button>(R.id.btn_view_filtered)
        val btnViewRawAi = root.findViewById<Button>(R.id.btn_view_raw_ai)
        val btnToggleOcrRaw = root.findViewById<Button>(R.id.btn_toggle_ocr_raw)
        val textStatus = root.findViewById<TextView>(R.id.text_status)
        val textOcrRaw = root.findViewById<TextView>(R.id.text_ocr_raw)

        // Knowledge Q&A views
        val inputQaQuestion = root.findViewById<EditText>(R.id.input_qa_question)
        val btnQaVoice = root.findViewById<Button>(R.id.btn_qa_voice)
        val btnQaSend = root.findViewById<Button>(R.id.btn_qa_send)
        val btnPresetItems = root.findViewById<Button>(R.id.btn_qa_preset_items)
        val btnPresetComp = root.findViewById<Button>(R.id.btn_qa_preset_comp)
        val btnPresetAugment = root.findViewById<Button>(R.id.btn_qa_preset_augment)

        fun renderAutoRoundButton() {
            btnToggleAutoRound.text = if (autoRoundEnabled) "Tự động: BẬT" else "Tự động: TẮT"
            btnToggleAutoRound.setBackgroundColor(
                Color.parseColor(if (autoRoundEnabled) "#065F46" else "#1E293B")
            )
            btnToggleAutoRound.setTextColor(
                Color.parseColor(if (autoRoundEnabled) "#A7F3D0" else "#94A3B8")
            )
        }
        renderAutoRoundButton()

        btnToggleAutoRound.setOnClickListener {
            autoRoundEnabled = !autoRoundEnabled
            val current = settingsStore.load()
            settingsStore.save(current.copy(autoAnalyzeOnNewRound = autoRoundEnabled))
            renderAutoRoundButton()
            if (autoRoundEnabled) {
                startAutoRoundWatcher()
                textStatus.text = "Đã BẬT tự động phân tích ngay khi sang vòng đấu mới."
            } else {
                autoRoundJob?.cancel()
                autoRoundJob = null
                textStatus.text = "Đã TẮT tự động theo vòng (bạn vẫn có thể bấm Phân tích ngay)."
            }
        }

        // Draggable header bar ONLY (không chặn sự kiện vuốt trượt ScrollView bên dưới)
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        dragHandle.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val screenW = resources.displayMetrics.widthPixels.coerceAtLeast(360)
                    val screenH = resources.displayMetrics.heightPixels.coerceAtLeast(360)
                    val maxX = (screenW - params.width - dp(4)).coerceAtLeast(0)
                    val maxY = (screenH - params.height - dp(4)).coerceAtLeast(0)
                    params.x = (startX + (event.rawX - touchX).toInt()).coerceIn(0, maxX)
                    params.y = (startY + (event.rawY - touchY).toInt()).coerceIn(0, maxY)
                    runCatching { windowManager.updateViewLayout(root, params) }
                    true
                }

                else -> false
            }
        }

        fun syncFocusability() {
            setPanelFocusable(isExpanded && (isSettingsVisible || isQaTabActive))
        }

        fun renderTaskModeButtons() {
            val map = listOf(
                AnalysisTaskMode.FULL_ROUND to btnTaskFull,
                AnalysisTaskMode.ECONOMY to btnTaskEconomy,
                AnalysisTaskMode.AUGMENT_PICK to btnTaskAugment,
                AnalysisTaskMode.ITEM_HOLDER to btnTaskHolder
            )
            for ((mode, button) in map) {
                val active = mode == selectedTaskMode
                button.setBackgroundColor(Color.parseColor(if (active) "#163054" else "#0E1A2D"))
                button.setTextColor(Color.parseColor(if (active) "#E0F2FE" else "#8EA6C4"))
            }
        }

        fun switchTab(openQa: Boolean) {
            isQaTabActive = openQa
            analyzeTabContainer.visibility = if (openQa) View.GONE else View.VISIBLE
            qaTabContainer.visibility = if (openQa) View.VISIBLE else View.GONE

            btnTabAnalyze.setBackgroundColor(Color.parseColor(if (!openQa) "#172D4C" else "#060D1A"))
            btnTabAnalyze.setTextColor(Color.parseColor(if (!openQa) "#F1F5F9" else "#89A0BE"))

            btnTabQa.setBackgroundColor(Color.parseColor(if (openQa) "#172D4C" else "#060D1A"))
            btnTabQa.setTextColor(Color.parseColor(if (openQa) "#F1F5F9" else "#89A0BE"))

            syncFocusability()
            mainScroll.post { mainScroll.smoothScrollTo(0, 0) }
        }

        fun populateSettingsInputs() {
            val current = settingsStore.load()
            if (current.aiMode == AiMode.CLOUD_GEMINI) {
                radioCloud.isChecked = true
            } else {
                radioLocal.isChecked = true
            }
            inputApiKey.setText(current.geminiApiKey)
            inputGeminiModel.setText(current.geminiModel)
            inputLocalModelPath.setText(current.localModelPath)
            inputCpuThreads.setText(current.cpuThreads.toString())
            inputLockedUnits.setText(current.lockedUnitsCsv)
            inputTemperature.setText(current.temperature.toString())
            inputMaxTokens.setText(current.maxTokens.toString())
            inputLatencyThreshold.setText(current.latencyAlertMs.toString())
            checkUltraLowLatency.isChecked = current.ultraLowLatencyMode
            checkShowThinking.isChecked = current.showThinkingBlock
            updateInputVisibility(current.aiMode, inputApiKey, inputGeminiModel, inputLocalModelPath, inputCpuThreads)
        }

        populateSettingsInputs()
        renderTaskModeButtons()

        btnTabAnalyze.setOnClickListener { switchTab(false) }
        btnTabQa.setOnClickListener { switchTab(true) }

        btnTaskFull.setOnClickListener {
            selectedTaskMode = AnalysisTaskMode.FULL_ROUND
            renderTaskModeButtons()
        }
        btnTaskEconomy.setOnClickListener {
            selectedTaskMode = AnalysisTaskMode.ECONOMY
            renderTaskModeButtons()
        }
        btnTaskAugment.setOnClickListener {
            selectedTaskMode = AnalysisTaskMode.AUGMENT_PICK
            renderTaskModeButtons()
        }
        btnTaskHolder.setOnClickListener {
            selectedTaskMode = AnalysisTaskMode.ITEM_HOLDER
            renderTaskModeButtons()
        }

        radioGroup.setOnCheckedChangeListener { _, checkedId ->
            val mode = if (checkedId == R.id.radio_mode_cloud) {
                AiMode.CLOUD_GEMINI
            } else {
                AiMode.LOCAL_LLAMA
            }
            updateInputVisibility(mode, inputApiKey, inputGeminiModel, inputLocalModelPath, inputCpuThreads)
        }

        btnToggleSettings.setOnClickListener {
            isSettingsVisible = !isSettingsVisible
            settingsContainer.visibility = if (isSettingsVisible) View.VISIBLE else View.GONE
            if (isSettingsVisible) populateSettingsInputs()
            syncFocusability()
        }

        btnSaveSettings.setOnClickListener {
            val selectedMode = if (radioCloud.isChecked) AiMode.CLOUD_GEMINI else AiMode.LOCAL_LLAMA
            val parsedThreads = inputCpuThreads.text.toString().trim().toIntOrNull()
                ?: AppSettings.DEFAULT_CPU_THREADS
            val parsedTemp = inputTemperature.text.toString().trim().toFloatOrNull()
                ?: AppSettings.DEFAULT_TEMPERATURE
            val parsedMaxTokens = inputMaxTokens.text.toString().trim().toIntOrNull()
                ?: AppSettings.DEFAULT_MAX_TOKENS
            val parsedLatencyMs = inputLatencyThreshold.text.toString().trim().toLongOrNull()
                ?: AppSettings.DEFAULT_LATENCY_ALERT_MS

            val current = settingsStore.load()
            val updated = current.copy(
                aiMode = selectedMode,
                geminiApiKey = inputApiKey.text.toString(),
                geminiModel = inputGeminiModel.text.toString(),
                localModelPath = inputLocalModelPath.text.toString(),
                cpuThreads = parsedThreads,
                lockedUnitsCsv = inputLockedUnits.text.toString(),
                temperature = parsedTemp,
                maxTokens = parsedMaxTokens,
                latencyAlertMs = parsedLatencyMs,
                showThinkingBlock = checkShowThinking.isChecked,
                ultraLowLatencyMode = checkUltraLowLatency.isChecked
            )
            settingsStore.save(updated)
            isThinkingExpanded = updated.showThinkingBlock
            renderThinkingBlock(root)

            isSettingsVisible = false
            settingsContainer.visibility = View.GONE
            syncFocusability()
            textStatus.text =
                "Đã lưu: ${updated.aiMode.label} (threads=${updated.sanitizedCpuThreads()}, temp=${updated.sanitizedTemperature()}, maxTok=${updated.sanitizedMaxTokens()})"
        }

        // Nút thu nhỏ về bong bóng nổi LUÔN hoạt động ở mọi trạng thái (đang OCR, chờ AI, hay đang báo lỗi)
        btnMinimize.isEnabled = true
        btnMinimize.setOnClickListener { toggleExpanded(false) }
        btnStop.setOnClickListener { stopSelf() }

        btnToggleThinking.setOnClickListener {
            isThinkingExpanded = !isThinkingExpanded
            renderThinkingBlock(root)
        }

        btnToggleOcrRaw.setOnClickListener {
            isOcrRawVisible = !isOcrRawVisible
            textOcrRaw.visibility = if (isOcrRawVisible) View.VISIBLE else View.GONE
            btnToggleOcrRaw.text = if (isOcrRawVisible) "Ẩn prompt OCR" else "Xem prompt OCR"
        }

        btnViewFiltered.setOnClickListener {
            val plan = latestValidatedPlan ?: return@setOnClickListener
            showingFilteredPlan = true
            renderValidatedPlan(root, plan)
        }

        btnViewRawAi.setOnClickListener {
            val plan = latestValidatedPlan ?: return@setOnClickListener
            showingFilteredPlan = false
            renderValidatedPlan(root, plan)
        }

        btnAnalyze.setOnClickListener { triggerRoundAnalysis(root) }

        btnQaSend.setOnClickListener {
            hideSoftKeyboard(inputQaQuestion)
            triggerKnowledgeQuestion(root, inputQaQuestion.text.toString())
        }

        inputQaQuestion.setOnEditorActionListener { _, actionId, event ->
            val isEnter = actionId == EditorInfo.IME_ACTION_SEND ||
                actionId == EditorInfo.IME_ACTION_DONE ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            if (isEnter) {
                hideSoftKeyboard(inputQaQuestion)
                triggerKnowledgeQuestion(root, inputQaQuestion.text.toString())
                true
            } else {
                false
            }
        }

        btnQaVoice.setOnClickListener {
            toggleVoiceInput(root, inputQaQuestion, btnQaVoice)
        }

        btnPresetItems.setOnClickListener {
            val preset = "Công thức ghép Vô Cực Kiếm, Cung Xanh và Diệt Khổng Lồ trong TFT Set 19?"
            inputQaQuestion.setText(preset)
            triggerKnowledgeQuestion(root, preset)
        }

        btnPresetComp.setOnClickListener {
            val preset = "Gợi ý khung bài 4 tiền mạnh và dễ vào top 4 ở cấp 8 TFT Set 19?"
            inputQaQuestion.setText(preset)
            triggerKnowledgeQuestion(root, preset)
        }

        btnPresetAugment.setOnClickListener {
            val preset = "Khi nào nên ưu tiên lõi kinh tế và khi nào chọn lõi giao tranh?"
            inputQaQuestion.setText(preset)
            triggerKnowledgeQuestion(root, preset)
        }
    }

    private fun updateInputVisibility(
        mode: AiMode,
        inputApiKey: EditText,
        inputGeminiModel: EditText,
        inputLocalModelPath: EditText,
        inputCpuThreads: EditText
    ) {
        val isCloud = mode == AiMode.CLOUD_GEMINI
        inputApiKey.visibility = if (isCloud) View.VISIBLE else View.GONE
        inputGeminiModel.visibility = if (isCloud) View.VISIBLE else View.GONE
        inputLocalModelPath.visibility = if (isCloud) View.GONE else View.VISIBLE
        inputCpuThreads.visibility = if (isCloud) View.GONE else View.VISIBLE
    }

    private fun updateBubbleBadge(label: String) {
        val badge = bubbleView?.findViewById<TextView>(R.id.bubble_label) ?: return
        badge.text = label
        when (label) {
            "!" -> {
                badge.setBackgroundColor(Color.parseColor("#DC2626"))
                badge.setTextColor(Color.parseColor("#FFFFFF"))
            }
            "OCR", "AI" -> {
                badge.setBackgroundColor(Color.parseColor("#2563EB"))
                badge.setTextColor(Color.parseColor("#FFFFFF"))
            }
            else -> {
                badge.setBackgroundColor(Color.parseColor("#EE081224"))
                badge.setTextColor(Color.parseColor("#93C5FD"))
            }
        }
    }

    /**
     * Vòng lặp siêu nhẹ giám sát thanh Vòng đấu (Stage) mỗi 2.2 giây:
     * Tự động bỏ qua màn hình tải trận (99%) và ngay lập tức phân tích mỗi khi sang vòng mới!
     */
    private fun startAutoRoundWatcher() {
        autoRoundJob?.cancel()
        autoRoundJob = serviceScope.launch {
            delay(1800L)
            while (!isDestroyed && autoRoundEnabled) {
                val ocrHelper = screenOcrHelper
                val root = panelView
                if (ocrHelper != null && root != null &&
                    analyzeJob?.isActive != true &&
                    qaJob?.isActive != true &&
                    !isSettingsVisible
                ) {
                    val detectedStage = runCatching { ocrHelper.peekStageFast() }.getOrNull()
                    if (!detectedStage.isNullOrBlank()) {
                        if (detectedStage != lastAnalyzedStage) {
                            if (pendingStageCandidate == detectedStage || lastAnalyzedStage != null) {
                                pendingStageCandidate = null
                                lastAnalyzedStage = detectedStage
                                triggerRoundAnalysis(
                                    root = root,
                                    autoTriggered = true,
                                    stageHint = detectedStage
                                )
                            } else {
                                pendingStageCandidate = detectedStage
                            }
                        } else {
                            pendingStageCandidate = null
                        }
                    }
                }
                delay(2200L)
            }
        }
    }

    private fun triggerRoundAnalysis(
        root: View,
        autoTriggered: Boolean = false,
        stageHint: String? = null
    ) {
        val ocrHelper = screenOcrHelper
        if (ocrHelper == null) {
            root.findViewById<TextView>(R.id.text_status).text =
                "Lỗi: MediaProjection chưa sẵn sàng."
            return
        }

        analyzeJob?.cancel()
        analyzeJob = serviceScope.launch {
            val btnAnalyze = root.findViewById<Button>(R.id.btn_analyze_round)
            val btnMinimize = root.findViewById<Button>(R.id.btn_minimize)
            val progress = root.findViewById<ProgressBar>(R.id.progress_analyze)
            val textStatus = root.findViewById<TextView>(R.id.text_status)
            val textOcrRaw = root.findViewById<TextView>(R.id.text_ocr_raw)

            btnAnalyze.isEnabled = false
            btnMinimize.isEnabled = true
            progress.visibility = View.VISIBLE
            updateBubbleBadge(if (autoTriggered && stageHint != null) stageHint else "OCR")
            textStatus.text = if (autoTriggered && stageHint != null) {
                "Tự động phát hiện vòng $stageHint — đang chụp & đọc màn hình..."
            } else {
                "Đang chụp màn hình và chạy ML Kit OCR..."
            }

            val currentSettings = settingsStore.load()
            val taskMode = selectedTaskMode
            val lockedUnits = currentSettings.lockedUnitSet()
            val effectiveMaxTokens = currentSettings.resolveMaxTokens(taskMode)

            try {
                // Chỉ ẩn tạm panel nếu người chơi đang mở panel; sau khi OCR xong tôn trọng trạng thái isExpanded
                if (isExpanded) {
                    root.visibility = View.INVISIBLE
                }
                delay(45L)
                val ocrResult = ocrHelper.captureAndRecognize(lockedUnits = lockedUnits)
                if (!isDestroyed) {
                    root.visibility = if (isExpanded) View.VISIBLE else View.GONE
                }

                if (ocrResult.stage != "Không rõ") {
                    lastAnalyzedStage = ocrResult.stage
                }

                textOcrRaw.text = ocrResult.combinedPromptText
                updateBubbleBadge("AI")
                textStatus.text = if (currentSettings.aiMode == AiMode.LOCAL_LLAMA) {
                    "Đang suy luận siêu tốc offline (${currentSettings.sanitizedCpuThreads()} luồng)..."
                } else {
                    "Đang gọi ${currentSettings.aiMode.label} (${taskMode.label}, max_tokens=$effectiveMaxTokens)..."
                }

                val aiResult = if (currentSettings.aiMode == AiMode.LOCAL_LLAMA) {
                    LocalLlamaEngine.analyzeRound(ocrResult, currentSettings, taskMode)
                } else {
                    aiClient.analyzeRound(ocrResult, currentSettings, taskMode)
                }

                aiResult.onSuccess { response ->
                    latestThinkingBlock = response.thinkingBlock
                    isThinkingExpanded = currentSettings.showThinkingBlock
                    renderMetrics(root, response.metrics)
                    renderThinkingBlock(root)

                    val validated = if (taskMode == AnalysisTaskMode.FULL_ROUND) {
                        PlanValidator.validate(
                            advice = response.advice,
                            ocr = ocrResult,
                            lockedUnits = lockedUnits
                        )
                    } else {
                        ValidatedPlanResult(
                            originalAdvice = response.advice,
                            filteredAdvice = response.advice,
                            warnings = emptyList()
                        )
                    }
                    latestValidatedPlan = validated
                    showingFilteredPlan = true
                    renderValidatedPlan(root, validated)

                    val tokSuffix = response.metrics.tokensPerSecond?.let {
                        String.format(java.util.Locale.US, " • %.1f tok/s", it)
                    } ?: ""
                    val prefix = if (autoTriggered) "[Tự động] " else ""
                    val guardLabel = if (validated.hasWarnings) {
                        " • Đã lọc ${validated.warnings.size} cảnh báo"
                    } else {
                        " • OK"
                    }
                    textStatus.text =
                        "${prefix}Vòng ${ocrResult.stage} | HP ${ocrResult.hp} | Vàng ${ocrResult.gold}$tokSuffix$guardLabel"

                    val isCarousel = ocrResult.stage.endsWith("-4")
                    updateBubbleBadge(
                        when {
                            isCarousel -> "CHỢ"
                            ocrResult.stage != "Không rõ" -> ocrResult.stage
                            else -> "TFT"
                        }
                    )

                    // Tự cuộn mượt về đầu bảng gợi ý để đọc ngay Bài nên chơi / Đi chợ / Roll
                    root.findViewById<ScrollView>(R.id.panel_main_scroll)?.post {
                        root.findViewById<ScrollView>(R.id.panel_main_scroll)?.smoothScrollTo(0, 0)
                    }
                }.onFailure { err ->
                    updateBubbleBadge("!")
                    textStatus.text = "Lỗi AI: ${err.message ?: "Không thể suy luận"}"
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (!isDestroyed) {
                    root.visibility = if (isExpanded) View.VISIBLE else View.GONE
                }
                updateBubbleBadge("!")
                textStatus.text = "Lỗi OCR: ${e.message ?: "Không thể chụp khung hình"}"
            } finally {
                if (!isDestroyed) {
                    progress.visibility = View.GONE
                    btnAnalyze.isEnabled = true
                    btnMinimize.isEnabled = true
                    root.visibility = if (isExpanded) View.VISIBLE else View.GONE
                }
            }
        }
    }

    private fun triggerKnowledgeQuestion(root: View, question: String) {
        val textAnswer = root.findViewById<TextView>(R.id.text_qa_answer)
        val textQaMetrics = root.findViewById<TextView>(R.id.text_qa_metrics)
        val progress = root.findViewById<ProgressBar>(R.id.progress_qa)
        val btnSend = root.findViewById<Button>(R.id.btn_qa_send)
        val btnMinimize = root.findViewById<Button>(R.id.btn_minimize)

        val cleanQuestion = question.trim()
        if (cleanQuestion.isEmpty()) {
            textAnswer.text = "Hãy nhập hoặc đọc câu hỏi ngắn trước khi bấm Hỏi."
            return
        }

        qaJob?.cancel()
        qaJob = serviceScope.launch {
            btnSend.isEnabled = false
            btnMinimize.isEnabled = true
            progress.visibility = View.VISIBLE
            textQaMetrics.visibility = View.GONE
            textAnswer.text = "Đang hỏi chuyên gia TFT Set 19 (Offline)..."

            try {
                val currentSettings = settingsStore.load()
                val answerResult = if (currentSettings.aiMode == AiMode.LOCAL_LLAMA) {
                    LocalLlamaEngine.askKnowledgeQuestion(cleanQuestion, currentSettings)
                } else {
                    aiClient.askKnowledgeQuestion(cleanQuestion, currentSettings)
                }
                answerResult.onSuccess { qaResponse ->
                    textQaMetrics.text = qaResponse.metrics.summaryLine()
                    textQaMetrics.visibility = View.VISIBLE
                    textAnswer.text = qaResponse.answer.ifBlank { "Không nhận được câu trả lời từ AI." }
                }.onFailure { err ->
                    textAnswer.text = "Lỗi hỏi đáp: ${err.message ?: "Không thể suy luận AI"}"
                }
            } catch (ce: CancellationException) {
                throw ce
            } finally {
                if (!isDestroyed) {
                    progress.visibility = View.GONE
                    btnSend.isEnabled = true
                    btnMinimize.isEnabled = true
                }
            }
        }
    }

    private fun renderMetrics(root: View, metrics: InferenceMetrics) {
        val textMetrics = root.findViewById<TextView>(R.id.text_perf_metrics)
        val textLatencyWarning = root.findViewById<TextView>(R.id.text_latency_warning)

        textMetrics.text = metrics.summaryLine()
        textMetrics.visibility = View.VISIBLE

        if (metrics.isLatencyExceeded) {
            val thresholdSec = String.format(java.util.Locale.US, "%.1fs", metrics.latencyThresholdMs / 1000.0)
            textLatencyWarning.text =
                "Cảnh báo độ trễ cao (${metrics.formattedTotalLatency()} > $thresholdSec): nên giảm giới hạn token hoặc chọn Kinh tế / Lõi nâng / Cầm đồ để kịp vòng chuẩn bị."
            textLatencyWarning.visibility = View.VISIBLE
        } else {
            textLatencyWarning.visibility = View.GONE
        }
    }

    private fun renderThinkingBlock(root: View) {
        val container = root.findViewById<LinearLayout>(R.id.thinking_container)
        val btnToggle = root.findViewById<Button>(R.id.btn_toggle_thinking)
        val textContent = root.findViewById<TextView>(R.id.text_thinking_content)

        val think = latestThinkingBlock
        if (think.isNullOrBlank()) {
            container.visibility = View.GONE
            return
        }

        container.visibility = View.VISIBLE
        textContent.text = think
        textContent.visibility = if (isThinkingExpanded) View.VISIBLE else View.GONE
        btnToggle.text = if (isThinkingExpanded) {
            "Thu gọn suy luận tiếng Việt"
        } else {
            "Hiện suy luận tiếng Việt"
        }
    }

    private fun toggleVoiceInput(root: View, inputQuestion: EditText, btnVoice: Button) {
        val textAnswer = root.findViewById<TextView>(R.id.text_qa_answer)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            textAnswer.text = "Chưa cấp quyền Micro (RECORD_AUDIO) trong màn hình chính. Bạn vẫn có thể gõ câu hỏi trực tiếp."
            return
        }

        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            textAnswer.text = "Thiết bị chưa bật dịch vụ nhận diện giọng nói Google. Vui lòng nhập câu hỏi bằng bàn phím."
            return
        }

        if (isListeningVoice) {
            speechRecognizer?.stopListening()
            isListeningVoice = false
            btnVoice.text = "Mic"
            return
        }

        speechRecognizer?.destroy()
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    isListeningVoice = true
                    btnVoice.text = "Đang..."
                    textAnswer.text = "Đang nghe câu hỏi tiếng Việt..."
                }

                override fun onResults(results: Bundle?) {
                    isListeningVoice = false
                    btnVoice.text = "Mic"
                    val spoken = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        .orEmpty()
                    if (spoken.isNotBlank()) {
                        inputQuestion.setText(spoken)
                        triggerKnowledgeQuestion(root, spoken)
                    } else {
                        textAnswer.text = "Không nghe rõ câu hỏi, hãy thử đọc lại hoặc nhập tay."
                    }
                }

                override fun onError(error: Int) {
                    isListeningVoice = false
                    btnVoice.text = "Mic"
                    textAnswer.text = "Không nhận diện được giọng nói (mã $error). Hãy nhập câu hỏi trực tiếp."
                }

                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        }
        speechRecognizer?.startListening(intent)
    }

    private fun renderValidatedPlan(root: View, validated: ValidatedPlanResult) {
        val warningBox = root.findViewById<LinearLayout>(R.id.validation_warning_box)
        val textWarnings = root.findViewById<TextView>(R.id.text_validation_warnings)
        val btnViewFiltered = root.findViewById<Button>(R.id.btn_view_filtered)
        val btnViewRawAi = root.findViewById<Button>(R.id.btn_view_raw_ai)

        if (validated.hasWarnings) {
            warningBox.visibility = View.VISIBLE
            val header = if (showingFilteredPlan) {
                "Đã tự lọc sạch ${validated.warnings.size} lỗi AI:"
            } else {
                "Bản gốc AI có ${validated.warnings.size} lỗi chưa lọc:"
            }
            val bullets = validated.warnings.joinToString("\n") { "• ${it.message}" }
            textWarnings.text = "$header\n$bullets"

            warningBox.setBackgroundColor(
                Color.parseColor(if (showingFilteredPlan) "#081C24" else "#2C0E17")
            )
            textWarnings.setTextColor(
                Color.parseColor(if (showingFilteredPlan) "#A7F3D0" else "#FECACA")
            )

            btnViewFiltered.setBackgroundColor(Color.parseColor(if (showingFilteredPlan) "#0F766E" else "#122238"))
            btnViewFiltered.setTextColor(Color.parseColor(if (showingFilteredPlan) "#FFFFFF" else "#C6D6EA"))

            btnViewRawAi.setBackgroundColor(Color.parseColor(if (!showingFilteredPlan) "#DC2626" else "#122238"))
            btnViewRawAi.setTextColor(Color.parseColor(if (!showingFilteredPlan) "#FFFFFF" else "#C6D6EA"))
        } else {
            warningBox.visibility = View.GONE
        }

        val activeAdvice = if (showingFilteredPlan) {
            validated.filteredAdvice
        } else {
            validated.originalAdvice
        }
        renderAdvice(root, activeAdvice)
    }

    private fun renderAdvice(root: View, advice: TftAdvice) {
        val resultContainer = root.findViewById<LinearLayout>(R.id.result_container)
        val badge = root.findViewById<TextView>(R.id.text_action_badge)
        val textComp = root.findViewById<TextView>(R.id.text_comp)
        val textCarousel = root.findViewById<TextView>(R.id.text_carousel)
        val textRollFocus = root.findViewById<TextView>(R.id.text_roll_focus)
        val textBuy = root.findViewById<TextView>(R.id.text_buy)
        val textSell = root.findViewById<TextView>(R.id.text_sell)
        val textInOut = root.findViewById<TextView>(R.id.text_in_out)
        val textCarry = root.findViewById<TextView>(R.id.text_carry)
        val textItems = root.findViewById<TextView>(R.id.text_items)
        val textFront = root.findViewById<TextView>(R.id.text_front)
        val textReason = root.findViewById<TextView>(R.id.text_reason)

        resultContainer.visibility = View.VISIBLE

        val actionLabelVi = when (advice.action) {
            "ROLL" -> "XOAY CỬA HÀNG (ROLL)"
            "LEVEL" -> "LÊN CẤP"
            else -> "GIỮ TIỀN"
        }
        badge.text = advice.compactHeadline ?: "HÀNH ĐỘNG: $actionLabelVi"
        when (advice.action) {
            "ROLL" -> {
                badge.setBackgroundColor(Color.parseColor("#7F1D1D"))
                badge.setTextColor(Color.parseColor("#FEE2E2"))
            }

            "LEVEL" -> {
                badge.setBackgroundColor(Color.parseColor("#1E3A8A"))
                badge.setTextColor(Color.parseColor("#DBEAFE"))
            }

            else -> {
                badge.setBackgroundColor(Color.parseColor("#0F3A3A"))
                badge.setTextColor(Color.parseColor("#CCFBF1"))
            }
        }

        val isCompactMode = advice.taskMode != AnalysisTaskMode.FULL_ROUND
        textBuy.visibility = if (isCompactMode) View.GONE else View.VISIBLE
        textSell.visibility = if (isCompactMode) View.GONE else View.VISIBLE
        textFront.visibility = if (isCompactMode) View.GONE else View.VISIBLE

        textComp.text = "Bài nên chơi: ${advice.comp.ifBlank { "Flex giữ máu theo shop -> lên 8 xoay bài 4 tiền" }}"
        textCarousel.text = "Đi chợ lấy: ${advice.carousel.ifBlank { "Ưu tiên mảnh đồ chuẩn Carry (Cung / Kiếm / Nước Mắt)" }}"
        textRollFocus.text = "Tập trung roll: ${advice.rollFocus.ifBlank { "Giữ mốc lợi tức, chỉ roll tìm Carry & Tank 2 sao" }}"
        textBuy.text = "Mua: ${if (advice.buy.isEmpty()) "Không cần mua thêm" else advice.buy.joinToString(", ")}"
        textSell.text = "Bán: ${if (advice.sell.isEmpty()) "Giữ nguyên hàng chờ" else advice.sell.joinToString(", ")}"
        textInOut.text = "Vào / Ra: ${advice.inOut}"
        textCarry.text = "Chủ lực: ${advice.carry}"
        textItems.text = "Ghép đồ: ${if (advice.items.isEmpty()) "Chờ mảnh phù hợp" else advice.items.joinToString(" • ")}"
        textFront.text = "Dàn chắn: ${if (advice.front.isEmpty()) "Giữ tuyến trước hiện tại" else advice.front.joinToString(", ")}"
        textReason.text = advice.reason
    }

    private fun hideSoftKeyboard(view: View) {
        runCatching {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
        }
    }

    /**
     * Đồng bộ vị trí bảng HUD ngang theo đúng phía của bóng nổi:
     * Bóng ở bên PHẢI -> mở bảng ở bên PHẢI; bóng ở bên TRÁI -> mở bảng ở bên TRÁI.
     */
    private fun syncPanelPositionToBubble() {
        val bParams = bubbleParams ?: return
        val pParams = panelParams ?: return
        val pView = panelView ?: return
        val screenW = resources.displayMetrics.widthPixels.coerceAtLeast(360)
        val screenH = resources.displayMetrics.heightPixels.coerceAtLeast(360)
        val bubbleW = bubbleView?.width?.takeIf { it > 0 } ?: dp(60)
        val bubbleCenterX = bParams.x + bubbleW / 2

        val maxX = (screenW - pParams.width - dp(8)).coerceAtLeast(dp(8))
        val maxY = (screenH - pParams.height - dp(8)).coerceAtLeast(dp(8))

        pParams.x = if (bubbleCenterX >= screenW / 2) maxX else dp(10)
        pParams.y = bParams.y.coerceIn(dp(8), maxY)
        runCatching { windowManager.updateViewLayout(pView, pParams) }
    }

    /**
     * Khi thu gọn bảng về bóng nổi, giữ bóng nổi nằm đúng cạnh (Trái/Phải) mà người chơi đang đặt bảng.
     */
    private fun syncBubblePositionToPanel() {
        val bParams = bubbleParams ?: return
        val bView = bubbleView ?: return
        val pParams = panelParams ?: return
        val screenW = resources.displayMetrics.widthPixels.coerceAtLeast(360)
        val screenH = resources.displayMetrics.heightPixels.coerceAtLeast(360)
        val bubbleW = bView.width.takeIf { it > 0 } ?: dp(60)
        val panelCenterX = pParams.x + pParams.width / 2

        val rightEdgeX = (screenW - bubbleW - dp(10)).coerceAtLeast(dp(10))
        val maxBubbleY = (screenH - dp(76)).coerceAtLeast(dp(16))

        bParams.x = if (panelCenterX >= screenW / 2) rightEdgeX else dp(10)
        bParams.y = pParams.y.coerceIn(dp(16), maxBubbleY)
        runCatching { windowManager.updateViewLayout(bView, bParams) }
    }

    private fun toggleExpanded(expand: Boolean) {
        if (isDestroyed) return
        isExpanded = expand
        if (expand) {
            syncPanelPositionToBubble()
        } else {
            syncBubblePositionToPanel()
        }
        bubbleView?.visibility = if (expand) View.GONE else View.VISIBLE
        panelView?.visibility = if (expand) View.VISIBLE else View.GONE
        if (!expand) {
            isSettingsVisible = false
            panelView?.findViewById<View>(R.id.settings_container)?.visibility = View.GONE
            setPanelFocusable(false)
        } else {
            setPanelFocusable(isSettingsVisible || isQaTabActive)
        }
    }

    private fun setPanelFocusable(focusable: Boolean) {
        if (isDestroyed) return
        val view = panelView ?: return
        val params = panelParams ?: return
        params.flags = if (focusable) {
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        }
        params.softInputMode = if (focusable) {
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        } else {
            WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED
        }
        runCatching { windowManager.updateViewLayout(view, params) }
    }

    private fun removeOverlayViews() {
        bubbleView?.let { view ->
            view.setOnTouchListener(null)
            runCatching { windowManager.removeViewImmediate(view) }
                .onFailure { runCatching { windowManager.removeView(view) } }
        }
        panelView?.let { view ->
            view.findViewById<View>(R.id.panel_drag_handle)?.setOnTouchListener(null)
            runCatching { windowManager.removeViewImmediate(view) }
                .onFailure { runCatching { windowManager.removeView(view) } }
        }
        bubbleView = null
        panelView = null
        bubbleParams = null
        panelParams = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, OverlayService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_overlay_badge)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_content))
            .setContentIntent(openPending)
            .addAction(0, "Dừng Overlay", stopPending)
            .setOngoing(true)
            .build()
    }

    private fun stopForegroundCompat() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Giải phóng sạch MediaProjection và Overlay nếu người chơi vuốt đóng ứng dụng đột ngột
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            latestThinkingBlock = null
            panelView?.findViewById<TextView>(R.id.text_ocr_raw)?.text = ""
            panelView?.findViewById<TextView>(R.id.text_thinking_content)?.text = ""
        }
    }

    override fun onDestroy() {
        isDestroyed = true
        _isRunning.value = false

        // 1. Hủy toàn bộ coroutine, auto-watcher, ngắt suy luận native & đóng kết nối HTTP
        autoRoundJob?.cancel()
        analyzeJob?.cancel()
        qaJob?.cancel()
        autoRoundJob = null
        analyzeJob = null
        qaJob = null
        serviceScope.cancel()
        LocalLlamaEngine.requestCancel()
        aiClient.shutdown()

        // 2. Giải phóng hoàn toàn mô hình GGUF khỏi RAM bằng nativeFreeModel()
        LocalLlamaEngine.freeModelImmediately()

        // 3. Dừng nhận diện giọng nói nếu đang mở
        runCatching { speechRecognizer?.cancel() }
        runCatching { speechRecognizer?.destroy() }
        speechRecognizer = null

        // 4. Gỡ bỏ toàn bộ Overlay View và xóa listener để chống memory leak
        removeOverlayViews()

        // 5. Đóng MediaProjection, VirtualDisplay, ImageReader, ML Kit và HandlerThread
        screenOcrHelper?.release()
        screenOcrHelper = null
        latestValidatedPlan = null
        latestThinkingBlock = null

        // 6. Gỡ thông báo Foreground Service
        stopForegroundCompat()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "tft_overlay_service_channel"
        private const val NOTIFICATION_ID = 4091
        const val ACTION_START = "com.tftoverlay.assistant.ACTION_START"
        const val ACTION_STOP = "com.tftoverlay.assistant.ACTION_STOP"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_PROJECTION_DATA = "extra_projection_data"

        private val TFT_PACKAGE_CANDIDATES = listOf(
            "com.riotgames.league.teamfighttacticsvn",
            "com.vng.tft",
            "com.riotgames.league.teamfighttactics",
            "com.riotgames.league.teamfighttactics.tw",
            "com.tencent.jkchess"
        )

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning

        /**
         * Tự động mở thẳng ứng dụng TFT Mobile (VNG VN / Riot Global / TW) ngay sau khi bật bóng nổi.
         */
        fun launchTftMobile(context: Context): Boolean {
            val pm = context.packageManager
            for (pkg in TFT_PACKAGE_CANDIDATES) {
                val launchIntent = pm.getLaunchIntentForPackage(pkg)
                if (launchIntent != null) {
                    launchIntent.addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                    )
                    return runCatching {
                        context.startActivity(launchIntent)
                        true
                    }.getOrElse { false }
                }
            }
            return false
        }

        fun start(context: Context, resultCode: Int, projectionData: Intent) {
            val intent = Intent(context, OverlayService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_PROJECTION_DATA, projectionData)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, OverlayService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
