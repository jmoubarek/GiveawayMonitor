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
                    // No "giveaway" box in upper-right -> still check upper-middle for "enter the giveaway".
                    if (!cropped.isRecycled && cropped !== fullBitmap) cropped.recycle()
                    scanUpperMiddleForEnterPhrase(fullBitmap, requirePhrase = true)
                    return@addOnSuccessListener
                }

                val (matchedText, box) = match

                // Check that the text sits inside a shaded box (dark/gray semi-transparent card).
                if (!isShadedArea(cropped, box)) {
                    if (!cropped.isRecycled && cropped !== fullBitmap) cropped.recycle()
                    scanUpperMiddleForEnterPhrase(fullBitmap, requirePhrase = true)
                    return@addOnSuccessListener
                }

                // Giveaway IS present on screen: reset the 10-minute inactivity timer.
                MonitorState.lastGiveawaySeenMs = System.currentTimeMillis()

                // Check for a checkmark inside/next to the shaded Giveaway box:
                // 1) White V-shaped checkmark below-left of "Giveaway" (matching Whatnot badge)
                // 2) OCR checkmark character nearby
                // 3) Green badge checkmark fallback
                val hasCheckmark = hasCheckmarkText(matchedText, visionText, box) ||
                    hasWhiteCheckmarkInBox(cropped, box) ||
                    hasGreenCheckmarkNextToBox(cropped, box)

                if (hasCheckmark) {
                    MonitorState.addLog("Giveaway checked (checkmark present) -> doing nothing")
                    if (!cropped.isRecycled && cropped !== fullBitmap) cropped.recycle()
                    // Still honor standalone "enter the giveaway" prompt if visible across upper-middle.
                    scanUpperMiddleForEnterPhrase(fullBitmap, requirePhrase = true)
                    return@addOnSuccessListener
                }

                // No checkmark -> tap the word "giveaway", then wait and tap "enter".
                val tapX = cropLeft + box.exactCenterX()
                val tapY = cropTop + box.exactCenterY()
                MonitorState.addLog("Giveaway unchecked -> tapping at (${tapX.toInt()},${tapY.toInt()})")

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

    /**
     * Scans across the middle and closer to the top of the screen for "enter the giveaway"
     * (when requirePhrase=true) or any valid "enter" button (when requirePhrase=false, after
     * tapping the unchecked Giveaway box). Always skips "how to enter".
     */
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
                            "Found 'enter the giveaway' -> tapping 'enter' at (${tapX.toInt()},${tapY.toInt()})"
                        } else {
                            "Tapping 'enter' at (${tapX.toInt()},${tapY.toInt()})"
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

