package com.tftoverlay.assistant.validator

import com.tftoverlay.assistant.model.OcrCaptureResult
import com.tftoverlay.assistant.model.TftAdvice

enum class ValidationCode {
    SELL_EQUIPPED_OR_LOCKED,
    ITEM_SLOT_OVERFLOW,
    UNKNOWN_UNIT_IN_OUT
}

data class ValidationWarning(
    val code: ValidationCode,
    val message: String
)

data class ValidatedPlanResult(
    val originalAdvice: TftAdvice,
    val filteredAdvice: TftAdvice,
    val warnings: List<ValidationWarning>
) {
    val hasWarnings: Boolean
        get() = warnings.isNotEmpty()
}

/**
 * Lớp hậu kiểm (Guardrail) dành riêng cho kết quả JSON từ mô hình nhỏ (Qwen3-0.6B) hoặc Cloud AI:
 * 1. Cảnh báo & chặn đề xuất bán tướng đang có trang bị hoàn chỉnh hoặc tướng đang bị khóa (locked carry/holder).
 * 2. Cảnh báo & cắt bớt nếu danh sách `items` gán vượt quá 3 món đồ cho cùng một tướng (tính cả đồ đang đeo).
 * 3. Cảnh báo & lọc bỏ tên tướng trong `in_out` không hề tồn tại trên sân đấu / hàng chờ / cửa hàng.
 */
object PlanValidator {

    private const val MAX_ITEMS_PER_CHAMPION = 3

    fun validate(
        advice: TftAdvice,
        ocr: OcrCaptureResult,
        lockedUnits: Set<String> = emptySet()
    ): ValidatedPlanResult {
        val warnings = mutableListOf<ValidationWarning>()

        val allOwnedUnits = ocr.boardUnits + ocr.benchUnits
        val equippedMap = mutableMapOf<String, MutableList<String>>()
        for (unit in allOwnedUnits) {
            val key = normalizeUnitName(unit.name)
            if (key.isNotEmpty()) {
                val list = equippedMap.getOrPut(key) { mutableListOf() }
                list.addAll(unit.equippedItems)
            }
        }

        val normalizedLocked = buildSet {
            lockedUnits.mapTo(this) { normalizeUnitName(it) }
            allOwnedUnits.filter { it.isLocked }.mapTo(this) { normalizeUnitName(it.name) }
        }.filter { it.isNotEmpty() }.toSet()

        val ownedUnitKeys = allOwnedUnits.map { normalizeUnitName(it.name) }.filter { it.isNotEmpty() }.toSet()
        val availableUnitKeys = buildSet {
            addAll(ownedUnitKeys)
            ocr.shopUnits.mapTo(this) { normalizeUnitName(it) }
            advice.buy.mapTo(this) { normalizeUnitName(it) }
        }.filter { it.isNotEmpty() }.toSet()

        // Rule 1: Do not sell units holding completed items or locked carry/holder
        val filteredSell = mutableListOf<String>()
        for (sellEntry in advice.sell) {
            val unitKey = normalizeUnitName(sellEntry)
            val heldItems = equippedMap[unitKey].orEmpty()
            val isLocked = unitKey in normalizedLocked

            when {
                isLocked && heldItems.isNotEmpty() -> {
                    warnings.add(
                        ValidationWarning(
                            code = ValidationCode.SELL_EQUIPPED_OR_LOCKED,
                            message = "Chặn bán '$sellEntry': tướng đang bị khóa (locked) và đang cầm ${heldItems.size} trang bị."
                        )
                    )
                }

                isLocked -> {
                    warnings.add(
                        ValidationWarning(
                            code = ValidationCode.SELL_EQUIPPED_OR_LOCKED,
                            message = "Chặn bán '$sellEntry': tướng nằm trong danh sách khóa (locked carry/holder)."
                        )
                    )
                }

                heldItems.isNotEmpty() -> {
                    warnings.add(
                        ValidationWarning(
                            code = ValidationCode.SELL_EQUIPPED_OR_LOCKED,
                            message = "Chặn bán '$sellEntry': tướng đang cầm trang bị hoàn chỉnh (${heldItems.joinToString(", ")})."
                        )
                    )
                }

                else -> filteredSell.add(sellEntry)
            }
        }

        // Rule 2: Enforce max 3 items per champion (existing equipped + newly assigned)
        val runningItemCounts = mutableMapOf<String, Int>()
        for ((unitKey, existing) in equippedMap) {
            runningItemCounts[unitKey] = existing.size
        }

        val filteredItems = mutableListOf<String>()
        for (itemInstruction in advice.items) {
            val parsed = parseItemAssignment(itemInstruction)
            if (parsed == null) {
                filteredItems.add(itemInstruction)
                continue
            }

            val (targetName, assignedItems) = parsed
            val targetKey = normalizeUnitName(targetName)
            val currentCount = runningItemCounts[targetKey] ?: 0
            val remainingSlots = (MAX_ITEMS_PER_CHAMPION - currentCount).coerceAtLeast(0)

            if (currentCount + assignedItems.size > MAX_ITEMS_PER_CHAMPION) {
                warnings.add(
                    ValidationWarning(
                        code = ValidationCode.ITEM_SLOT_OVERFLOW,
                        message = "Quá 3 trang bị cho '$targetName' (đang có $currentCount món, AI gán thêm ${assignedItems.size} món)."
                    )
                )
                if (remainingSlots > 0) {
                    val kept = assignedItems.take(remainingSlots)
                    filteredItems.add("${kept.joinToString(" + ")} -> $targetName")
                    runningItemCounts[targetKey] = currentCount + kept.size
                }
            } else {
                filteredItems.add(itemInstruction)
                runningItemCounts[targetKey] = currentCount + assignedItems.size
            }
        }

        // Rule 3: Verify in/out champion names exist in board, bench, or shop
        val filteredInOut = validateInOut(
            inOutText = advice.inOut,
            ownedUnitKeys = ownedUnitKeys,
            availableUnitKeys = availableUnitKeys,
            warnings = warnings
        )

        val filteredAdvice = advice.copy(
            sell = filteredSell,
            items = filteredItems,
            inOut = filteredInOut
        )

        return ValidatedPlanResult(
            originalAdvice = advice,
            filteredAdvice = filteredAdvice,
            warnings = warnings
        )
    }

    private fun validateInOut(
        inOutText: String,
        ownedUnitKeys: Set<String>,
        availableUnitKeys: Set<String>,
        warnings: MutableList<ValidationWarning>
    ): String {
        // Only validate structured unit lists when we have recognized board/bench/shop units
        if (availableUnitKeys.isEmpty() || inOutText.isBlank()) return inOutText

        val inMatch = Regex("(?:Vào|Vao|In)\\s*:\\s*([^|;\\n]+)", RegexOption.IGNORE_CASE).find(inOutText)
        val outMatch = Regex("(?:Ra|Out)\\s*:\\s*([^|;\\n]+)", RegexOption.IGNORE_CASE).find(inOutText)

        if (inMatch == null && outMatch == null) {
            return inOutText
        }

        val validInUnits = mutableListOf<String>()
        if (inMatch != null) {
            val candidates = splitUnitNames(inMatch.groupValues[1])
            for (candidate in candidates) {
                val key = normalizeUnitName(candidate)
                if (key.isEmpty() || key in availableUnitKeys) {
                    validInUnits.add(candidate)
                } else {
                    warnings.add(
                        ValidationWarning(
                            code = ValidationCode.UNKNOWN_UNIT_IN_OUT,
                            message = "Loại bỏ '$candidate' ở mục Vào (in): không tồn tại trên sân, hàng chờ hoặc cửa hàng."
                        )
                    )
                }
            }
        }

        val validOutUnits = mutableListOf<String>()
        if (outMatch != null) {
            val candidates = splitUnitNames(outMatch.groupValues[1])
            for (candidate in candidates) {
                val key = normalizeUnitName(candidate)
                if (key.isEmpty() || key in ownedUnitKeys) {
                    validOutUnits.add(candidate)
                } else {
                    warnings.add(
                        ValidationWarning(
                            code = ValidationCode.UNKNOWN_UNIT_IN_OUT,
                            message = "Loại bỏ '$candidate' ở mục Ra (out): không có trên sân đấu hoặc hàng chờ hiện tại."
                        )
                    )
                }
            }
        }

        val parts = mutableListOf<String>()
        if (inMatch != null) {
            parts.add("Vào: ${if (validInUnits.isEmpty()) "Giữ nguyên" else validInUnits.joinToString(", ")}")
        }
        if (outMatch != null) {
            parts.add("Ra: ${if (validOutUnits.isEmpty()) "Giữ nguyên" else validOutUnits.joinToString(", ")}")
        }
        return parts.joinToString(" | ")
    }

    internal fun parseItemAssignment(instruction: String): Pair<String, List<String>>? {
        val arrowParts = instruction.split("->", "→")
        if (arrowParts.size == 2) {
            val itemsPart = arrowParts[0].trim()
            val targetName = arrowParts[1].trim()
            if (targetName.isNotEmpty() && itemsPart.isNotEmpty()) {
                val items = itemsPart.split("+", ",", "&")
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                return targetName to items
            }
        }

        val colonParts = instruction.split(":")
        if (colonParts.size == 2) {
            val targetName = colonParts[0].trim()
            val itemsPart = colonParts[1].trim()
            if (targetName.isNotEmpty() && itemsPart.isNotEmpty()) {
                val items = itemsPart.split("+", ",", "&")
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                return targetName to items
            }
        }
        return null
    }

    private fun splitUnitNames(raw: String): List<String> {
        return raw.split(",", "/")
            .map { it.trim() }
            .filter {
                it.isNotEmpty() &&
                    !it.equals("không đổi", ignoreCase = true) &&
                    !it.equals("giữ nguyên", ignoreCase = true) &&
                    !it.equals("none", ignoreCase = true)
            }
    }

    internal fun normalizeUnitName(raw: String): String {
        return raw
            .replace(Regex("\\([^)]*\\)"), " ")
            .replace(Regex("[1-3][*★]"), " ")
            .replace(Regex("[^\\p{L}\\p{N}\\s']"), " ")
            .trim()
            .replace(Regex("\\s+"), " ")
            .lowercase()
    }
}
