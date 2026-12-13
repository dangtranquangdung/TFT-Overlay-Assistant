package com.tftoverlay.assistant.model

import org.json.JSONArray
import org.json.JSONObject

enum class AiMode(val key: String, val label: String) {
    LOCAL_LLAMA("local_llama", "Native llama.cpp (Offline)"),
    CLOUD_GEMINI("cloud_gemini", "Gemini Cloud API");

    companion object {
        fun fromKey(key: String?): AiMode {
            return entries.firstOrNull { it.key == key } ?: LOCAL_LLAMA
        }
    }
}

enum class AnalysisTaskMode(
    val key: String,
    val label: String,
    val maxTokenCap: Int
) {
    FULL_ROUND("full", "Full Plan", 1024),
    ECONOMY("economy", "Economy", 72),
    AUGMENT_PICK("augment", "Augment Pick", 96),
    ITEM_HOLDER("item_holder", "Item Holder", 110);

    companion object {
        fun fromKey(key: String?): AnalysisTaskMode {
            return entries.firstOrNull { it.key == key } ?: FULL_ROUND
        }
    }
}

data class AppSettings(
    val aiMode: AiMode = AiMode.LOCAL_LLAMA,
    val geminiApiKey: String = "",
    val geminiModel: String = DEFAULT_GEMINI_MODEL,
    val localEndpoint: String = DEFAULT_LOCAL_ENDPOINT,
    val localModel: String = DEFAULT_LOCAL_MODEL,
    val localModelPath: String = DEFAULT_LOCAL_MODEL_PATH,
    val cpuThreads: Int = DEFAULT_CPU_THREADS,
    val contextSize: Int = DEFAULT_CONTEXT_SIZE,
    val lockedUnitsCsv: String = "",
    val temperature: Float = DEFAULT_TEMPERATURE,
    val maxTokens: Int = DEFAULT_MAX_TOKENS,
    val latencyAlertMs: Long = DEFAULT_LATENCY_ALERT_MS,
    val showThinkingBlock: Boolean = false,
    val ultraLowLatencyMode: Boolean = true,
    val autoAnalyzeOnNewRound: Boolean = true,
    val autoLaunchTft: Boolean = true
) {
    fun lockedUnitSet(): Set<String> {
        return lockedUnitsCsv.split(",", ";", "|")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    fun sanitizedTemperature(): Float = temperature.coerceIn(0.0f, 1.5f)

    // Giữ nguyên temperature cấu hình (mặc định 0.2f) để KHÔNG làm giảm chất lượng suy luận
    fun effectiveTemperature(): Float = sanitizedTemperature()

    fun sanitizedMaxTokens(): Int = maxTokens.coerceIn(48, 1024)

    fun sanitizedLatencyAlertMs(): Long = latencyAlertMs.coerceIn(500L, 15_000L)

    fun sanitizedCpuThreads(): Int = cpuThreads.coerceIn(1, 8)

    fun sanitizedContextSize(): Int = contextSize.coerceIn(512, 8192)

    /**
     * Giữ nguyên max_tokens đầy đủ (mặc định 260) cho Full Plan để không giảm chất lượng,
     * và tự động hạ max_tokens cho các chế độ JSON gọn (Economy <= 72, Augment <= 96, Holder <= 110).
     */
    fun resolveMaxTokens(taskMode: AnalysisTaskMode): Int {
        val base = sanitizedMaxTokens()
        return if (taskMode == AnalysisTaskMode.FULL_ROUND) {
            base
        } else {
            minOf(base, taskMode.maxTokenCap)
        }
    }

    companion object {
        const val DEFAULT_GEMINI_MODEL = "gemini-2.5-flash"
        const val DEFAULT_LOCAL_ENDPOINT = "http://127.0.0.1:8080/v1/chat/completions"
        const val DEFAULT_LOCAL_MODEL = "tft-qwen3-0.6b-q8_0.gguf"
        const val DEFAULT_LOCAL_MODEL_PATH = "/storage/emulated/0/Download/tft-qwen3-0.6b-q8_0.gguf"
        const val DEFAULT_CPU_THREADS = 4
        const val DEFAULT_CONTEXT_SIZE = 2048
        const val DEFAULT_TEMPERATURE = 0.2f
        const val DEFAULT_MAX_TOKENS = 260
        const val DEFAULT_LATENCY_ALERT_MS = 3000L
    }
}

data class AugmentEntry(
    val name: String,
    val tier: String? = null
)

data class UnitSnapshot(
    val name: String,
    val stars: Int = 1,
    val equippedItems: List<String> = emptyList(),
    val isLocked: Boolean = false
)

data class OcrCaptureResult(
    val stage: String,
    val hp: String,
    val gold: String,
    val level: String,
    val top4Target: String? = null,
    val augments: List<AugmentEntry> = emptyList(),
    val boardUnits: List<UnitSnapshot> = emptyList(),
    val benchUnits: List<UnitSnapshot> = emptyList(),
    val shopUnits: List<String> = emptyList(),
    val shopText: String,
    val boardAndBenchText: String,
    val itemsText: String,
    val combinedPromptText: String,
    val ocrLatencyMs: Long = 0L
)

data class InferenceMetrics(
    val ocrLatencyMs: Long = 0L,
    val aiLatencyMs: Long = 0L,
    val completionTokens: Int = 0,
    val tokensPerSecond: Double? = null,
    val effectiveMaxTokens: Int = AppSettings.DEFAULT_MAX_TOKENS,
    val latencyThresholdMs: Long = AppSettings.DEFAULT_LATENCY_ALERT_MS
) {
    val totalLatencyMs: Long
        get() = ocrLatencyMs + aiLatencyMs

    val isLatencyExceeded: Boolean
        get() = totalLatencyMs > latencyThresholdMs

    fun formattedTotalLatency(): String {
        return if (totalLatencyMs >= 1000L) {
            String.format(java.util.Locale.US, "%.2fs (%dms)", totalLatencyMs / 1000.0, totalLatencyMs)
        } else {
            "${totalLatencyMs}ms"
        }
    }

    fun summaryLine(): String {
        val tokSuffix = tokensPerSecond?.let {
            String.format(java.util.Locale.US, " • %.1f tok/s", it)
        } ?: ""
        return "Phản hồi: ${formattedTotalLatency()} (OCR ${ocrLatencyMs}ms + AI ${aiLatencyMs}ms)$tokSuffix • max_tokens=$effectiveMaxTokens"
    }
}

data class TftAdvice(
    val action: String,
    val buy: List<String>,
    val sell: List<String>,
    val inOut: String,
    val carry: String,
    val items: List<String>,
    val front: List<String>,
    val reason: String,
    val rawJson: String,
    val taskMode: AnalysisTaskMode = AnalysisTaskMode.FULL_ROUND,
    val compactHeadline: String? = null,
    val comp: String = "",
    val carousel: String = "",
    val rollFocus: String = ""
)

data class AiRoundResponse(
    val advice: TftAdvice,
    val thinkingBlock: String?,
    val metrics: InferenceMetrics
)

data class QaResponse(
    val answer: String,
    val thinkingBlock: String?,
    val metrics: InferenceMetrics
)

/**
 * Xây dựng prompt linh hoạt theo chuẩn 34306/LLM_TFT:
 * - Giữ nguyên cấu trúc dòng trạng thái tiếng Việt + thuật ngữ tiếng Anh (Stage, HP, Gold, Level, Board, Bench, Shop, Items, Augments).
 * - Khi thiếu thông tin tùy chọn ("Mốc top 4" hoặc tier lõi nâng cấp), tự động xử lý mềm mà không báo lỗi thiếu trường.
 */
object TftPromptBuilder {

    fun buildFlexibleStatePrompt(
        stage: String,
        hp: String,
        gold: String,
        level: String,
        top4Target: String? = null,
        augments: List<AugmentEntry> = emptyList(),
        boardUnits: List<UnitSnapshot> = emptyList(),
        benchUnits: List<UnitSnapshot> = emptyList(),
        shopUnits: List<String> = emptyList(),
        rawTopHud: String = "",
        rawShop: String = "",
        rawBoard: String = "",
        rawItems: String = "",
        lockedUnits: Set<String> = emptySet()
    ): String {
        val safeStage = stage.ifBlank { "Không rõ" }
        val safeHp = hp.ifBlank { "Không rõ" }
        val safeGold = gold.ifBlank { "Không rõ" }
        val safeLevel = level.ifBlank { "Không rõ" }

        return buildString {
            appendLine("Vòng đấu (Stage): $safeStage | Máu (HP): $safeHp | Vàng (Gold): $safeGold | Cấp độ (Level): $safeLevel")

            // Optional field: "Mốc top 4" — omit cleanly when unavailable, never fail
            val cleanTop4 = top4Target?.trim().orEmpty()
            if (cleanTop4.isNotEmpty()) {
                appendLine("Mốc top 4: $cleanTop4")
            }

            // Optional field: Augments — works with or without tier (Silver / Gold / Prismatic)
            if (augments.isNotEmpty()) {
                val formattedAugments = augments.joinToString(", ") { entry ->
                    val cleanTier = entry.tier?.trim().orEmpty()
                    if (cleanTier.isNotEmpty()) "${entry.name} ($cleanTier)" else entry.name
                }
                appendLine("Lõi nâng cấp (Augments): $formattedAugments")
            }

            val boardSummary = if (boardUnits.isNotEmpty()) {
                boardUnits.joinToString(", ") { unit ->
                    val itemSuffix = if (unit.equippedItems.isNotEmpty()) {
                        " [${unit.equippedItems.joinToString(", ")}]"
                    } else ""
                    "${unit.name} ${unit.stars}*$itemSuffix"
                }
            } else {
                rawBoard.ifBlank { "(Chưa nhận diện rõ)" }
            }
            appendLine("Sân đấu (Board): $boardSummary")

            val benchSummary = if (benchUnits.isNotEmpty()) {
                benchUnits.joinToString(", ") { unit ->
                    val itemSuffix = if (unit.equippedItems.isNotEmpty()) {
                        " [${unit.equippedItems.joinToString(", ")}]"
                    } else ""
                    "${unit.name} ${unit.stars}*$itemSuffix"
                }
            } else {
                "(Không có hoặc đọc chung trong Board)"
            }
            appendLine("Hàng chờ (Bench): $benchSummary")

            val shopSummary = if (shopUnits.isNotEmpty()) {
                shopUnits.joinToString(", ")
            } else {
                rawShop.ifBlank { "(Chưa nhận diện rõ)" }
            }
            appendLine("Cửa hàng (Shop): $shopSummary")
            appendLine("Trang bị (Items): ${rawItems.ifBlank { "(Trống)" }}")

            if (lockedUnits.isNotEmpty()) {
                appendLine("Tướng đang khóa (Locked carry/holder): ${lockedUnits.joinToString(", ")}")
            }

            if (rawTopHud.isNotBlank()) {
                appendLine("OCR Top HUD: $rawTopHud")
            }
        }.trimEnd()
    }
}

object TftJsonParser {

    fun parse(rawContent: String, taskMode: AnalysisTaskMode = AnalysisTaskMode.FULL_ROUND): TftAdvice {
        val cleaned = extractJsonObject(rawContent)
        val json = JSONObject(cleaned)

        val reason = json.optString("reason", "").ifBlank { "Ưu tiên giữ máu và tối ưu lợi tức." }

        return when (taskMode) {
            AnalysisTaskMode.ECONOMY -> {
                val action = normalizeAction(json.optString("action", "SAVE"))
                TftAdvice(
                    action = action,
                    buy = emptyList(),
                    sell = emptyList(),
                    inOut = "Chế độ Economy gọn (chỉ đánh giá SAVE / LEVEL / ROLL)",
                    carry = "Không đổi",
                    items = emptyList(),
                    front = emptyList(),
                    reason = reason,
                    rawJson = json.toString(2),
                    taskMode = taskMode,
                    compactHeadline = "ECONOMY: $action"
                )
            }

            AnalysisTaskMode.AUGMENT_PICK -> {
                val pick = json.optString("pick", "").ifBlank {
                    json.optString("augment", "Chọn lõi mạnh nhất theo form hiện tại")
                }
                TftAdvice(
                    action = "SAVE",
                    buy = emptyList(),
                    sell = emptyList(),
                    inOut = "Chế độ Augment Pick gọn",
                    carry = pick,
                    items = emptyList(),
                    front = emptyList(),
                    reason = reason,
                    rawJson = json.toString(2),
                    taskMode = taskMode,
                    compactHeadline = "CHỌN LÕI: $pick"
                )
            }

            AnalysisTaskMode.ITEM_HOLDER -> {
                val holder = json.optString("holder", "").ifBlank {
                    json.optString("carry", "Chưa xác định tướng cầm đồ")
                }
                val items = parseStringList(json, "items")
                TftAdvice(
                    action = "SAVE",
                    buy = emptyList(),
                    sell = emptyList(),
                    inOut = "Chế độ Item Holder gọn",
                    carry = holder,
                    items = items,
                    front = emptyList(),
                    reason = reason,
                    rawJson = json.toString(2),
                    taskMode = taskMode,
                    compactHeadline = "ITEM HOLDER: $holder"
                )
            }

            AnalysisTaskMode.FULL_ROUND -> {
                val action = normalizeAction(json.optString("action", "SAVE"))
                val comp = firstNonBlank(json, "comp", "composition", "team_comp", "go_to_comp")
                val carousel = firstNonBlank(json, "carousel", "carousel_pick", "di_cho")
                val rollFocus = firstNonBlank(json, "roll_focus", "rollFocus", "focus_roll", "target_roll")
                val buy = parseStringList(json, "buy")
                val sell = parseStringList(json, "sell")
                val inOut = when {
                    json.has("in_out") -> formatAnyValue(json.opt("in_out"))
                    json.has("in/out") -> formatAnyValue(json.opt("in/out"))
                    json.has("inOut") -> formatAnyValue(json.opt("inOut"))
                    else -> "Giữ nguyên đội hình hiện tại"
                }
                val carry = json.optString("carry", "").ifBlank { "Chưa xác định" }
                val items = parseStringList(json, "items")
                val front = parseStringList(json, "front")

                TftAdvice(
                    action = action,
                    buy = buy,
                    sell = sell,
                    inOut = inOut,
                    carry = carry,
                    items = items,
                    front = front,
                    reason = reason,
                    rawJson = json.toString(2),
                    taskMode = AnalysisTaskMode.FULL_ROUND,
                    comp = comp,
                    carousel = carousel,
                    rollFocus = rollFocus
                )
            }
        }
    }

    fun extractThinkingBlock(raw: String): String? {
        val match = Regex("<think>([\\s\\S]*?)</think>", RegexOption.IGNORE_CASE).find(raw)
        return match?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun stripThinkingTags(raw: String): String {
        return raw
            .replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    internal fun extractJsonObject(raw: String): String {
        val withoutThink = stripThinkingTags(raw)
            .replace(Regex("```json", RegexOption.IGNORE_CASE), "")
            .replace("```", "")
            .trim()

        val start = withoutThink.indexOf('{')
        val end = withoutThink.lastIndexOf('}')
        if (start >= 0 && end > start) {
            return withoutThink.substring(start, end + 1)
        }
        if (start >= 0) {
            val repaired = repairTruncatedJson(withoutThink.substring(start))
            if (repaired != null) return repaired
        }
        throw IllegalArgumentException("Phản hồi AI không chứa JSON hợp lệ: ${withoutThink.take(160)}")
    }

    private fun repairTruncatedJson(fragment: String): String? {
        val trimmed = fragment.trim().trimEnd(',')
        if (!trimmed.startsWith("{")) return null

        val sb = StringBuilder(trimmed)
        var inString = false
        var escaped = false
        var braceDepth = 0
        var bracketDepth = 0

        for (ch in trimmed) {
            if (escaped) {
                escaped = false
                continue
            }
            if (ch == '\\' && inString) {
                escaped = true
                continue
            }
            if (ch == '"') {
                inString = !inString
                continue
            }
            if (!inString) {
                when (ch) {
                    '{' -> braceDepth++
                    '}' -> braceDepth--
                    '[' -> bracketDepth++
                    ']' -> bracketDepth--
                }
            }
        }

        if (inString) sb.append('"')
        var result = sb.toString().trimEnd().trimEnd(',', ':')
        val closing = StringBuilder(result)
        repeat(bracketDepth.coerceAtLeast(0)) { closing.append(']') }
        repeat(braceDepth.coerceAtLeast(0)) { closing.append('}') }

        val candidate = closing.toString()
        return runCatching {
            JSONObject(candidate)
            candidate
        }.getOrNull()
    }

    private fun firstNonBlank(json: JSONObject, vararg keys: String): String {
        for (key in keys) {
            val v = json.optString(key, "").trim()
            if (v.isNotEmpty() && !v.equals("null", ignoreCase = true)) {
                return v
            }
        }
        return ""
    }

    private fun normalizeAction(value: String): String {
        val upper = value.trim().uppercase()
        return when {
            upper.contains("ROLL") || upper.contains("XOAY") -> "ROLL"
            upper.contains("LEVEL") || upper.contains("UP") || upper.contains("LEN CAP") -> "LEVEL"
            else -> "SAVE"
        }
    }

    private fun parseStringList(json: JSONObject, key: String): List<String> {
        val value = json.opt(key) ?: return emptyList()
        return when (value) {
            is JSONArray -> buildList {
                for (i in 0 until value.length()) {
                    val item = value.optString(i, "").trim()
                    if (item.isNotEmpty()) add(item)
                }
            }
            is String -> value.split(",", ";", "|")
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.equals("none", ignoreCase = true) }
            else -> emptyList()
        }
    }

    private fun formatAnyValue(value: Any?): String {
        return when (value) {
            null, JSONObject.NULL -> "Giữ nguyên"
            is JSONObject -> {
                val ins = value.opt("in")
                val outs = value.opt("out")
                "Vào: ${formatAnyValue(ins)} | Ra: ${formatAnyValue(outs)}"
            }
            is JSONArray -> {
                val items = mutableListOf<String>()
                for (i in 0 until value.length()) {
                    val v = value.optString(i, "").trim()
                    if (v.isNotEmpty()) items.add(v)
                }
                if (items.isEmpty()) "Giữ nguyên" else items.joinToString(", ")
            }
            else -> value.toString().trim().ifEmpty { "Giữ nguyên" }
        }
    }
}

/**
 * Bộ tổng hợp & bổ sung chiến thuật tức thì (Zero-Blank Guarantee):
 * Khi model local (Qwen3-0.6B) thiếu trường hoặc bị ngắt giữa chừng, tự động điền đầy đủ
 * Bài nên chơi (comp), Đi chợ lấy gì (carousel), Tập trung roll con nào (rollFocus),
 * hành động SAVE/LEVEL/ROLL, mua tướng và ghép đồ từ chính dữ liệu OCR màn hình TFT Mobile.
 */
object TftAdviceSynthesizer {

    private data class CompRule(
        val keywords: List<String>,
        val compName: String,
        val primaryCarry: String,
        val primaryTank: String,
        val bisCarousel: String,
        val bisItem: String
    )

    private val COMP_RULES = listOf(
        CompRule(
            keywords = listOf("ziggs", "kennen", "lulu", "ahri", "lux", "annie", "seraphine", "hyperpop", "pháp sư", "phap su"),
            compName = "Pháp Sư / Hyperpop AP (Ziggs / Ahri + Vệ Sĩ tuyến trước)",
            primaryCarry = "Ziggs (hoặc Ahri / Lux cầm đồ AP)",
            primaryTank = "Kennen / Neeko / Blitzcrank",
            bisCarousel = "Nước Mắt > Gậy Quá Khổ > Kiếm B.F (ghép Shojin / Bùa Xanh / Găng Bảo Thạch)",
            bisItem = "Ngọn Giáo Shojin / Găng Bảo Thạch -> Ziggs"
        ),
        CompRule(
            keywords = listOf("varus", "corki", "ezreal", "caitlyn", "jhin", "jinx", "aphelios", "tristana", "rock", "encore", "xạ thủ"),
            compName = "Xạ Thủ / Liên Xạ AD (Varus / Corki + Dàn chắn Hộ Vệ)",
            primaryCarry = "Varus (hoặc Corki / Ezreal)",
            primaryTank = "Illaoi / Kennen / Sett",
            bisCarousel = "Cung Gỗ > Kiếm B.F > Găng Đấu Tập (ghép Cuồng Đao / Vô Cực Kiếm / Cung Xanh)",
            bisItem = "Cuồng Đao Guinsoo / Vô Cực Kiếm -> Varus"
        ),
        CompRule(
            keywords = listOf("katarina", "akali", "zed", "yone", "riven", "viego", "qiyana", "đồ tể", "do te", "cuồng nhiệt"),
            compName = "Đồ Tể / Cuồng Nhiệt Cận Chiến (Katarina / Zed / Yone)",
            primaryCarry = "Katarina (hoặc Zed / Yone)",
            primaryTank = "Mordekaiser / Sett / Neeko",
            bisCarousel = "Kiếm B.F > Găng Đấu Tập > Áo Choàng Bạc (ghép Huyết Kiếm / Bàn Tay Công Lý / Quyền Năng)",
            bisItem = "Bàn Tay Công Lý / Găng Bảo Thạch -> Katarina"
        ),
        CompRule(
            keywords = listOf("illaoi", "thresh", "amumu", "mordekaiser", "blitzcrank", "sett", "garen", "vệ sĩ", "hộ vệ"),
            compName = "Đấu Sĩ / Hộ Vệ Flex 4 tiền (Giữ máu lên 8 xoay bài Carry 4 vàng)",
            primaryCarry = "Carry 4 tiền theo đồ rơi (Ezreal / Ahri / Caitlyn)",
            primaryTank = "Illaoi / Blitzcrank / Thresh",
            bisCarousel = "Đai Lưng / Giáp Lưới hoặc Cung Gỗ / Gậy Quá Khổ cho Carry",
            bisItem = "Giáp Máu Warmog / Giáp Gai -> Tank chính"
        )
    )

    fun enrichOrFallback(
        parsed: TftAdvice?,
        ocr: OcrCaptureResult,
        taskMode: AnalysisTaskMode = AnalysisTaskMode.FULL_ROUND
    ): TftAdvice {
        val stageParts = ocr.stage.split("-")
        val stageNum = stageParts.getOrNull(0)?.toIntOrNull() ?: 2
        val roundNum = stageParts.getOrNull(1)?.toIntOrNull() ?: 1
        val goldInt = ocr.gold.filter { it.isDigit() }.toIntOrNull() ?: 10
        val hpInt = ocr.hp.filter { it.isDigit() }.toIntOrNull() ?: 100
        val levelInt = ocr.level.filter { it.isDigit() }.toIntOrNull() ?: (stageNum + 2).coerceIn(3, 9)

        val corpus = buildString {
            append(ocr.shopUnits.joinToString(" "))
            append(' ')
            append(ocr.shopText)
            append(' ')
            append(ocr.boardAndBenchText)
            append(' ')
            append(ocr.itemsText)
        }.lowercase()

        val matchedRule = COMP_RULES.firstOrNull { rule ->
            rule.keywords.any { kw -> corpus.contains(kw) }
        }

        val isCarouselRound = roundNum == 4 && stageNum in 2..6
        val isAugmentRound = (stageNum == 2 && roundNum == 1) ||
            (stageNum == 3 && roundNum == 2) ||
            (stageNum == 4 && roundNum == 2)

        val defaultAction = when {
            hpInt <= 32 && goldInt >= 16 -> "ROLL"
            stageNum >= 4 && roundNum == 2 && levelInt <= 7 && goldInt >= 28 -> "LEVEL"
            stageNum >= 4 && goldInt >= 30 && hpInt <= 55 -> "ROLL"
            stageNum == 2 && roundNum == 1 && goldInt >= 8 && levelInt < 4 -> "LEVEL"
            stageNum == 3 && roundNum == 2 && levelInt < 6 && goldInt >= 20 -> "LEVEL"
            else -> "SAVE"
        }

        val detectedShop = ocr.shopUnits.filter { it.length >= 2 }
        val defaultComp = matchedRule?.compName ?: if (detectedShop.isNotEmpty()) {
            "Flex giữ máu theo shop (${detectedShop.take(3).joinToString(", ")}) -> lên 8 xoay bài 4 tiền"
        } else {
            "Flex giữ máu chuẩn Meta (2 Tank + 2 Carry đầu trận -> Fast 8)"
        }

        val defaultCarousel = if (isCarouselRound) {
            "VÒNG ĐI CHỢ (${ocr.stage})! " + (matchedRule?.bisCarousel
                ?: "Ưu tiên Cung Gỗ / Kiếm B.F / Nước Mắt (hoặc tướng 3-4 tiền cầm mảnh chuẩn).")
        } else {
            "Đi chợ tới (${stageNum}-4): " + (matchedRule?.bisCarousel
                ?: "Ưu tiên Cung Gỗ / Kiếm B.F / Gậy Quá Khổ cho Carry, hoặc Đai Lưng cho Tank.")
        }

        val focusTarget = parsed?.carry
            ?.takeIf { it.isNotBlank() && !it.equals("Chưa xác định", ignoreCase = true) }
            ?: matchedRule?.primaryCarry
            ?: detectedShop.firstOrNull()
            ?: "Carry chủ lực & Tank 2 sao"

        val defaultRollFocus = when {
            stageNum <= 2 -> {
                val earlyPicks = if (detectedShop.isNotEmpty()) detectedShop.take(2).joinToString(", ") else "cặp tướng 1-2 tiền"
                "KHÔNG roll sớm ở ${ocr.stage}; chỉ mua tự nhiên $earlyPicks để giữ mốc lợi tức 10-50 vàng."
            }
            stageNum == 3 -> {
                if (hpInt <= 55) {
                    "Roll nhẹ ở cấp 6-7 tìm 2 sao cho $focusTarget và tuyến trước (giữ lại ít nhất 20-30 vàng)."
                } else {
                    "Giữ 50 vàng lên cấp 7-8; chưa cần roll sâu trừ khi đang thiếu 1 mảnh lên 2 sao."
                }
            }
            else -> {
                "Tập trung roll ở cấp ${levelInt.coerceAtLeast(8)} tìm 2 sao cho $focusTarget và ${matchedRule?.primaryTank ?: "Tank chính 4 tiền"}."
            }
        }

        val defaultCarry = matchedRule?.primaryCarry ?: detectedShop.firstOrNull() ?: "Chủ lực có đồ mạnh nhất trên sân"
        val defaultBuy = if (detectedShop.isNotEmpty()) detectedShop.take(2) else emptyList()
        val defaultItems = matchedRule?.let { listOf(it.bisItem) } ?: emptyList()
        val defaultFront = matchedRule?.primaryTank?.split("/")?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()

        val stageBanner = when {
            isCarouselRound -> "[Vòng đi chợ ${ocr.stage}] "
            isAugmentRound -> "[Vòng chọn Lõi ${ocr.stage}] "
            else -> ""
        }

        val defaultReason = "${stageBanner}Vòng ${ocr.stage} (HP ${ocr.hp}, ${ocr.gold} vàng): ưu tiên $defaultAction, theo khung $defaultComp để giữ máu và tối ưu lợi tức."

        if (parsed == null) {
            return TftAdvice(
                action = defaultAction,
                buy = defaultBuy,
                sell = emptyList(),
                inOut = if (detectedShop.isNotEmpty()) "Vào: ${detectedShop.first()} (nếu lên 2 sao hoặc kích hệ) | Ra: Giữ nguyên" else "Giữ nguyên đội hình mạnh nhất",
                carry = defaultCarry,
                items = defaultItems,
                front = defaultFront,
                reason = defaultReason,
                rawJson = JSONObject().apply {
                    put("action", defaultAction)
                    put("comp", defaultComp)
                    put("carousel", defaultCarousel)
                    put("roll_focus", defaultRollFocus)
                    put("carry", defaultCarry)
                    put("reason", defaultReason)
                }.toString(2),
                taskMode = taskMode,
                comp = defaultComp,
                carousel = defaultCarousel,
                rollFocus = defaultRollFocus
            )
        }

        val cleanReason = if (parsed.reason.isBlank() || parsed.reason == "Ưu tiên giữ máu và tối ưu lợi tức.") {
            defaultReason
        } else {
            "$stageBanner${parsed.reason}"
        }

        return parsed.copy(
            comp = parsed.comp.ifBlank { defaultComp },
            carousel = parsed.carousel.ifBlank { defaultCarousel },
            rollFocus = parsed.rollFocus.ifBlank { defaultRollFocus },
            buy = if (parsed.buy.isEmpty() && taskMode == AnalysisTaskMode.FULL_ROUND) defaultBuy else parsed.buy,
            carry = if (parsed.carry.isBlank() || parsed.carry == "Chưa xác định") defaultCarry else parsed.carry,
            items = if (parsed.items.isEmpty() && taskMode == AnalysisTaskMode.FULL_ROUND) defaultItems else parsed.items,
            front = if (parsed.front.isEmpty() && taskMode == AnalysisTaskMode.FULL_ROUND) defaultFront else parsed.front,
            reason = cleanReason
        )
    }
}

/**
 * Kho tri thức hỏi đáp nhanh ngoại tuyến (Zero-Blank Q&A Guarantee):
 * Khi câu hỏi chưa nạp model GGUF hoặc model trả về rỗng do thiếu token, luôn trả lời
 * ngắn gọn, đúng trọng tâm bằng tiếng Việt về ghép đồ, đi chợ, lõi nâng cấp và mốc roll.
 */
object TftKnowledgeFallback {

    fun answer(question: String): String {
        val q = question.trim().lowercase()
        return when {
            q.contains("vô cực") || q.contains("cung xanh") || q.contains("diệt") ||
                q.contains("ghép") || q.contains("đồ") || q.contains("trang bị") || q.contains("item") ->
                "• Vô Cực Kiếm = Kiếm B.F + Găng Đấu Tập\n" +
                    "• Cung Xanh = Cung Gỗ + Găng Đấu Tập (xuyên giáp cho Xạ Thủ)\n" +
                    "• Diệt Khổng Lồ = Kiếm B.F + Cung Gỗ (trị tuyến trước nhiều máu)\n" +
                    "• Cuồng Đao Guinsoo = Cung Gỗ + Gậy Quá Khổ\n" +
                    "• Ngọn Giáo Shojin = Kiếm B.F + Nước Mắt Nữ Thần\n" +
                    "• Găng Bảo Thạch = Gậy Quá Khổ + Găng Đấu Tập"

            q.contains("lõi") || q.contains("augment") ->
                "• Vòng 2-1: ưu tiên lõi kinh tế / trang bị (Đầu Tư, Túi Đồ Cỡ Đại) nếu bài đầu trận chưa đẹp.\n" +
                    "• Vòng 3-2 & 4-2: ưu tiên lõi giao tranh (Khảm Bảo Thạch, Tiếp Sức, Lá Chắn) để chốt top 4 khi máu dưới 60."

            q.contains("đi chợ") || q.contains("carousel") ->
                "• Chơi Carry AD (Varus/Corki/Ezreal): ưu tiên Cung Gỗ > Kiếm B.F > Găng Đấu Tập.\n" +
                    "• Chơi Carry AP (Ziggs/Ahri/Lux): ưu tiên Nước Mắt > Gậy Quá Khổ > Găng.\n" +
                    "• Đủ đồ Carry rồi thì lấy Đai Lưng / Giáp Lưới ghép đồ chống chịu cho Tank chính."

            q.contains("roll") || q.contains("cấp 8") || q.contains("lên cấp") || q.contains("kinh tế") ->
                "• Mốc chuẩn: lên cấp 4 (2-1), cấp 5 (2-5), cấp 6 (3-2), cấp 7 (3-5/4-1), cấp 8 (4-2).\n" +
                    "• Giữ lợi tức 50 vàng; chỉ xả tiền roll sớm ở cấp 6-7 khi máu tụt dưới 45 hoặc đang nhiều cặp tướng chờ lên 2 sao."

            else ->
                "• Giữ 2 Tank + 2 Carry đầu trận và tích mốc 50 vàng lên cấp 8 ở 4-2.\n" +
                    "• Ghép sớm 1 món Carry (Shojin / Cuồng Đao / Vô Cực) và 1 món Tank (Warmog / Giáp Gai) để giữ máu vào Top 4."
        }
    }
}
