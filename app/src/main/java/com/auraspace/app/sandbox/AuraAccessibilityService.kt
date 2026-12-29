package com.auraspace.app.sandbox

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.auraspace.app.model.UiNodeSummary
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlin.random.Random

/**
 * Universal zero-root accessibility controller allowing AuraSpace AI to observe
 * and operate any installed Android app (UI trees, dialogs, screenshots, and
 * natural human gestures with clickable-node fallbacks).
 */
class AuraAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isConnected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        if (!pkg.isNullOrBlank() && pkg != "com.android.systemui") {
            _activePackage.value = pkg
        }
    }

    override fun onInterrupt() {
        // Nothing to interrupt
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) {
            instance = null
        }
        _isConnected.value = false
    }

    fun getActivePackageName(): String =
        rootInActiveWindow?.packageName?.toString()?.takeIf { it.isNotBlank() }
            ?: _activePackage.value

    suspend fun captureScreenJpeg(quality: Int = 72): ByteArray? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val first = takeScreenshotOnce(quality)
        if (first != null) return first.first
        // If Android throttled rapid screenshots, pause briefly and retry once.
        if (first == null && lastScreenshotError == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
            delay(500L)
            return takeScreenshotOnce(quality)?.first
        }
        return null
    }

    @Volatile
    private var lastScreenshotError: Int = 0

    private suspend fun takeScreenshotOnce(quality: Int): Pair<ByteArray, Int>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return suspendCancellableCoroutine { cont ->
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        lastScreenshotError = 0
                        val buffer: HardwareBuffer = screenshot.hardwareBuffer
                        val bytes = try {
                            runCatching {
                                val wrapped = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                                    ?: return@runCatching null
                                val software = try {
                                    wrapped.copy(Bitmap.Config.ARGB_8888, false)
                                } finally {
                                    wrapped.recycle()
                                } ?: return@runCatching null
                                val scaled = if (software.width > 720) {
                                    val ratio = 720f / software.width
                                    Bitmap.createScaledBitmap(
                                        software,
                                        720,
                                        (software.height * ratio).toInt().coerceAtLeast(1),
                                        true
                                    ).also { if (it !== software) software.recycle() }
                                } else {
                                    software
                                }
                                try {
                                    _lastFrame.value = scaled.copy(Bitmap.Config.ARGB_8888, false)
                                    ByteArrayOutputStream().use { out ->
                                        scaled.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(30, 95), out)
                                        out.toByteArray()
                                    }
                                } finally {
                                    scaled.recycle()
                                }
                            }.getOrNull()
                        } finally {
                            buffer.close()
                        }
                        if (cont.isActive) cont.resume(bytes?.let { it to 0 })
                    }

                    override fun onFailure(errorCode: Int) {
                        lastScreenshotError = errorCode
                        if (cont.isActive) cont.resume(null)
                    }
                }
            )
        }
    }

    private fun getRealDisplaySize(): Pair<Int, Int> {
        val wm = getSystemService(WindowManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            val bounds = wm.currentWindowMetrics.bounds
            return bounds.width().coerceAtLeast(1) to bounds.height().coerceAtLeast(1)
        }
        val dm = DisplayMetrics()
        val display = getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
        if (display != null) {
            @Suppress("DEPRECATION")
            display.getRealMetrics(dm)
            if (dm.widthPixels > 0 && dm.heightPixels > 0) {
                return dm.widthPixels to dm.heightPixels
            }
        }
        return resources.displayMetrics.widthPixels.coerceAtLeast(1) to resources.displayMetrics.heightPixels.coerceAtLeast(1)
    }

    private fun getInteractiveRoots(): List<AccessibilityNodeInfo> {
        val interactiveRoots = runCatching {
            windows
                .filter {
                    it.isActive ||
                        it.isFocused ||
                        it.type == AccessibilityWindowInfo.TYPE_APPLICATION ||
                        it.type == AccessibilityWindowInfo.TYPE_SYSTEM
                }
                .sortedByDescending { if (it.isActive) 2 else if (it.isFocused) 1 else 0 }
                .mapNotNull { it.root }
        }.getOrDefault(emptyList())
        return interactiveRoots.ifEmpty { listOfNotNull(rootInActiveWindow) }
    }

    fun extractUiNodes(): List<UiNodeSummary> {
        val (defaultW, defaultH) = getRealDisplaySize()
        val collected = mutableListOf<UiNodeSummary>()
        val seenKeys = HashSet<String>()

        // Inspect interactive app & dialog windows so popups/sheets/permissions are always visible to AI.
        val roots = getInteractiveRoots()
        for (root in roots) {
            if (collected.size >= MAX_NODES) break
            val bounds = Rect()
            root.getBoundsInScreen(bounds)
            val screenW = defaultW.coerceAtLeast(bounds.width())
            val screenH = defaultH.coerceAtLeast(bounds.height())
            collectNodes(root, screenW, screenH, collected, seenKeys)
        }
        return collected
    }

    private fun collectNodes(
        node: AccessibilityNodeInfo?,
        screenW: Int,
        screenH: Int,
        out: MutableList<UiNodeSummary>,
        seenKeys: MutableSet<String>
    ) {
        if (node == null || out.size >= MAX_NODES) return
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (!rect.isEmpty && node.isVisibleToUser) {
            val resIdHint = node.viewIdResourceName?.substringAfterLast('/')?.take(24).orEmpty()
            val label = (node.text ?: node.contentDescription ?: resIdHint).toString().trim().take(80)
            if (node.isClickable || node.isEditable || node.isScrollable || label.isNotBlank()) {
                val cx = (rect.exactCenterX() / screenW * 1000f).toInt().coerceIn(0, 1000)
                val cy = (rect.exactCenterY() / screenH * 1000f).toInt().coerceIn(0, 1000)
                val kind = when {
                    node.isEditable -> "input"
                    node.isScrollable -> "scroll"
                    else -> node.className?.toString()?.substringAfterLast('.') ?: "View"
                }
                val finalLabel = label.ifBlank { kind }
                val dedupKey = "$kind:$finalLabel:${cx / 15},${cy / 15}"
                if (seenKeys.add(dedupKey)) {
                    out.add(
                        UiNodeSummary(
                            label = finalLabel,
                            kind = kind,
                            x = cx,
                            y = cy,
                            bounds = "${rect.left},${rect.top},${rect.right},${rect.bottom}"
                        )
                    )
                }
            }
        }
        for (i in 0 until node.childCount) {
            if (out.size >= MAX_NODES) break
            collectNodes(node.getChild(i), screenW, screenH, out, seenKeys)
        }
    }

    suspend fun performHumanTap(normX: Float, normY: Float, holdMs: Long = 65L): Boolean {
        val (width, height) = getRealDisplaySize()
        val px = ((normX.coerceIn(0f, 1000f) / 1000f) * width + Random.nextFloat() * 4f - 2f)
            .coerceIn(0f, (width - 1).coerceAtLeast(1).toFloat())
        val py = ((normY.coerceIn(0f, 1000f) / 1000f) * height + Random.nextFloat() * 4f - 2f)
            .coerceIn(0f, (height - 1).coerceAtLeast(1).toFloat())
        val path = Path().apply { moveTo(px, py) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, holdMs.coerceIn(45L, 2500L)))
            .build()
        val ok = dispatchGestureAsync(gesture)
        if (ok) return true

        // Fallback: invoke accessibility ACTION_CLICK across all interactive windows (dialogs, sheets, overlays).
        return clickNodeAtPoint(px.toInt(), py.toInt())
    }

    private fun clickNodeAtPoint(px: Int, py: Int): Boolean {
        for (root in getInteractiveRoots()) {
            val match = findSmallestMatchingNode(root, px, py) { it.isClickable && it.isVisibleToUser }
                ?: findSmallestMatchingNode(root, px, py) { it.isVisibleToUser }
            if (match != null) {
                if (performClickWalkingUp(match)) return true
            }
        }
        return false
    }

    private fun performClickWalkingUp(node: AccessibilityNodeInfo?): Boolean {
        var current = node
        repeat(5) {
            if (current == null) return false
            if (current.isClickable && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            current = current.parent
        }
        return false
    }

    private fun findSmallestMatchingNode(
        node: AccessibilityNodeInfo?,
        px: Int,
        py: Int,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (!rect.contains(px, py)) return null

        var best: AccessibilityNodeInfo? = if (predicate(node)) node else null
        var bestArea = if (best != null) rect.width().toLong() * rect.height().toLong() else Long.MAX_VALUE

        for (i in 0 until node.childCount) {
            val childMatch = findSmallestMatchingNode(node.getChild(i), px, py, predicate) ?: continue
            val cRect = Rect()
            childMatch.getBoundsInScreen(cRect)
            val area = cRect.width().toLong() * cRect.height().toLong()
            if (area in 1 until bestArea) {
                best = childMatch
                bestArea = area
            }
        }
        return best
    }

    suspend fun performHumanSwipe(
        normX1: Float,
        normY1: Float,
        normX2: Float,
        normY2: Float,
        durationMs: Long = 380L
    ): Boolean {
        val (width, height) = getRealDisplaySize()
        val x1 = ((normX1.coerceIn(0f, 1000f) / 1000f) * width).coerceIn(1f, (width - 1).coerceAtLeast(2).toFloat())
        val y1 = ((normY1.coerceIn(0f, 1000f) / 1000f) * height).coerceIn(1f, (height - 1).coerceAtLeast(2).toFloat())
        val x2 = ((normX2.coerceIn(0f, 1000f) / 1000f) * width).coerceIn(1f, (width - 1).coerceAtLeast(2).toFloat())
        val y2 = ((normY2.coerceIn(0f, 1000f) / 1000f) * height).coerceIn(1f, (height - 1).coerceAtLeast(2).toFloat())
        val ctrlX = ((x1 + x2) / 2f + Random.nextFloat() * 32f - 16f).coerceIn(1f, (width - 1).coerceAtLeast(2).toFloat())
        val ctrlY = ((y1 + y2) / 2f + Random.nextFloat() * 32f - 16f).coerceIn(1f, (height - 1).coerceAtLeast(2).toFloat())

        val path = Path().apply {
            moveTo(x1, y1)
            quadTo(ctrlX, ctrlY, x2, y2)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(100L, 3000L)))
            .build()
        if (dispatchGestureAsync(gesture)) return true

        // Fallback for protected lists or apps blocking synthetic touch drags.
        val scrollForward = (y2 < y1) || (x2 < x1 && kotlin.math.abs(x2 - x1) > kotlin.math.abs(y2 - y1))
        return scrollNodeFallback(scrollForward)
    }

    private fun scrollNodeFallback(forward: Boolean): Boolean {
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        for (root in getInteractiveRoots()) {
            val scrollable = findFirstScrollable(root)
            if (scrollable != null && scrollable.performAction(action)) return true
        }
        return false
    }

    private fun findFirstScrollable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isScrollable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val found = findFirstScrollable(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    suspend fun performFling(
        normX1: Float,
        normY1: Float,
        normX2: Float,
        normY2: Float
    ): Boolean = performHumanSwipe(normX1, normY1, normX2, normY2, durationMs = 135L)

    suspend fun performLongPressDrag(
        normX1: Float,
        normY1: Float,
        normX2: Float,
        normY2: Float,
        holdMs: Long = 520L,
        dragDurationMs: Long = 450L
    ): Boolean {
        val (width, height) = getRealDisplaySize()
        val x1 = ((normX1.coerceIn(0f, 1000f) / 1000f) * width).coerceIn(1f, (width - 1).coerceAtLeast(2).toFloat())
        val y1 = ((normY1.coerceIn(0f, 1000f) / 1000f) * height).coerceIn(1f, (height - 1).coerceAtLeast(2).toFloat())
        val x2 = ((normX2.coerceIn(0f, 1000f) / 1000f) * width).coerceIn(1f, (width - 1).coerceAtLeast(2).toFloat())
        val y2 = ((normY2.coerceIn(0f, 1000f) / 1000f) * height).coerceIn(1f, (height - 1).coerceAtLeast(2).toFloat())
        val holdPath = Path().apply { moveTo(x1, y1) }
        val dragPath = Path().apply {
            moveTo(x1, y1)
            quadTo(
                ((x1 + x2) / 2f + Random.nextFloat() * 20f - 10f).coerceIn(1f, (width - 1).coerceAtLeast(2).toFloat()),
                ((y1 + y2) / 2f + Random.nextFloat() * 20f - 10f).coerceIn(1f, (height - 1).coerceAtLeast(2).toFloat()),
                x2,
                y2
            )
        }
        val clampedHold = holdMs.coerceIn(380L, 1500L)
        val clampedDrag = dragDurationMs.coerceIn(180L, 2000L)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val holdStroke = GestureDescription.StrokeDescription(holdPath, 0L, clampedHold, true)
            val dragStroke = holdStroke.continueStroke(dragPath, 0L, clampedDrag, false)
            val ok = dispatchGestureAsync(GestureDescription.Builder().addStroke(holdStroke).build())
            if (ok) dispatchGestureAsync(GestureDescription.Builder().addStroke(dragStroke).build()) else false
        } else {
            performHumanSwipe(normX1, normY1, normX2, normY2, clampedDrag)
        }
    }

    suspend fun performPinch(
        centerNormX: Float,
        centerNormY: Float,
        pinchOut: Boolean,
        durationMs: Long = 380L
    ): Boolean {
        val (width, height) = getRealDisplaySize()
        val cx = (centerNormX.coerceIn(0f, 1000f) / 1000f) * width
        val cy = (centerNormY.coerceIn(0f, 1000f) / 1000f) * height
        val startOffset = if (pinchOut) width * 0.08f else width * 0.28f
        val endOffset = if (pinchOut) width * 0.30f else width * 0.06f

        val p1 = Path().apply {
            moveTo((cx - startOffset).coerceAtLeast(10f), cy)
            lineTo((cx - endOffset).coerceAtLeast(10f), cy)
        }
        val p2 = Path().apply {
            moveTo((cx + startOffset).coerceAtMost((width - 10).coerceAtLeast(11).toFloat()), cy)
            lineTo((cx + endOffset).coerceAtMost((width - 10).coerceAtLeast(11).toFloat()), cy)
        }
        val dur = durationMs.coerceIn(180L, 1800L)
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p1, 0L, dur))
            .addStroke(GestureDescription.StrokeDescription(p2, 0L, dur))
            .build()
        return dispatchGestureAsync(gesture)
    }

    suspend fun typeTextAt(normX: Float, normY: Float, text: String): Boolean {
        val (width, height) = getRealDisplaySize()
        val px = ((normX.coerceIn(0f, 1000f) / 1000f) * width).toInt()
        val py = ((normY.coerceIn(0f, 1000f) / 1000f) * height).toInt()

        // Try directly targeting an editable node across all interactive windows (dialogs, sheets, overlays).
        for (root in getInteractiveRoots()) {
            val directTarget = findSmallestMatchingNode(root, px, py) { it.isEditable && it.isVisibleToUser }
            if (directTarget != null) {
                directTarget.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                if (setTextOnNode(directTarget, text)) return true
            }
        }

        // Otherwise tap the coordinate, wait briefly for focus/keyboard, then set text on focused input.
        performHumanTap(normX, normY)
        delay(240L)
        val roots = getInteractiveRoots()
        for (root in roots) {
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null && focused.isEditable && setTextOnNode(focused, text)) {
                return true
            }
        }
        for (root in roots) {
            val editable = findSmallestMatchingNode(root, px, py) { it.isEditable && it.isVisibleToUser }
                ?: findFirstEditable(root)
                ?: continue
            editable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            editable.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            if (setTextOnNode(editable, text)) return true
        }
        return false
    }

    private fun setTextOnNode(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val found = findFirstEditable(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    fun pressBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun pressHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    fun pressRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)

    fun openNotifications(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)

    private suspend fun dispatchGestureAsync(gesture: GestureDescription): Boolean =
        suspendCancellableCoroutine { cont ->
            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null
            )
            if (!dispatched && cont.isActive) cont.resume(false)
        }

    companion object {
        private const val MAX_NODES = 65

        @Volatile
        var instance: AuraAccessibilityService? = null
            private set

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _activePackage = MutableStateFlow("")
        val activePackage: StateFlow<String> = _activePackage.asStateFlow()

        private val _lastFrame = MutableStateFlow<Bitmap?>(null)
        val lastFrame: StateFlow<Bitmap?> = _lastFrame.asStateFlow()
    }
}
