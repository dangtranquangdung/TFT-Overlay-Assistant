package com.tftoverlay.assistant.ocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.tftoverlay.assistant.model.AugmentEntry
import com.tftoverlay.assistant.model.OcrCaptureResult
import com.tftoverlay.assistant.model.TftPromptBuilder
import com.tftoverlay.assistant.model.UnitSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class ScreenOcrHelper(
    private val context: Context,
    private val mediaProjection: MediaProjection,
    private val onProjectionStopped: () -> Unit
) {

    private val recognizer: TextRecognizer =
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    private val captureThread = HandlerThread("TftOcrCaptureThread").apply { start() }
    private val captureHandler = Handler(captureThread.looper)
    private val released = AtomicBoolean(false)

    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var captureWidth: Int = 0
    private var captureHeight: Int = 0
    private var lastRawScreenWidth: Int = 0
    private var lastRawScreenHeight: Int = 0
    private var screenDensity: Int = 0
    private val displayLock = Any()

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            release()
            onProjectionStopped()
        }
    }

    init {
        mediaProjection.registerCallback(projectionCallback, captureHandler)
        ensureDisplayMatchesCurrentScreen(forceRecreate = true)
    }

    /**
     * Tự động phát hiện xoay màn hình (dọc -> ngang khi tự mở TFT Mobile) để tái tạo VirtualDisplay
     * đúng tỷ lệ ngang 16:9 / 20:9, giúp OCR bắt trọn cửa hàng 5 tướng và thanh Stage.
     */
    fun ensureDisplayMatchesCurrentScreen(forceRecreate: Boolean = false) {
        if (released.get()) return
        synchronized(displayLock) {
            if (released.get()) return
            val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)

            val rawW = metrics.widthPixels.coerceAtLeast(360)
            val rawH = metrics.heightPixels.coerceAtLeast(360)
            if (!forceRecreate &&
                virtualDisplay != null &&
                imageReader != null &&
                rawW == lastRawScreenWidth &&
                rawH == lastRawScreenHeight
            ) {
                return
            }

            // Thu gọn khung hình về tối đa 1280px cạnh dài giúp ML Kit OCR chạy nhanh gấp 2-3 lần
            val maxDim = maxOf(rawW, rawH).coerceAtLeast(1)
            val scale = if (maxDim > 1280) 1280f / maxDim.toFloat() else 1.0f
            val newW = (rawW * scale).toInt().coerceAtLeast(360)
            val newH = (rawH * scale).toInt().coerceAtLeast(360)

            runCatching { virtualDisplay?.release() }
            runCatching {
                imageReader?.setOnImageAvailableListener(null, null)
                imageReader?.close()
            }

            lastRawScreenWidth = rawW
            lastRawScreenHeight = rawH
            captureWidth = newW
            captureHeight = newH
            screenDensity = metrics.densityDpi

            imageReader = ImageReader.newInstance(
                captureWidth,
                captureHeight,
                PixelFormat.RGBA_8888,
                2
            )

            virtualDisplay = mediaProjection.createVirtualDisplay(
                "TftOverlayCapture",
                captureWidth,
                captureHeight,
                screenDensity,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader?.surface,
                null,
                captureHandler
            )
        }
    }

    /**
     * Quét siêu nhanh (<35ms) duy nhất thanh Vòng đấu (Stage) trên cùng để phục vụ
     * bộ tự động nhận diện đổi round mà không gây giật lag game TFT Mobile.
     */
    suspend fun peekStageFast(): String? = withContext(Dispatchers.Default) {
        if (released.get()) return@withContext null
        ensureDisplayMatchesCurrentScreen()

        val fullFrame = acquireLatestBitmapWithRetry(maxAttempts = 3, delayMs = 20L) ?: return@withContext null
        val stageStrip = try {
            cropNormalized(fullFrame, RectF(0.24f, 0.0f, 0.76f, 0.11f))
        } finally {
            if (!fullFrame.isRecycled) {
                fullFrame.recycle()
            }
        }

        val text = try {
            recognizeCropAndRecycle(stageStrip)
        } catch (_: Throwable) {
            ""
        }
        val stage = extractStage(text)
        stage.takeIf { it != "Không rõ" }
    }

    suspend fun captureAndRecognize(lockedUnits: Set<String> = emptySet()): OcrCaptureResult =
        withContext(Dispatchers.Default) {
            if (released.get()) {
                throw IllegalStateException("MediaProjection đã dừng. Vui lòng khởi chạy lại Overlay.")
            }

            ensureDisplayMatchesCurrentScreen()
            val startMs = SystemClock.elapsedRealtime()
            val fullFrame = acquireLatestBitmapWithRetry()
                ?: throw IllegalStateException("Không thể lấy khung hình từ màn hình game. Hãy thử lại.")

            // Bố cục TFT Mobile màn hình ngang:
            // - crops[0]: Thanh trên cùng (Stage 1-2..6-5, đồng hồ)
            // - crops[1]: Hàng trang bị bên trái
            // - crops[2]: Sân đấu + nút Đổi lại / Mua XP / Vàng / Máu bên phải-dưới
            // - crops[3]: Cửa hàng 5 thẻ tướng nằm phía trên màn hình TFT Mobile
            val crops = try {
                listOf(
                    cropNormalized(fullFrame, RectF(0.22f, 0.0f, 0.78f, 0.11f)),
                    cropNormalized(fullFrame, RectF(0.0f, 0.14f, 0.19f, 0.88f)),
                    cropNormalized(fullFrame, RectF(0.14f, 0.36f, 1.0f, 0.99f)),
                    cropNormalized(fullFrame, RectF(0.16f, 0.03f, 0.99f, 0.43f))
                )
            } finally {
                if (!fullFrame.isRecycled) {
                    fullFrame.recycle()
                }
            }

            try {
                val (topHudText, itemsText, boardText, shopText) = coroutineScope {
                    val topHudDef = async { recognizeCropAndRecycle(crops[0]) }
                    val itemsDef = async { recognizeCropAndRecycle(crops[1]) }
                    val boardDef = async { recognizeCropAndRecycle(crops[2]) }
                    val shopDef = async { recognizeCropAndRecycle(crops[3]) }
                    listOf(topHudDef.await(), itemsDef.await(), boardDef.await(), shopDef.await())
                }

                val stage = extractStage(topHudText)
                val hp = extractHp(topHudText, boardText)
                val gold = extractGold("$shopText\n$boardText", topHudText)
                val level = extractLevel("$shopText\n$boardText", topHudText)
                val top4Target = extractOptionalTop4Target(topHudText)
                val augments = extractOptionalAugments(boardText, topHudText)

                val cleanTopHud = cleanMultiline(topHudText)
                val cleanShop = cleanMultiline(shopText)
                val cleanBoard = cleanMultiline(boardText)
                val cleanItems = cleanMultiline(itemsText)

                val parsedShopUnits = parseShopUnitNames(shopText)
                val parsedBoardUnits = parseDetectedUnits(boardText, lockedUnits)

                val combinedPrompt = TftPromptBuilder.buildFlexibleStatePrompt(
                    stage = stage,
                    hp = hp,
                    gold = gold,
                    level = level,
                    top4Target = top4Target,
                    augments = augments,
                    boardUnits = parsedBoardUnits,
                    benchUnits = emptyList(),
                    shopUnits = parsedShopUnits,
                    rawTopHud = cleanTopHud,
                    rawShop = cleanShop,
                    rawBoard = cleanBoard,
                    rawItems = cleanItems,
                    lockedUnits = lockedUnits
                )

                val ocrElapsedMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)

                OcrCaptureResult(
                    stage = stage,
                    hp = hp,
                    gold = gold,
                    level = level,
                    top4Target = top4Target,
                    augments = augments,
                    boardUnits = parsedBoardUnits,
                    benchUnits = emptyList(),
                    shopUnits = parsedShopUnits,
                    shopText = cleanShop,
                    boardAndBenchText = cleanBoard,
                    itemsText = cleanItems,
                    combinedPromptText = combinedPrompt,
                    ocrLatencyMs = ocrElapsedMs
                )
            } finally {
                crops.forEach { crop ->
                    if (!crop.isRecycled) {
                        crop.recycle()
                    }
                }
            }
        }

    private suspend fun recognizeCropAndRecycle(crop: Bitmap): String {
        return try {
            recognizeBitmap(crop)
        } finally {
            if (!crop.isRecycled) {
                crop.recycle()
            }
        }
    }

    private suspend fun acquireLatestBitmapWithRetry(
        maxAttempts: Int = 8,
        delayMs: Long = 25L
    ): Bitmap? {
        val reader = imageReader ?: return null
        repeat(maxAttempts) {
            if (released.get()) return null
            val image = runCatching { reader.acquireLatestImage() }.getOrNull()
            if (image != null) {
                return try {
                    imageToBitmap(image)
                } finally {
                    image.close()
                }
            }
            delay(delayMs)
        }
        return null
    }

    private fun imageToBitmap(image: Image): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * image.width

        val paddedBitmap = Bitmap.createBitmap(
            image.width + rowPadding / pixelStride,
            image.height,
            Bitmap.Config.ARGB_8888
        )
        return try {
            paddedBitmap.copyPixelsFromBuffer(buffer)
            if (rowPadding == 0) {
                paddedBitmap
            } else {
                val cropped = Bitmap.createBitmap(paddedBitmap, 0, 0, image.width, image.height)
                paddedBitmap.recycle()
                cropped
            }
        } catch (t: Throwable) {
            if (!paddedBitmap.isRecycled) {
                paddedBitmap.recycle()
            }
            throw t
        }
    }

    private fun cropNormalized(source: Bitmap, rect: RectF): Bitmap {
        val left = (source.width * rect.left).toInt().coerceIn(0, source.width - 1)
        val top = (source.height * rect.top).toInt().coerceIn(0, source.height - 1)
        val right = (source.width * rect.right).toInt().coerceIn(left + 1, source.width)
        val bottom = (source.height * rect.bottom).toInt().coerceIn(top + 1, source.height)
        return Bitmap.createBitmap(source, left, top, right - left, bottom - top)
    }

    private suspend fun recognizeBitmap(bitmap: Bitmap): String {
        val inputImage = InputImage.fromBitmap(bitmap, 0)
        return suspendCancellableCoroutine { continuation ->
            recognizer.process(inputImage)
                .addOnSuccessListener { visionText ->
                    if (continuation.isActive) {
                        continuation.resume(visionText.text)
                    }
                }
                .addOnFailureListener { error ->
                    if (continuation.isActive) {
                        continuation.resumeWithException(error)
                    }
                }
        }
    }

    private fun extractStage(topHud: String): String {
        val match = Regex("\\b([1-8]-[1-7])\\b").find(topHud)
        return match?.groupValues?.get(1) ?: "Không rõ"
    }

    private fun extractHp(topHud: String, board: String): String {
        val combined = "$topHud $board"
        val explicit = Regex("(?:HP|Máu|Mau)\\s*[:=]?\\s*(\\d{1,3})", RegexOption.IGNORE_CASE)
            .find(combined)
        if (explicit != null) return explicit.groupValues[1]

        val candidates = Regex("\\b(\\d{1,3})\\b")
            .findAll(topHud)
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .filter { it in 1..100 }
            .toList()
        return candidates.lastOrNull()?.toString() ?: "Không rõ"
    }

    private fun extractGold(shopText: String, topHud: String): String {
        val explicit = Regex("(?:Gold|Vàng|Vang)\\s*[:=]?\\s*(\\d{1,3})", RegexOption.IGNORE_CASE)
            .find("$shopText $topHud")
        if (explicit != null) return explicit.groupValues[1]

        val candidates = Regex("\\b(\\d{1,3})\\b")
            .findAll(shopText)
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .filter { it in 0..150 }
            .toList()
        return candidates.firstOrNull()?.toString() ?: "Không rõ"
    }

    private fun extractLevel(shopText: String, topHud: String): String {
        val match = Regex("(?:Lv\\.?|Level|Cấp|Cap)\\s*(\\d{1,2})", RegexOption.IGNORE_CASE)
            .find("$shopText $topHud")
        return match?.groupValues?.get(1) ?: "Không rõ"
    }

    private fun extractOptionalTop4Target(topHud: String): String? {
        val match = Regex("(?:Top\\s*4|Mốc top 4)\\s*[:=]?\\s*([^|\\n]+)", RegexOption.IGNORE_CASE)
            .find(topHud)
        return match?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun extractOptionalAugments(boardText: String, topHud: String): List<AugmentEntry> {
        val match = Regex("(?:Augments?|Lõi nâng cấp)\\s*[:=]?\\s*([^\\n]+)", RegexOption.IGNORE_CASE)
            .find("$topHud\n$boardText") ?: return emptyList()

        return match.groupValues[1]
            .split(",", "|", ";")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { token ->
                val tierMatch = Regex("\\((Silver|Gold|Prismatic|Bạc|Vàng|Kim Cương)\\)", RegexOption.IGNORE_CASE)
                    .find(token)
                val tier = tierMatch?.groupValues?.get(1)
                val name = token.replace(Regex("\\([^)]*\\)"), "").trim()
                AugmentEntry(name = name, tier = tier)
            }
            .filter { it.name.isNotEmpty() }
    }

    private fun parseShopUnitNames(shopText: String): List<String> {
        val uiNoise = setOf(
            "đổi lại", "doi lai", "mua xp", "khóa", "khoa", "refresh", "lock",
            "hyperpop", "pháp sư", "phap su", "tốc kích", "toc kich", "true damage",
            "vệ sĩ", "ve si", "cổ điển", "co dien", "đồ tể", "do te", "rock", "encore",
            "đấu sĩ", "dau si", "hộ vệ", "ho ve", "cuồng nhiệt", "cuong nhiet", "xạ thủ"
        )
        return shopText.lines()
            .map { it.trim().replace(Regex("\\s+\\d+$"), "").trim() }
            .filter { line ->
                val lower = line.lowercase()
                line.length in 3..22 &&
                    line.any { it.isLetter() } &&
                    !line.contains("%") &&
                    !line.startsWith("Lv", ignoreCase = true) &&
                    !line.contains("XP", ignoreCase = true) &&
                    lower !in uiNoise
            }
            .distinct()
            .take(5)
    }

    private fun parseDetectedUnits(boardText: String, lockedUnits: Set<String>): List<UnitSnapshot> {
        val lockedLower = lockedUnits.map { it.trim().lowercase() }.toSet()
        return boardText.lines()
            .map { it.trim() }
            .filter { line -> line.length in 3..40 && line.any { it.isLetter() } }
            .mapNotNull { line ->
                val starMatch = Regex("([1-3])[*★]").find(line)
                val stars = starMatch?.groupValues?.get(1)?.toIntOrNull() ?: 1
                val itemsMatch = Regex("\\[([^\\]]+)\\]").find(line)
                val items = itemsMatch?.groupValues?.get(1)
                    ?.split(",")
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() }
                    ?: emptyList()
                val cleanName = line
                    .replace(Regex("\\[[^\\]]+\\]"), "")
                    .replace(Regex("[1-3][*★]"), "")
                    .trim()
                if (cleanName.length < 2) return@mapNotNull null
                UnitSnapshot(
                    name = cleanName,
                    stars = stars,
                    equippedItems = items,
                    isLocked = cleanName.lowercase() in lockedLower
                )
            }
            .distinctBy { it.name.lowercase() }
    }

    private fun cleanMultiline(raw: String): String {
        return raw.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" | ")
            .ifEmpty { "(Không phát hiện chữ)" }
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        runCatching { captureHandler.removeCallbacksAndMessages(null) }
        runCatching { virtualDisplay?.release() }
        runCatching {
            imageReader?.setOnImageAvailableListener(null, null)
            imageReader?.close()
        }
        runCatching { mediaProjection.unregisterCallback(projectionCallback) }
        runCatching { mediaProjection.stop() }
        runCatching { recognizer.close() }
        runCatching { captureThread.quitSafely() }
        virtualDisplay = null
        imageReader = null
    }
}
