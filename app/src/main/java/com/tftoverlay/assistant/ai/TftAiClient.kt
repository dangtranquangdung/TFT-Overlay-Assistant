package com.tftoverlay.assistant.ai

import android.os.SystemClock
import com.tftoverlay.assistant.model.AiMode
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
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class TftAiClient {

    private data class RawModelReply(
        val content: String,
        val completionTokens: Int,
        val reportedTokensPerSecond: Double?
    )

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    suspend fun analyzeRound(
        ocr: OcrCaptureResult,
        settings: AppSettings,
        taskMode: AnalysisTaskMode = AnalysisTaskMode.FULL_ROUND
    ): Result<AiRoundResponse> = withContext(Dispatchers.IO) {
        if (settings.aiMode == AiMode.LOCAL_LLAMA) {
            return@withContext LocalLlamaEngine.analyzeRound(ocr, settings, taskMode)
        }

        val effectiveMaxTokens = settings.resolveMaxTokens(taskMode)
        val temperature = settings.sanitizedTemperature()
        val thresholdMs = settings.sanitizedLatencyAlertMs()
        val startMs = SystemClock.elapsedRealtime()

        try {
            val reply = callGeminiCloudJson(
                ocr = ocr,
                settings = settings,
                taskMode = taskMode,
                temperature = temperature,
                maxTokens = effectiveMaxTokens
            )

            val aiLatencyMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
            val thinkingBlock = TftJsonParser.extractThinkingBlock(reply.content)
            val parsedAdvice = runCatching { TftJsonParser.parse(reply.content, taskMode) }.getOrNull()
            val advice = TftAdviceSynthesizer.enrichOrFallback(parsedAdvice, ocr, taskMode)
            val metrics = InferenceMetrics(
                ocrLatencyMs = ocr.ocrLatencyMs,
                aiLatencyMs = aiLatencyMs,
                completionTokens = reply.completionTokens,
                tokensPerSecond = null,
                effectiveMaxTokens = effectiveMaxTokens,
                latencyThresholdMs = thresholdMs
            )

            Result.success(
                AiRoundResponse(
                    advice = advice,
                    thinkingBlock = thinkingBlock,
                    metrics = metrics
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    /**
     * Chế độ Knowledge Q&A (Hỏi đáp nhanh trong trận):
     * Trả lời văn bản tiếng Việt ngắn gọn theo system prompt 34306/LLM_TFT mà không ép JSON.
     */
    suspend fun askKnowledgeQuestion(
        question: String,
        settings: AppSettings
    ): Result<QaResponse> = withContext(Dispatchers.IO) {
        if (settings.aiMode == AiMode.LOCAL_LLAMA) {
            return@withContext LocalLlamaEngine.askKnowledgeQuestion(question, settings)
        }

        val cleanQuestion = question.trim()
        if (cleanQuestion.isEmpty()) {
            return@withContext Result.failure(
                IllegalArgumentException("Vui lòng nhập hoặc đọc câu hỏi trước khi gửi.")
            )
        }

        val effectiveMaxTokens = minOf(settings.sanitizedMaxTokens(), 240)
        val temperature = settings.sanitizedTemperature()
        val thresholdMs = settings.sanitizedLatencyAlertMs()
        val startMs = SystemClock.elapsedRealtime()

        try {
            val reply = callGeminiCloudQa(
                question = cleanQuestion,
                settings = settings,
                temperature = temperature,
                maxTokens = effectiveMaxTokens
            )

            val aiLatencyMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
            val thinkingBlock = TftJsonParser.extractThinkingBlock(reply.content)
            val cleanAnswer = TftJsonParser.stripThinkingTags(reply.content)
                .ifBlank { com.tftoverlay.assistant.model.TftKnowledgeFallback.answer(cleanQuestion) }

            Result.success(
                QaResponse(
                    answer = cleanAnswer,
                    thinkingBlock = thinkingBlock,
                    metrics = InferenceMetrics(
                        ocrLatencyMs = 0L,
                        aiLatencyMs = aiLatencyMs,
                        completionTokens = reply.completionTokens,
                        tokensPerSecond = null,
                        effectiveMaxTokens = effectiveMaxTokens,
                        latencyThresholdMs = thresholdMs
                    )
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    fun cancelAllRequests() {
        runCatching { httpClient.dispatcher.cancelAll() }
    }

    fun shutdown() {
        runCatching { httpClient.dispatcher.cancelAll() }
        runCatching { httpClient.connectionPool.evictAll() }
        runCatching { httpClient.dispatcher.executorService.shutdown() }
    }

    private suspend fun callGeminiCloudJson(
        ocr: OcrCaptureResult,
        settings: AppSettings,
        taskMode: AnalysisTaskMode,
        temperature: Float,
        maxTokens: Int
    ): RawModelReply {
        val apiKey = requireGeminiApiKey(settings)
        val model = settings.geminiModel.trim().ifBlank { AppSettings.DEFAULT_GEMINI_MODEL }
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"

        val payload = JSONObject().apply {
            put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", buildCloudPromptForTask(taskMode)))
                )
            )
            put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put(
                            "parts",
                            JSONArray().put(JSONObject().put("text", ocr.combinedPromptText))
                        )
                )
            )
            put(
                "generationConfig",
                JSONObject().apply {
                    put("temperature", temperature.toDouble())
                    put("maxOutputTokens", maxTokens)
                    put("responseMimeType", "application/json")
                    put("responseSchema", buildGeminiResponseSchema(taskMode))
                }
            )
        }

        return executeGeminiRequest(url, apiKey, payload)
    }

    private suspend fun callGeminiCloudQa(
        question: String,
        settings: AppSettings,
        temperature: Float,
        maxTokens: Int
    ): RawModelReply {
        val apiKey = requireGeminiApiKey(settings)
        val model = settings.geminiModel.trim().ifBlank { AppSettings.DEFAULT_GEMINI_MODEL }
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"

        val payload = JSONObject().apply {
            put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", KNOWLEDGE_QA_SYSTEM_PROMPT))
                )
            )
            put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put(
                            "parts",
                            JSONArray().put(JSONObject().put("text", question))
                        )
                )
            )
            put(
                "generationConfig",
                JSONObject().apply {
                    put("temperature", temperature.toDouble())
                    put("maxOutputTokens", maxTokens)
                }
            )
        }

        return executeGeminiRequest(url, apiKey, payload)
    }

    private suspend fun executeGeminiRequest(
        url: String,
        apiKey: String,
        payload: JSONObject
    ): RawModelReply {
        val request = Request.Builder()
            .url(url)
            .addHeader("Content-Type", "application/json")
            .addHeader("x-goog-api-key", apiKey)
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val bodyString = executeCancellableHttpCall(request, "Gemini API")
        val root = JSONObject(bodyString)
        val candidates = root.optJSONArray("candidates")
            ?: throw IOException("Gemini API không trả về candidates.")
        if (candidates.length() == 0) {
            throw IOException("Gemini API trả về danh sách candidates rỗng.")
        }

        val parts = candidates.getJSONObject(0)
            .getJSONObject("content")
            .getJSONArray("parts")
        val text = parts.getJSONObject(0).getString("text")
        val completionTokens = root.optJSONObject("usageMetadata")?.optInt("candidatesTokenCount", 0) ?: 0
        return RawModelReply(
            content = text,
            completionTokens = completionTokens,
            reportedTokensPerSecond = null
        )
    }

    /**
     * Thực thi OkHttp Call theo cơ chế cancellable coroutine:
     * khi hủy coroutine hoặc onDestroy() chạy, call.cancel() sẽ đóng socket ngay lập tức.
     */
    private suspend fun executeCancellableHttpCall(request: Request, label: String): String =
        suspendCancellableCoroutine { continuation ->
            val call = httpClient.newCall(request)
            continuation.invokeOnCancellation {
                call.cancel()
            }

            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(e)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        val bodyString = res.body?.string().orEmpty()
                        if (!res.isSuccessful) {
                            if (continuation.isActive) {
                                continuation.resumeWithException(
                                    IOException("$label lỗi HTTP ${res.code}: ${bodyString.take(220)}")
                                )
                            }
                            return
                        }
                        if (continuation.isActive) {
                            continuation.resume(bodyString)
                        }
                    }
                }
            })
        }

    private fun requireGeminiApiKey(settings: AppSettings): String {
        val apiKey = settings.geminiApiKey.trim()
        require(apiKey.isNotEmpty()) {
            "Chưa nhập Gemini API Key. Mở mục Cài đặt để điền key hoặc chuyển sang Native llama.cpp (Offline)."
        }
        return apiKey
    }

    private fun buildCloudPromptForTask(taskMode: AnalysisTaskMode): String {
        return when (taskMode) {
            AnalysisTaskMode.FULL_ROUND -> COACH_JSON_SYSTEM_PROMPT
            AnalysisTaskMode.ECONOMY -> ECONOMY_SYSTEM_PROMPT
            AnalysisTaskMode.AUGMENT_PICK -> AUGMENT_SYSTEM_PROMPT
            AnalysisTaskMode.ITEM_HOLDER -> ITEM_HOLDER_SYSTEM_PROMPT
        }
    }

    private fun buildGeminiResponseSchema(taskMode: AnalysisTaskMode): JSONObject {
        return when (taskMode) {
            AnalysisTaskMode.ECONOMY -> JSONObject()
                .put("type", "OBJECT")
                .put(
                    "properties",
                    JSONObject()
                        .put(
                            "action",
                            JSONObject()
                                .put("type", "STRING")
                                .put("enum", JSONArray().put("SAVE").put("LEVEL").put("ROLL"))
                        )
                        .put("reason", JSONObject().put("type", "STRING"))
                )
                .put("required", JSONArray().put("action").put("reason"))

            AnalysisTaskMode.AUGMENT_PICK -> JSONObject()
                .put("type", "OBJECT")
                .put(
                    "properties",
                    JSONObject()
                        .put("pick", JSONObject().put("type", "STRING"))
                        .put("reason", JSONObject().put("type", "STRING"))
                )
                .put("required", JSONArray().put("pick").put("reason"))

            AnalysisTaskMode.ITEM_HOLDER -> JSONObject()
                .put("type", "OBJECT")
                .put(
                    "properties",
                    JSONObject()
                        .put("holder", JSONObject().put("type", "STRING"))
                        .put("items", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "STRING")))
                        .put("reason", JSONObject().put("type", "STRING"))
                )
                .put("required", JSONArray().put("holder").put("items").put("reason"))

            AnalysisTaskMode.FULL_ROUND -> {
                val properties = JSONObject().apply {
                    put(
                        "action",
                        JSONObject()
                            .put("type", "STRING")
                            .put("enum", JSONArray().put("SAVE").put("LEVEL").put("ROLL"))
                            .put("description", "Quyết định kinh tế chính: SAVE, LEVEL hoặc ROLL")
                    )
                    put("comp", JSONObject().put("type", "STRING"))
                    put("carousel", JSONObject().put("type", "STRING"))
                    put("roll_focus", JSONObject().put("type", "STRING"))
                    put("buy", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "STRING")))
                    put("sell", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "STRING")))
                    put("in_out", JSONObject().put("type", "STRING"))
                    put("carry", JSONObject().put("type", "STRING"))
                    put("items", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "STRING")))
                    put("front", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "STRING")))
                    put("reason", JSONObject().put("type", "STRING"))
                }
                val required = JSONArray().apply {
                    put("action")
                    put("comp")
                    put("carousel")
                    put("roll_focus")
                    put("buy")
                    put("sell")
                    put("in_out")
                    put("carry")
                    put("items")
                    put("front")
                    put("reason")
                }
                JSONObject()
                    .put("type", "OBJECT")
                    .put("properties", properties)
                    .put("required", required)
            }
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        const val KNOWLEDGE_QA_SYSTEM_PROMPT =
            "Bạn là chuyên gia TFT Set 19. Trả lời ngắn gọn, chính xác bằng tiếng Việt."

        fun buildLocalPromptForTask(taskMode: AnalysisTaskMode): String {
            return when (taskMode) {
                AnalysisTaskMode.FULL_ROUND -> LOCAL_COMPACT_JSON_PROMPT
                AnalysisTaskMode.ECONOMY -> LOCAL_ECONOMY_JSON_PROMPT
                AnalysisTaskMode.AUGMENT_PICK -> LOCAL_AUGMENT_JSON_PROMPT
                AnalysisTaskMode.ITEM_HOLDER -> LOCAL_ITEM_HOLDER_JSON_PROMPT
            }
        }

        private const val COACH_JSON_SYSTEM_PROMPT = """
Bạn là huấn luyện viên TFT Set 19 cấp Thách Đấu, điều khiển tool tự chơi. Đọc trạng thái và chỉ trả lời đúng một object JSON theo yêu cầu.
QUY TẮC NGÔN NGỮ BẮT BUỘC: Mọi suy luận bên trong thẻ <think>...</think> và trường reason PHẢI viết 100% bằng tiếng Việt có dấu, ngắn gọn, tuyệt đối không viết câu tiếng Anh (chỉ giữ tên riêng tướng/trang bị/lõi).
Chỉ trả về duy nhất 1 JSON hợp lệ gồm các trường:
- action: "SAVE" (giữ tiền lấy lợi tức), "LEVEL" (lên cấp giữ chuỗi thắng/máu), hoặc "ROLL" (xoay cửa hàng nâng sao/kiếm bài).
- comp: đội hình nên hướng tới (tên bài + hướng xoay).
- carousel: ưu tiên nhặt mảnh đồ hoặc tướng gì ở vòng đi chợ.
- roll_focus: tập trung roll tìm những con tướng nào và ở cấp mấy.
- buy: danh sách tướng nên mua ngay trong cửa hàng.
- sell: danh sách tướng trên hàng chờ có thể bán (KHÔNG bán tướng đang cầm trang bị hoàn chỉnh hoặc tướng bị khóa).
- in_out: đề xuất "Vào: ... | Ra: ..." chỉ dùng tướng có trên sân/hàng chờ/cửa hàng.
- carry: tướng chủ lực cầm đồ chính.
- items: danh sách trang bị ghép theo dạng "Trang bị -> Tướng" (tối đa 3 trang bị mỗi tướng).
- front: các tướng dàn chắn tuyến trước.
- reason: giải thích ngắn tối đa 2 câu bằng tiếng Việt.
"""

        private const val ECONOMY_SYSTEM_PROMPT =
            """Bạn là huấn luyện viên TFT Set 19 cấp Thách Đấu. Suy luận <think> và lý do 100% bằng tiếng Việt có dấu. Chỉ trả về duy nhất JSON gọn {"action":"SAVE|LEVEL|ROLL","reason":"tối đa 1 câu tiếng Việt"}."""

        private const val AUGMENT_SYSTEM_PROMPT =
            """Bạn là huấn luyện viên TFT Set 19 cấp Thách Đấu. Suy luận <think> và lý do 100% bằng tiếng Việt có dấu. Chỉ trả về duy nhất JSON gọn {"pick":"Tên lõi nâng cấp nên chọn","reason":"tối đa 1 câu tiếng Việt"}."""

        private const val ITEM_HOLDER_SYSTEM_PROMPT =
            """Bạn là huấn luyện viên TFT Set 19 cấp Thách Đấu. Suy luận <think> và lý do 100% bằng tiếng Việt có dấu. Chỉ trả về duy nhất JSON gọn {"holder":"Tên tướng cầm đồ tạm","items":["Trang bị"],"reason":"tối đa 1 câu tiếng Việt"}."""

        private const val LOCAL_COMPACT_JSON_PROMPT = """
Bạn là huấn luyện viên TFT Set 19 cấp Thách Đấu, điều khiển tool tự chơi. Đọc trạng thái và chỉ trả lời đúng một object JSON theo yêu cầu.
QUY TẮC BẮT BUỘC: Viết toàn bộ suy luận và lý do 100% bằng tiếng Việt có dấu, cực gọn. Không bán tướng khóa hoặc đang cầm đồ, tối đa 3 trang bị/tướng.
Định dạng JSON bắt buộc:
{"action":"SAVE|LEVEL|ROLL","comp":"tên bài nên chơi","carousel":"ưu tiên đi chợ lấy gì","roll_focus":"tập trung roll con nào ở cấp mấy","buy":["..."],"sell":["..."],"in_out":"Vào: ... | Ra: ...","carry":"...","items":["Trang bị -> Tướng"],"front":["..."],"reason":"ghi chú chiến thuật ngắn tiếng Việt"}
"""

        private const val LOCAL_ECONOMY_JSON_PROMPT =
            """Bạn là huấn luyện viên TFT Set 19. Suy luận <think> và trả lời 100% tiếng Việt, chỉ xuất JSON gọn: {"action":"SAVE|LEVEL|ROLL","reason":"lý do ngắn tiếng Việt"}"""

        private const val LOCAL_AUGMENT_JSON_PROMPT =
            """Bạn là huấn luyện viên TFT Set 19. Suy luận <think> và trả lời 100% tiếng Việt, chỉ xuất JSON gọn: {"pick":"Tên lõi","reason":"lý do ngắn tiếng Việt"}"""

        private const val LOCAL_ITEM_HOLDER_JSON_PROMPT =
            """Bạn là huấn luyện viên TFT Set 19. Suy luận <think> và trả lời 100% tiếng Việt, chỉ xuất JSON gọn: {"holder":"Tên tướng","items":["Trang bị 1"],"reason":"lý do ngắn tiếng Việt"}"""
    }
}
