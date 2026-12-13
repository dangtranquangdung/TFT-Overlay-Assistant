package com.tftoverlay.assistant.ai

import android.os.SystemClock
import com.tftoverlay.assistant.model.AiRoundResponse
import com.tftoverlay.assistant.model.AnalysisTaskMode
import com.tftoverlay.assistant.model.AppSettings
import com.tftoverlay.assistant.model.InferenceMetrics
import com.tftoverlay.assistant.model.OcrCaptureResult
import com.tftoverlay.assistant.model.QaResponse
import com.tftoverlay.assistant.model.TftAdviceSynthesizer
import com.tftoverlay.assistant.model.TftJsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

data class NativeModelState(
    val isLibraryAvailable: Boolean = false,
    val isLoaded: Boolean = false,
    val isLoading: Boolean = false,
    val modelPath: String = "",
    val modelName: String = "",
    val nThreads: Int = AppSettings.DEFAULT_CPU_THREADS,
    val nCtx: Int = AppSettings.DEFAULT_CONTEXT_SIZE,
    val lastTokensPerSecond: Double? = null,
    val statusMessage: String = "Chưa nạp file model .gguf."
)

data class NativeGenerationOutput(
    val rawText: String,
    val thinkingBlock: String?,
    val cleanContent: String,
    val generatedTokens: Int,
    val evalTimeMs: Long,
    val tokensPerSecond: Double
)

/**
 * Cầu nối Kotlin <-> C++ JNI (libllama_jni.so) cho phép chạy trực tiếp mô hình
 * tft-qwen3-0.6b-q8_0.gguf 100% offline trên Android arm64-v8a không cần mạng hay Termux.
 */
object LocalLlamaEngine {

    internal const val ENGINE_WATERMARK: String = "tele:@ShinFein888"

    private val nativeLoaded: Boolean
    private val loadLibraryError: String?

    init {
        var loaded = false
        var err: String? = null
        try {
            System.loadLibrary("llama_jni")
            loaded = true
        } catch (t: UnsatisfiedLinkError) {
            err = "Không thể nạp thư viện native libllama_jni.so (chỉ hỗ trợ arm64-v8a): ${t.message}"
        }
        nativeLoaded = loaded
        loadLibraryError = err
    }

    private val engineMutex = Mutex()

    private val _modelState = MutableStateFlow(
        NativeModelState(
            isLibraryAvailable = nativeLoaded,
            statusMessage = loadLibraryError ?: "Chưa nạp file model .gguf."
        )
    )
    val modelState: StateFlow<NativeModelState> = _modelState.asStateFlow()

    val isModelLoaded: Boolean
        get() = _modelState.value.isLoaded

    // Khai báo hàm JNI tương ứng 1:1 với app/src/main/cpp/llama_jni.cpp
    private external fun nativeLoadModel(modelPath: String, nThreads: Int, nCtx: Int): Boolean
    private external fun nativeGenerate(
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int,
        temperature: Float,
        disableThinking: Boolean,
        stopAtJsonEnd: Boolean
    ): String
    private external fun nativeRequestCancel()
    private external fun nativeFreeModel()

    suspend fun loadModel(
        modelPath: String,
        nThreads: Int = AppSettings.DEFAULT_CPU_THREADS,
        nCtx: Int = AppSettings.DEFAULT_CONTEXT_SIZE
    ): Result<NativeModelState> = withContext(Dispatchers.IO) {
        if (!nativeLoaded) {
            return@withContext Result.failure(
                IllegalStateException(loadLibraryError ?: "Thư viện libllama_jni.so chưa sẵn sàng.")
            )
        }

        val cleanPath = modelPath.trim()
        val file = File(cleanPath)
        if (cleanPath.isEmpty() || !file.exists() || !file.canRead()) {
            val msg = "Không đọc được file model tại: $cleanPath"
            _modelState.value = _modelState.value.copy(
                isLoaded = false,
                isLoading = false,
                statusMessage = msg
            )
            return@withContext Result.failure(IllegalArgumentException(msg))
        }

        val safeThreads = nThreads.coerceIn(1, 8)
        val safeCtx = nCtx.coerceIn(512, 8192)

        engineMutex.withLock {
            _modelState.value = _modelState.value.copy(
                isLoading = true,
                modelPath = cleanPath,
                modelName = file.name,
                nThreads = safeThreads,
                nCtx = safeCtx,
                statusMessage = "Đang nạp ${file.name} ($safeThreads luồng CPU, n_ctx=$safeCtx)..."
            )

            val ok = runCatching {
                nativeLoadModel(cleanPath, safeThreads, safeCtx)
            }.getOrElse { false }

            if (ok) {
                val updated = NativeModelState(
                    isLibraryAvailable = true,
                    isLoaded = true,
                    isLoading = false,
                    modelPath = cleanPath,
                    modelName = file.name,
                    nThreads = safeThreads,
                    nCtx = safeCtx,
                    lastTokensPerSecond = _modelState.value.lastTokensPerSecond,
                    statusMessage = "Đã nạp sẵn sàng: ${file.name} ($safeThreads luồng)"
                )
                _modelState.value = updated
                Result.success(updated)
            } else {
                val errMsg = "Nạp model thất bại. Kiểm tra file .gguf hợp lệ và dung lượng RAM trống."
                _modelState.value = _modelState.value.copy(
                    isLoaded = false,
                    isLoading = false,
                    statusMessage = errMsg
                )
                Result.failure(IllegalStateException(errMsg))
            }
        }
    }

    suspend fun ensureModelLoaded(settings: AppSettings): Result<NativeModelState> {
        val current = _modelState.value
        val desiredPath = settings.localModelPath.trim()
        val desiredThreads = settings.sanitizedCpuThreads()
        val desiredCtx = settings.sanitizedContextSize()

        if (current.isLoaded &&
            current.modelPath == desiredPath &&
            current.nThreads == desiredThreads &&
            current.nCtx == desiredCtx
        ) {
            return Result.success(current)
        }
        return loadModel(
            modelPath = desiredPath,
            nThreads = desiredThreads,
            nCtx = desiredCtx
        )
    }

    suspend fun generate(
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int = AppSettings.DEFAULT_MAX_TOKENS,
        temperature: Float = AppSettings.DEFAULT_TEMPERATURE,
        disableThinking: Boolean = false,
        stopAtJsonEnd: Boolean = true
    ): Result<NativeGenerationOutput> = withContext(Dispatchers.IO) {
        if (!nativeLoaded) {
            return@withContext Result.failure(
                IllegalStateException(loadLibraryError ?: "Thư viện libllama_jni.so chưa sẵn sàng.")
            )
        }
        if (!_modelState.value.isLoaded) {
            return@withContext Result.failure(
                IllegalStateException("Chưa nạp model .gguf. Vui lòng chọn file model ở màn hình chính.")
            )
        }

        try {
            engineMutex.withLock {
                val rawEnvelope = nativeGenerate(
                    systemPrompt = systemPrompt,
                    userPrompt = userPrompt,
                    maxTokens = maxTokens.coerceIn(16, 1024),
                    temperature = temperature.coerceIn(0.0f, 1.5f),
                    disableThinking = disableThinking,
                    stopAtJsonEnd = stopAtJsonEnd
                )

                val envelope = JSONObject(rawEnvelope)
                if (!envelope.optBoolean("ok", false)) {
                    val err = envelope.optString("error", "Lỗi không xác định từ llama_jni.")
                    return@withLock Result.failure(IllegalStateException(err))
                }

                val rawText = envelope.optString("text", "")
                val generatedTokens = envelope.optInt("tokens", 0)
                val evalMs = envelope.optLong("eval_ms", 1L).coerceAtLeast(1L)
                val tokPerSec = envelope.optDouble("tokens_per_second", 0.0)
                    .takeIf { !it.isNaN() && !it.isInfinite() && it > 0.0 }
                    ?: if (generatedTokens > 0) generatedTokens / (evalMs / 1000.0) else 0.0

                val (thinkingBlock, cleanContent) = splitAfterThinkTag(rawText)

                _modelState.value = _modelState.value.copy(
                    lastTokensPerSecond = tokPerSec
                )

                Result.success(
                    NativeGenerationOutput(
                        rawText = rawText,
                        thinkingBlock = thinkingBlock,
                        cleanContent = cleanContent,
                        generatedTokens = generatedTokens,
                        evalTimeMs = evalMs,
                        tokensPerSecond = tokPerSec
                    )
                )
            }
        } catch (ce: CancellationException) {
            requestCancel()
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    /**
     * Phân tích vòng đấu TFT trực tiếp bằng Native llama.cpp trên Dispatchers.IO:
     * Tự động nạp model nếu chưa nạp, chạy suy luận Qwen3, tách sạch JSON sau thẻ </think> và trả kèm tok/s.
     */
    suspend fun analyzeRound(
        ocr: OcrCaptureResult,
        settings: AppSettings,
        taskMode: AnalysisTaskMode = AnalysisTaskMode.FULL_ROUND
    ): Result<AiRoundResponse> = withContext(Dispatchers.IO) {
        val loadResult = ensureModelLoaded(settings)
        if (loadResult.isFailure) {
            return@withContext Result.failure(
                loadResult.exceptionOrNull() ?: IllegalStateException("Chưa thể nạp model .gguf.")
            )
        }

        val fastNoThink = settings.ultraLowLatencyMode && !settings.showThinkingBlock
        val baseMaxTokens = settings.resolveMaxTokens(taskMode)
        val effectiveMaxTokens = if (fastNoThink && taskMode == AnalysisTaskMode.FULL_ROUND) {
            minOf(baseMaxTokens, 180)
        } else {
            baseMaxTokens
        }
        val temperature = settings.effectiveTemperature()
        val thresholdMs = settings.sanitizedLatencyAlertMs()
        val startMs = SystemClock.elapsedRealtime()

        // Khi bật giảm độ trễ + ẩn <think>, prefill trực tiếp JSON '{' cho tốc độ cực nhanh (~1.5-2.8s);
        // khi người chơi bật xem <think>, vẫn suy luận tiếng Việt với giới hạn cứng 48 token ở C++.
        val genResult = generate(
            systemPrompt = TftAiClient.buildLocalPromptForTask(taskMode),
            userPrompt = ocr.combinedPromptText,
            maxTokens = effectiveMaxTokens,
            temperature = temperature,
            disableThinking = fastNoThink,
            stopAtJsonEnd = settings.ultraLowLatencyMode
        )

        genResult.fold(
            onSuccess = { output ->
                val aiLatencyMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(output.evalTimeMs)
                val parsedAdvice = runCatching {
                    TftJsonParser.parse(output.cleanContent, taskMode)
                }.getOrNull()
                val advice = TftAdviceSynthesizer.enrichOrFallback(parsedAdvice, ocr, taskMode)
                val metrics = InferenceMetrics(
                    ocrLatencyMs = ocr.ocrLatencyMs,
                    aiLatencyMs = aiLatencyMs,
                    completionTokens = output.generatedTokens,
                    tokensPerSecond = output.tokensPerSecond,
                    effectiveMaxTokens = effectiveMaxTokens,
                    latencyThresholdMs = thresholdMs
                )
                Result.success(
                    AiRoundResponse(
                        advice = advice,
                        thinkingBlock = output.thinkingBlock,
                        metrics = metrics
                    )
                )
            },
            onFailure = { err -> Result.failure(err) }
        )
    }

    /**
     * Hỏi đáp nhanh TFT Set 19 (Knowledge Q&A) chạy 100% offline qua Native llama.cpp.
     */
    suspend fun askKnowledgeQuestion(
        question: String,
        settings: AppSettings
    ): Result<QaResponse> = withContext(Dispatchers.IO) {
        val cleanQuestion = question.trim()
        if (cleanQuestion.isEmpty()) {
            return@withContext Result.failure(
                IllegalArgumentException("Vui lòng nhập hoặc đọc câu hỏi trước khi gửi.")
            )
        }

        val loadResult = ensureModelLoaded(settings)
        if (loadResult.isFailure) {
            return@withContext Result.failure(
                loadResult.exceptionOrNull() ?: IllegalStateException("Chưa thể nạp model .gguf.")
            )
        }

        val fastNoThinkQa = settings.ultraLowLatencyMode && !settings.showThinkingBlock
        val effectiveMaxTokens = if (fastNoThinkQa) {
            minOf(settings.sanitizedMaxTokens(), 160)
        } else {
            minOf(settings.sanitizedMaxTokens(), 220)
        }
        val temperature = settings.effectiveTemperature()
        val thresholdMs = settings.sanitizedLatencyAlertMs()
        val startMs = SystemClock.elapsedRealtime()

        // Chế độ siêu tốc: bỏ qua <think> dài dòng để trả lời Hỏi đáp nhanh trong ~1.5-2.5s;
        // khi bật xem suy luận, gọi với disableThinking = false (có khóa cứng 48 token ở C++).
        val genResult = if (fastNoThinkQa) {
            generate(
                systemPrompt = TftAiClient.KNOWLEDGE_QA_SYSTEM_PROMPT,
                userPrompt = cleanQuestion,
                maxTokens = effectiveMaxTokens,
                temperature = temperature,
                disableThinking = true,
                stopAtJsonEnd = false
            )
        } else {
            generate(
                systemPrompt = TftAiClient.KNOWLEDGE_QA_SYSTEM_PROMPT,
                userPrompt = cleanQuestion,
                maxTokens = effectiveMaxTokens,
                temperature = temperature,
                disableThinking = false,
                stopAtJsonEnd = false
            )
        }

        genResult.fold(
            onSuccess = { output ->
                val aiLatencyMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(output.evalTimeMs)
                val cleanAnswer = output.cleanContent
                    .replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "")
                    .trim()
                    .ifBlank { com.tftoverlay.assistant.model.TftKnowledgeFallback.answer(cleanQuestion) }

                Result.success(
                    QaResponse(
                        answer = cleanAnswer,
                        thinkingBlock = output.thinkingBlock,
                        metrics = InferenceMetrics(
                            ocrLatencyMs = 0L,
                            aiLatencyMs = aiLatencyMs,
                            completionTokens = output.generatedTokens,
                            tokensPerSecond = output.tokensPerSecond,
                            effectiveMaxTokens = effectiveMaxTokens,
                            latencyThresholdMs = thresholdMs
                        )
                    )
                )
            },
            onFailure = { err -> Result.failure(err) }
        )
    }

    fun requestCancel() {
        if (nativeLoaded) {
            runCatching { nativeRequestCancel() }
        }
    }

    /**
     * Giải phóng model native an toàn (gọi trong coroutine trên MainActivity hoặc background).
     */
    suspend fun freeModel() = withContext(Dispatchers.IO) {
        if (!nativeLoaded) return@withContext
        requestCancel()
        engineMutex.withLock {
            runCatching { nativeFreeModel() }
            _modelState.value = _modelState.value.copy(
                isLoaded = false,
                isLoading = false,
                statusMessage = "Đã giải phóng model khỏi RAM."
            )
        }
    }

    /**
     * Giải phóng ngay lập tức trong Service.onDestroy() sau khi đã hủy toàn bộ coroutine.
     */
    fun freeModelImmediately() {
        if (!nativeLoaded) return
        requestCancel()
        runCatching { nativeFreeModel() }
        _modelState.value = _modelState.value.copy(
            isLoaded = false,
            isLoading = false,
            statusMessage = "Đã giải phóng model native (onDestroy)."
        )
    }

    /**
     * Tách riêng phần suy luận trong <think>...</think> và lấy trọn phần nội dung sạch
     * nằm sau thẻ </think> để parse JSON ổn định với Qwen3.
     */
    internal fun splitAfterThinkTag(rawText: String): Pair<String?, String> {
        val closeIdx = rawText.lastIndexOf("</think>", ignoreCase = true)
        if (closeIdx >= 0) {
            val beforeClose = rawText.substring(0, closeIdx)
            val openIdx = beforeClose.indexOf("<think>", ignoreCase = true)
            val thinking = if (openIdx >= 0) {
                beforeClose.substring(openIdx + "<think>".length).trim()
            } else {
                beforeClose.trim()
            }.takeIf { it.isNotEmpty() }

            val afterClose = rawText.substring(closeIdx + "</think>".length)
                .replace(Regex("```json", RegexOption.IGNORE_CASE), "")
                .replace("```", "")
                .trim()
            return thinking to afterClose
        }

        val openIdx = rawText.indexOf("<think>", ignoreCase = true)
        if (openIdx >= 0) {
            val jsonStart = rawText.indexOf('{', openIdx)
            if (jsonStart > openIdx) {
                val thinking = rawText.substring(openIdx + "<think>".length, jsonStart).trim()
                    .takeIf { it.isNotEmpty() }
                val clean = rawText.substring(jsonStart).replace("```", "").trim()
                return thinking to clean
            }
        }

        val cleaned = rawText
            .replace(Regex("```json", RegexOption.IGNORE_CASE), "")
            .replace("```", "")
            .trim()
        return null to cleaned
    }
}
