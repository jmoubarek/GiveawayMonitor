package com.example.giveawaymonitor

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

class GiveawayAccessibilityService : AccessibilityService() {

    companion object {
        const val SCAN_INTERVAL_MS = 3000L
        const val POST_TAP_WAIT_MS = 1200L
        const val POST_ENTER_COOLDOWN_MS = 5000L
        const val TEN_MINUTES_MS = 10L * 60L * 1000L

        @Volatile
        var instance: GiveawayAccessibilityService? = null
    }

    private val handler = Handler(Looper.getMainLooper())
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    @Volatile
    private var isProcessingFrame = false

    private val scanRunnable = object : Runnable {
        override fun run() {
            if (!MonitorState.isMonitoring) return

            // Ignore screenshots while user is looking at Giveaway Monitor itself.
            val activePkg = rootInActiveWindow?.packageName?.toString()
            if (activePkg == packageName) {
                handler.postDelayed(this, SCAN_INTERVAL_MS)
                return
            }

            // Check 10-minute inactivity timer before scanning.
            val elapsedSinceGiveaway = System.currentTimeMillis() - MonitorState.lastGiveawaySeenMs
            if (elapsedSinceGiveaway >= TEN_MINUTES_MS) {
                MonitorState.addLog("No giveaway for 10 min -> scrolling down")
                performScrollDown(manualTest = false)
                MonitorState.lastGiveawaySeenMs = System.currentTimeMillis()
                handler.postDelayed(this, SCAN_INTERVAL_MS)
                return
            }

            if (!isProcessingFrame) {
                captureAndAnalyzeScreen()
            }

            handler.postDelayed(this, SCAN_INTERVAL_MS)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        MonitorState.isServiceConnected = true
        MonitorState.addLog("Accessibility service connected")

        val prefs = getSharedPreferences(MonitorState.PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(MonitorState.KEY_MONITORING_ENABLED, true)) {
            startMonitoring()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Screen monitoring runs on a controlled timer via takeScreenshot().
    }

    override fun onInterrupt() {
        MonitorState.addLog("Service interrupted")
    }

    override fun onDestroy() {
        super.onDestroy()
        stopMonitoring()
        MonitorState.isServiceConnected = false
        instance = null
    }

    fun startMonitoring() {
        if (MonitorState.isMonitoring) return
        MonitorState.isMonitoring = true
        MonitorState.lastGiveawaySeenMs = System.currentTimeMillis()
        MonitorState.addLog("Started monitoring")
        handler.removeCallbacks(scanRunnable)
        handler.post(scanRunnable)
    }

    fun stopMonitoring() {
        MonitorState.isMonitoring = false
        handler.removeCallbacks(scanRunnable)
        MonitorState.addLog("Stopped monitoring")
    }

    private fun captureAndAnalyzeScreen() {
        isProcessingFrame = true
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    val bitmap = try {
                        val hwBuffer = screenshot.hardwareBuffer
                        val colorSpace = screenshot.colorSpace
                        val wrapped = Bitmap.wrapHardwareBuffer(hwBuffer, colorSpace)
                        val softCopy = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                        hwBuffer.close()
                        softCopy
                    } catch (e: Exception) {
                        MonitorState.addLog("Screenshot error: ${e.message}")
                        null
                    }

                    if (bitmap == null) {
                        isProcessingFrame = false
                        return
                    }

                    analyzeUpperRightForGiveaway(bitmap)
                }

                override fun onFailure(errorCode: Int) {
                    isProcessingFrame = false
                }
            }
        )
    }

    private fun analyzeUpperRightForGiveaway(fullBitmap: Bitmap) {
        val width = fullBitmap.width
        val height = fullBitmap.height

        // Upper-right region: X from 52% to 100%, Y from 0% to 35%
        val cropLeft = (width * 0.52f).toInt().coerceIn(0, width - 1)
        val cropTop = 0
        val cropWidth = (width - cropLeft).coerceAtLeast(1)
        val cropHeight = (height * 0.35f).toInt().coerceIn(1, height)

        val cropped = Bitmap.createBitmap(fullBitmap, cropLeft, cropTop, cropWidth, cropHeight)
        val image = InputImage.fromBitmap(cropped, 0)

        recognizer.process(image)
            .addOnSuccessListener { visionText ->
                val match = findGiveawayMatch(visionText)
                if (match == null) {
                    if (!cropped.isRecycled && cropped !== fullBitmap) cropped.recycle()
                    scanUpperMiddleForEnterPhrase(fullBitmap, requirePhrase = true)
                    return@addOnSuccessListener
                }

                val (matchedText, box) = match

                if (!isShadedArea(cropped, box)) {
                    if (!cropped.isRecycled && cropped !== fullBitmap) cropped.recycle()
                    scanUpperMiddleForEnterPhrase(fullBitmap, requirePhrase = true)
                    return@addOnSuccessListener
                }

                // Giveaway IS present on screen: reset the 10-minute inactivity timer.
                MonitorState.lastGiveawaySeenMs = System.currentTimeMillis()

                val hasCheckmark = hasCheckmarkText(matchedText, visionText, box) ||
                    hasWhiteCheckmarkInBox(cropped, box) ||
                    hasGreenCheckmarkNextToBox(cropped, box)

                if (hasCheckmark) {
                    MonitorState.addLog("Giveaway checked (checkmark present) -> doing nothing")
                    if (!cropped.isRecycled && cropped !== fullBitmap) cropped.recycle()
                    scanUpperMiddleForEnterPhrase(fullBitmap, requirePhrase = true)
                    return@addOnSuccessListener
                }

                val tapX = cropLeft + box.exactCenterX()
                val tapY = cropTop + box.exactCenterY()
                MonitorState.addLog("Giveaway unchecked -> tapping at (${tapX.toInt()}, ${tapY.toInt()})")

                cleanupBitmaps(cropped, fullBitmap)
                performTap(tapX, tapY)

                handler.postDelayed({
                    if (MonitorState.isMonitoring) {
                        captureAndTapEnter()
                    } else {
                        isProcessingFrame = false
                    }
                }, POST_TAP_WAIT_MS)
            }
            .addOnFailureListener {
                if (!cropped.isRecycled && cropped !== fullBitmap) cropped.recycle()
                scanUpperMiddleForEnterPhrase(fullBitmap, requirePhrase = true)
            }
    }

    private fun scanUpperMiddleForEnterPhrase(fullBitmap: Bitmap, requirePhrase: Boolean) {
        val width = fullBitmap.width
        val height = fullBitmap.height

        val cropLeft = (width * 0.08f).toInt().coerceIn(0, width - 1)
        val cropTop = (height * 0.14f).toInt().coerceIn(0, height - 1)
        val cropWidth = (width * 0.84f).toInt().coerceIn(1, width - cropLeft)
        val cropHeight = (height * 0.48f).toInt().coerceIn(1, height - cropTop)

        val cropped = Bitmap.createBitmap(fullBitmap, cropLeft, cropTop, cropWidth, cropHeight)
        val image = InputImage.fromBitmap(cropped, 0)

        recognizer.process(image)
            .addOnSuccessListener { visionText ->
                val enterBox = findEnterWordBox(visionText, requirePhrase = requirePhrase)
                if (enterBox != null) {
                    val tapX = cropLeft + enterBox.exactCenterX()
                    val tapY = cropTop + enterBox.exactCenterY()
                    MonitorState.lastGiveawaySeenMs = System.currentTimeMillis()
                    MonitorState.addLog(
                        if (requirePhrase) {
                            "Found 'enter the giveaway' -> tapping 'enter' at (${tapX.toInt()}, ${tapY.toInt()})"
                        } else {
                            "Tapping 'enter' at (${tapX.toInt()}, ${tapY.toInt()})"
                        }
                    )
                    performTap(tapX, tapY)
                    cleanupBitmaps(cropped, fullBitmap)
                    handler.postDelayed({ isProcessingFrame = false }, POST_ENTER_COOLDOWN_MS)
                } else {
                    if (!requirePhrase) {
                        MonitorState.addLog("'enter' button not found after tapping giveaway")
                    }
                    cleanupBitmaps(cropped, fullBitmap)
                    isProcessingFrame = false
                }
            }
            .addOnFailureListener {
                cleanupBitmaps(cropped, fullBitmap)
                isProcessingFrame = false
            }
    }

    private fun captureAndTapEnter() {
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    val bitmap = try {
                        val hwBuffer = screenshot.hardwareBuffer
                        val colorSpace = screenshot.colorSpace
                        val wrapped = Bitmap.wrapHardwareBuffer(hwBuffer, colorSpace)
                        val softCopy = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                        hwBuffer.close()
                        softCopy
                    } catch (e: Exception) {
                        null
                    }

                    if (bitmap == null) {
                        isProcessingFrame = false
                        return
                    }

                    scanUpperMiddleForEnterPhrase(bitmap, requirePhrase = false)
                }

                override fun onFailure(errorCode: Int) {
                    isProcessingFrame = false
                }
            }
        )
    }

    private fun findGiveawayMatch(visionText: Text): Pair<String, Rect>? {
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val lowerLine = line.text.lowercase(Locale.US)
                if (!lowerLine.contains("giveaway")) continue

                for (element in line.elements) {
                    val elText = element.text.lowercase(Locale.US)
                    val box = element.boundingBox
                    if (elText.contains("giveaway") && box != null) {
                        return Pair(line.text, box)
                    }
                }

                val lineBox = line.boundingBox
                if (lineBox != null) {
                    return Pair(line.text, lineBox)
                }
            }
        }
        return null
    }

    private fun findEnterWordBox(visionText: Text, requirePhrase: Boolean): Rect? {
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val lowerLine = line.text.lowercase(Locale.US).replace(Regex("\\s+"), " ").trim()
                if (lowerLine.contains("how to enter")) continue

                val matches = if (requirePhrase) {
                    lowerLine.contains("enter the giveaway") || lowerLine.contains("enter giveaway")
                } else {
                    lowerLine.contains("enter")
                }
                if (!matches) continue

                for (element in line.elements) {
                    val elLower = element.text.lowercase(Locale.US).trim()
                    val box = element.boundingBox
                    if (elLower.contains("enter") && box != null) {
                        return box
                    }
                }

                val lineBox = line.boundingBox
                if (lineBox != null) {
                    return lineBox
                }
            }
        }
        return null
    }

    private fun hasCheckmarkText(matchedLine: String, visionText: Text, giveawayBox: Rect): Boolean {
        val checkChars = listOf('✓', '✔', '☑', '✅')
        if (checkChars.any { matchedLine.contains(it) }) return true

        val padX = giveawayBox.width()
        val padY = giveawayBox.height() * 3
        val searchArea = Rect(
            giveawayBox.left - padX,
            giveawayBox.top - padY,
            giveawayBox.right + padX,
            giveawayBox.bottom + padY
        )

        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val box = line.boundingBox ?: continue
                if (Rect.intersects(searchArea, box)) {
                    if (checkChars.any { line.text.contains(it) }) {
                        return true
                    }
                }
            }
        }
        return false
    }

    private fun isShadedArea(bitmap: Bitmap, box: Rect): Boolean {
        val padX = max(12, (box.width() * 0.25f).toInt())
        val padY = max(10, (box.height() * 0.45f).toInt())

        val left = (box.left - padX).coerceIn(0, bitmap.width - 1)
        val right = (box.right + padX).coerceIn(left + 1, bitmap.width)
        val top = (box.top - padY).coerceIn(0, bitmap.height - 1)
        val bottom = (box.bottom + padY).coerceIn(top + 1, bitmap.height)

        var lumSum = 0.0
        var shadedCount = 0
        var total = 0

        val stepX = max(1, (right - left) / 16)
        val stepY = max(1, (bottom - top) / 12)

        var y = top
        while (y < bottom) {
            var x = left
            while (x < right) {
                val pixel = bitmap.getPixel(x, y)
                val lum = 0.299 * Color.red(pixel) + 0.587 * Color.green(pixel) + 0.114 * Color.blue(pixel)
                lumSum += lum
                if (lum < 215.0) shadedCount++
                total++
                x += stepX
            }
            y += stepY
        }

        if (total == 0) return false
        val avgLum = lumSum / total
        val shadedRatio = shadedCount.toDouble() / total
        return avgLum < 205.0 && shadedRatio >= 0.45
    }

    /**
     * Detects a single connected crisp white checkmark (✓) below-left of "Giveaway" inside
     * the shaded card. Uses 8-connected component analysis so the white gift box icon, digits,
     * and bright background card glare below the overlay are never merged into a fake V-shape.
     */
    private fun hasWhiteCheckmarkInBox(bitmap: Bitmap, box: Rect): Boolean {
        val gw = max(1, box.width())
        val gh = max(1, box.height())

        val left = (box.left - (gw * 0.18f).toInt()).coerceIn(0, bitmap.width - 1)
        val right = (box.left + (gw * 0.36f).toInt()).coerceIn(left + 1, bitmap.width)
        val top = (box.bottom + (gh * 0.35f).toInt()).coerceIn(0, bitmap.height - 1)
        val bottom = (box.bottom + (gh * 2.15f).toInt()).coerceIn(top + 1, bitmap.height)

        val w = right - left
        val h = bottom - top
        if (w < 10 || h < 8) return false

        val totalPixels = w * h
        val bright = BooleanArray(totalPixels)
        for (y in 0 until h) {
            val rowOffset = y * w
            for (x in 0 until w) {
                val p = bitmap.getPixel(left + x, top + y)
                val lum = 0.299 * Color.red(p) + 0.587 * Color.green(p) + 0.114 * Color.blue(p)
                bright[rowOffset + x] = lum >= 185.0
            }
        }

        val visited = BooleanArray(totalPixels)
        val queue = IntArray(totalPixels)
        val compPixels = IntArray(totalPixels)

        for (y0 in 0 until h) {
            for (x0 in 0 until w) {
                val startIdx = y0 * w + x0
                if (!bright[startIdx] || visited[startIdx]) continue

                var head = 0
                var tail = 0
                queue[tail++] = startIdx
                visited[startIdx] = true

                var minX = x0
                var maxX = x0
                var minY = y0
                var maxY = y0

                while (head < tail) {
                    val idx = queue[head++]
                    compPixels[head - 1] = idx
                    val cy = idx / w
                    val cx = idx % w

                    if (cx < minX) minX = cx
                    if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy
                    if (cy > maxY) maxY = cy

                    for (dy in -1..1) {
                        val ny = cy + dy
                        if (ny < 0 || ny >= h) continue
                        val nRow = ny * w
                        for (dx in -1..1) {
                            if (dy == 0 && dx == 0) continue
                            val nx = cx + dx
                            if (nx < 0 || nx >= w) continue
                            val nIdx = nRow + nx
                            if (bright[nIdx] && !visited[nIdx]) {
                                visited[nIdx] = true
                                queue[tail++] = nIdx
                            }
                        }
                    }
                }

                val count = tail
                if (count < 18) continue

                val cw = maxX - minX + 1
                val ch = maxY - minY + 1
                if (cw < 10 || ch < 8) continue

                val aspect = cw.toFloat() / ch.toFloat()
                if (aspect < 0.85f || aspect > 2.1f) continue

                val density = count.toFloat() / (cw * ch).toFloat()
                if (density < 0.08f || density > 0.38f) continue

                var topLeft = 0
                var topRight = 0
                var botLeft = 0
                var botRight = 0
                var vertexFound = false

                var topRowXSum = 0f
                var topRowCount = 0
                var botMinX = 1f
                var botMaxX = 0f
                var botRowCount = 0

                val denomX = max(1, cw - 1).toFloat()
                val denomY = max(1, ch - 1).toFloat()

                for (i in 0 until count) {
                    val idx = compPixels[i]
                    val py = idx / w
                    val px = idx % w

                    val nx = (px - minX).toFloat() / denomX
                    val ny = (py - minY).toFloat() / denomY

                    if (nx < 0.45f && ny < 0.35f) topLeft++
                    if (nx > 0.65f && ny < 0.35f) topRight++
                    if (nx < 0.45f && ny > 0.55f) botLeft++
                    if (nx > 0.65f && ny > 0.65f) botRight++
                    if (nx in 0.18f..0.55f && ny >= 0.78f) vertexFound = true

                    if (ny <= 0.30f) {
                        topRowXSum += nx
                        topRowCount++
                    }
                    if (ny >= 0.85f) {
                        if (nx < botMinX) botMinX = nx
                        if (nx > botMaxX) botMaxX = nx
                        botRowCount++
                    }
                }

                val topLeftRatio = topLeft.toFloat() / count
                val topRightRatio = topRight.toFloat() / count
                val botLeftRatio = botLeft.toFloat() / count
                val botRightRatio = botRight.toFloat() / count

                val topMeanX = if (topRowCount > 0) topRowXSum / topRowCount else 0f
                val botSpan = if (botRowCount > 0) (botMaxX - botMinX) else 1f

                if (vertexFound &&
                    topLeftRatio <= 0.10f &&
                    botRightRatio <= 0.10f &&
                    topRightRatio >= 0.12f &&
                    botLeftRatio >= 0.18f &&
                    topMeanX >= 0.68f &&
                    botSpan <= 0.45f
                ) {
                    return true
                }
            }
        }
        return false
    }

    private fun hasGreenCheckmarkNextToBox(bitmap: Bitmap, box: Rect): Boolean {
        val w = box.width()
        val h = box.height()
        val padSide = max(24, (h * 1.4f).toInt())
        val padVert = max(18, (h * 0.9f).toInt())

        val candidateRegions = listOf(
            Rect(box.right - (w * 0.15f).toInt(), box.top - padVert, box.right + padSide, box.bottom + padVert / 2),
            Rect(box.left - padSide, box.top - padVert, box.left + (w * 0.15f).toInt(), box.bottom + padVert / 2)
        )

        val hsv = FloatArray(3)
        for (region in candidateRegions) {
            val left = region.left.coerceIn(0, bitmap.width - 1)
            val right = region.right.coerceIn(left + 1, bitmap.width)
            val top = region.top.coerceIn(0, bitmap.height - 1)
            val bottom = region.bottom.coerceIn(top + 1, bitmap.height)

            var greenBadgePixels = 0
            var total = 0

            val step = max(1, min(right - left, bottom - top) / 14)
            var y = top
            while (y < bottom) {
                var x = left
                while (x < right) {
                    val p = bitmap.getPixel(x, y)
                    Color.colorToHSV(p, hsv)
                    if (hsv[0] in 85f..165f && hsv[1] > 0.35f && hsv[2] > 0.35f) {
                        greenBadgePixels++
                    }
                    total++
                    x += step
                }
                y += step
            }

            if (total > 0 && greenBadgePixels.toDouble() / total >= 0.08) {
                return true
            }
        }
        return false
    }

    private fun performTap(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 60L))
            .build()
        dispatchGesture(gesture, null, null)
    }

    fun performScrollDown(manualTest: Boolean) {
        val dm = resources.displayMetrics
        val centerX = dm.widthPixels * 0.5f
        val startY = dm.heightPixels * 0.75f
        val endY = dm.heightPixels * 0.25f

        val path = Path().apply {
            moveTo(centerX, startY)
            lineTo(centerX, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 400L))
            .build()

        val dispatched = dispatchGesture(gesture, null, null)
        if (manualTest) {
            MonitorState.addLog(if (dispatched) "Manual scroll test triggered" else "Scroll test failed")
        }
    }

    private fun cleanupBitmaps(cropped: Bitmap, full: Bitmap) {
        if (!cropped.isRecycled && cropped !== full) cropped.recycle()
        if (!full.isRecycled) full.recycle()
    }
}
