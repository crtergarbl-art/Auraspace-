package com.auraspace.app.sandbox

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.auraspace.app.model.UiNodeSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URI
import kotlin.coroutines.resume
import kotlin.random.Random

class WebSandboxManager(appContext: Context) {

    private val contextWrapper = MutableContextWrapper(appContext.applicationContext)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var webView: WebView? = null

    private val _currentUrl = MutableStateFlow("")
    val currentUrl: StateFlow<String> = _currentUrl.asStateFlow()

    private val _pageTitle = MutableStateFlow("")
    val pageTitle: StateFlow<String> = _pageTitle.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _loadProgress = MutableStateFlow(0)
    val loadProgress: StateFlow<Int> = _loadProgress.asStateFlow()

    private val _canGoBack = MutableStateFlow(false)
    val canGoBack: StateFlow<Boolean> = _canGoBack.asStateFlow()

    private val _canGoForward = MutableStateFlow(false)
    val canGoForward: StateFlow<Boolean> = _canGoForward.asStateFlow()

    private val _lastFrame = MutableStateFlow<Bitmap?>(null)
    val lastFrame: StateFlow<Bitmap?> = _lastFrame.asStateFlow()

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    fun obtainWebView(hostContext: Context? = null): WebView {
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "obtainWebView must be called on the main thread"
        }
        hostContext?.let { contextWrapper.baseContext = it }
        webView?.let { return it }

        return WebView(contextWrapper).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.setSupportZoom(true)
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.userAgentString = settings.userAgentString.replace("; wv", "")

            runCatching {
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            }

            setOnTouchListener { v, event ->
                if (event.action == MotionEvent.ACTION_DOWN || event.action == MotionEvent.ACTION_UP) {
                    if (!v.hasFocus()) v.requestFocus(View.FOCUS_DOWN)
                }
                false
            }

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val scheme = request?.url?.scheme?.lowercase()
                    return scheme != "http" && scheme != "https"
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    _isLoading.value = true
                    url?.let { _currentUrl.value = it }
                    updateNavState(view)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    _isLoading.value = false
                    _loadProgress.value = 100
                    url?.let { _currentUrl.value = it }
                    view?.title?.let { _pageTitle.value = it }
                    updateNavState(view)
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onReceivedTitle(view: WebView?, title: String?) {
                    if (!title.isNullOrBlank()) _pageTitle.value = title
                }

                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    _loadProgress.value = newProgress
                    updateNavState(view)
                }
            }

            layoutParams = ViewGroup.LayoutParams(OFFSCREEN_WIDTH, OFFSCREEN_HEIGHT)
        }.also { webView = it }
    }

    private fun updateNavState(view: WebView?) {
        _canGoBack.value = view?.canGoBack() == true
        _canGoForward.value = view?.canGoForward() == true
    }

    fun loadUrlNow(rawUrl: String): Boolean {
        val normalized = normalizeHttpUrl(rawUrl) ?: return false
        mainHandler.post {
            val view = obtainWebView()
            view.loadUrl(normalized)
            _currentUrl.value = normalized
            updateNavState(view)
        }
        return true
    }

    fun navigateBack() {
        mainHandler.post {
            webView?.let {
                if (it.canGoBack()) it.goBack()
                updateNavState(it)
            }
        }
    }

    fun navigateForward() {
        mainHandler.post {
            webView?.let {
                if (it.canGoForward()) it.goForward()
                updateNavState(it)
            }
        }
    }

    fun reload() {
        mainHandler.post {
            webView?.reload()
        }
    }

    fun detachFromHost(appContext: Context) {
        val action: () -> Unit = {
            webView?.let { view ->
                (view.parent as? ViewGroup)?.removeView(view)
                contextWrapper.baseContext = appContext.applicationContext
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }

    fun destroy() {
        val action: () -> Unit = {
            val view = webView
            webView = null
            if (view != null) {
                (view.parent as? ViewGroup)?.removeView(view)
                runCatching {
                    view.stopLoading()
                    view.loadUrl("about:blank")
                    view.clearHistory()
                    view.removeAllViews()
                    view.destroy()
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }

    suspend fun loadUrl(rawUrl: String) {
        val normalized = normalizeHttpUrl(rawUrl) ?: return
        withContext(Dispatchers.Main) {
            val view = obtainWebView()
            if (view.url != normalized) {
                view.loadUrl(normalized)
            }
            _currentUrl.value = normalized
            updateNavState(view)
        }
        delay(1200L)
    }

    suspend fun captureScreenJpeg(quality: Int = 72): ByteArray? = withContext(Dispatchers.Main) {
        val view = obtainWebView()
        ensureMeasured(view)
        val width = view.width.coerceAtLeast(360)
        val height = view.height.coerceAtLeast(640)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        view.draw(canvas)

        val scaled = if (width > 720) {
            val ratio = 720f / width
            Bitmap.createScaledBitmap(bitmap, 720, (height * ratio).toInt().coerceAtLeast(1), true)
                .also { if (it !== bitmap) bitmap.recycle() }
        } else {
            bitmap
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
    }

    suspend fun extractDomNodes(): List<UiNodeSummary> = withContext(Dispatchers.Main) {
        val view = obtainWebView()
        ensureMeasured(view)
        val script = """
            (function() {
              const els = document.querySelectorAll('a, button, input, textarea, select, [role="button"]');
              const vw = Math.max(window.innerWidth, 1);
              const vh = Math.max(window.innerHeight, 1);
              const out = [];
              for (const el of els) {
                const r = el.getBoundingClientRect();
                if (r.width < 6 || r.height < 6) continue;
                if (r.bottom < 0 || r.right < 0 || r.top > vh || r.left > vw) continue;
                const style = window.getComputedStyle(el);
                if (style.visibility === 'hidden' || style.display === 'none' || parseFloat(style.opacity) === 0) continue;
                const rawLabel = (el.innerText || el.value || el.getAttribute('aria-label') || el.getAttribute('placeholder') || el.getAttribute('name') || el.tagName).trim().replace(/\s+/g, ' ');
                const cx = Math.round(((r.left + r.width / 2) / vw) * 1000);
                const cy = Math.round(((r.top + r.height / 2) / vh) * 1000);
                out.push({
                  kind: el.tagName.toLowerCase(),
                  label: rawLabel.slice(0, 80),
                  x: Math.max(0, Math.min(1000, cx)),
                  y: Math.max(0, Math.min(1000, cy)),
                  bounds: Math.round(r.left) + ',' + Math.round(r.top) + ',' + Math.round(r.right) + ',' + Math.round(r.bottom)
                });
                if (out.length >= 60) break;
              }
              return JSON.stringify(out);
            })();
        """.trimIndent()

        val rawJson = evaluateJs(view, script) ?: return@withContext emptyList()
        runCatching {
            val decoded = if (rawJson.startsWith("\"")) JSONArray(JSONObject("{\"v\":$rawJson}").getString("v")) else JSONArray(rawJson)
            List(decoded.length()) { i ->
                val obj = decoded.getJSONObject(i)
                UiNodeSummary(
                    kind = obj.optString("kind", "el"),
                    label = obj.optString("label", ""),
                    x = obj.optInt("x", 500),
                    y = obj.optInt("y", 500),
                    bounds = obj.optString("bounds", "")
                )
            }
        }.getOrDefault(emptyList())
    }

    suspend fun performHumanTap(normX: Float, normY: Float, holdMs: Long? = null) {
        val (px, py) = toPixels(normX, normY, jitterPx = 3f)
        val duration = holdMs ?: Random.nextLong(45L, 96L)
        val downTime = SystemClock.uptimeMillis()
        withContext(Dispatchers.Main) {
            val view = obtainWebView()
            ensureMeasured(view)
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, px, py, 0)
            view.dispatchTouchEvent(down)
            down.recycle()
        }
        try {
            delay(duration)
            withContext(Dispatchers.Main) {
                val view = obtainWebView()
                val eventTime = SystemClock.uptimeMillis()
                val up = MotionEvent.obtain(downTime, eventTime, MotionEvent.ACTION_UP, px + Random.nextFloat() * 1.5f, py + Random.nextFloat() * 1.5f, 0)
                view.dispatchTouchEvent(up)
                up.recycle()
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable + Dispatchers.Main) {
                webView?.let { view ->
                    val cancel = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, px, py, 0)
                    view.dispatchTouchEvent(cancel)
                    cancel.recycle()
                }
            }
            throw e
        }
    }

    suspend fun performHumanSwipe(
        normX1: Float,
        normY1: Float,
        normX2: Float,
        normY2: Float,
        durationMs: Long = 380L
    ) {
        val (x1, y1) = toPixels(normX1, normY1, jitterPx = 2f)
        val (x2, y2) = toPixels(normX2, normY2, jitterPx = 2f)
        val ctrlX = (x1 + x2) / 2f + Random.nextFloat() * 28f - 14f
        val ctrlY = (y1 + y2) / 2f + Random.nextFloat() * 28f - 14f
        val steps = 16
        val stepDelay = (durationMs / steps).coerceAtLeast(12L)
        val downTime = SystemClock.uptimeMillis()

        withContext(Dispatchers.Main) {
            val view = obtainWebView()
            ensureMeasured(view)
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x1, y1, 0)
            view.dispatchTouchEvent(down)
            down.recycle()
        }

        try {
            for (i in 1..steps) {
                val t = i.toFloat() / steps
                val inv = 1f - t
                val bx = inv * inv * x1 + 2 * inv * t * ctrlX + t * t * x2
                val by = inv * inv * y1 + 2 * inv * t * ctrlY + t * t * y2
                delay(stepDelay)
                withContext(Dispatchers.Main) {
                    val view = obtainWebView()
                    val move = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, bx, by, 0)
                    view.dispatchTouchEvent(move)
                    move.recycle()
                }
            }

            withContext(Dispatchers.Main) {
                val view = obtainWebView()
                val up = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x2, y2, 0)
                view.dispatchTouchEvent(up)
                up.recycle()
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable + Dispatchers.Main) {
                webView?.let { view ->
                    val cancel = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, x1, y1, 0)
                    view.dispatchTouchEvent(cancel)
                    cancel.recycle()
                }
            }
            throw e
        }
    }

    suspend fun typeTextAt(normX: Float, normY: Float, text: String) {
        performHumanTap(normX, normY)
        delay(Random.nextLong(120L, 220L))
        val quoted = JSONObject.quote(text)
        withContext(Dispatchers.Main) {
            val view = obtainWebView()
            val script = """
                (function() {
                  const el = document.activeElement;
                  if (!el || (!('value' in el) && !el.isContentEditable)) return 'no-input';
                  const nextVal = $quoted;
                  if ('value' in el) {
                    const proto = el.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
                    const setter = Object.getOwnPropertyDescriptor(proto, 'value')?.set;
                    if (setter) setter.call(el, nextVal); else el.value = nextVal;
                  } else {
                    el.textContent = nextVal;
                  }
                  el.dispatchEvent(new Event('input', { bubbles: true }));
                  el.dispatchEvent(new Event('change', { bubbles: true }));
                  return 'ok';
                })();
            """.trimIndent()
            evaluateJs(view, script)
        }
    }

    suspend fun performFling(
        normX1: Float,
        normY1: Float,
        normX2: Float,
        normY2: Float
    ) {
        // Fast human flick (~135ms curved swipe)
        performHumanSwipe(normX1, normY1, normX2, normY2, durationMs = 135L)
    }

    suspend fun performLongPressDrag(
        normX1: Float,
        normY1: Float,
        normX2: Float,
        normY2: Float,
        holdMs: Long = 520L,
        dragDurationMs: Long = 450L
    ) {
        val (x1, y1) = toPixels(normX1, normY1, jitterPx = 2f)
        val (x2, y2) = toPixels(normX2, normY2, jitterPx = 2f)
        val downTime = SystemClock.uptimeMillis()

        withContext(Dispatchers.Main) {
            val view = obtainWebView()
            ensureMeasured(view)
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x1, y1, 0)
            view.dispatchTouchEvent(down)
            down.recycle()
        }

        try {
            delay(holdMs.coerceIn(380L, 1600L))

            val steps = 16
            val stepDelay = (dragDurationMs / steps).coerceAtLeast(14L)
            for (i in 1..steps) {
                val t = i.toFloat() / steps
                val mx = x1 + (x2 - x1) * t
                val my = y1 + (y2 - y1) * t
                delay(stepDelay)
                withContext(Dispatchers.Main) {
                    val view = obtainWebView()
                    val move = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, mx, my, 0)
                    view.dispatchTouchEvent(move)
                    move.recycle()
                }
            }

            withContext(Dispatchers.Main) {
                val view = obtainWebView()
                val up = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x2, y2, 0)
                view.dispatchTouchEvent(up)
                up.recycle()
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable + Dispatchers.Main) {
                webView?.let { view ->
                    val cancel = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, x1, y1, 0)
                    view.dispatchTouchEvent(cancel)
                    cancel.recycle()
                }
            }
            throw e
        }
    }

    suspend fun performPinch(
        centerNormX: Float,
        centerNormY: Float,
        pinchOut: Boolean,
        durationMs: Long = 380L
    ) {
        val (cx, cy) = toPixels(centerNormX, centerNormY, jitterPx = 2f)
        val startOffset = if (pinchOut) 45f else 180f
        val endOffset = if (pinchOut) 190f else 42f
        val steps = 14
        val stepDelay = (durationMs / steps).coerceAtLeast(14L)
        val downTime = SystemClock.uptimeMillis()

        fun makeProps(): Array<MotionEvent.PointerProperties> = arrayOf(
            MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER },
            MotionEvent.PointerProperties().apply { id = 1; toolType = MotionEvent.TOOL_TYPE_FINGER }
        )

        fun makeCoords(offset: Float): Array<MotionEvent.PointerCoords> = arrayOf(
            MotionEvent.PointerCoords().apply { x = (cx - offset).coerceAtLeast(8f); y = (cy - offset * 0.4f).coerceAtLeast(8f); pressure = 1f; size = 1f },
            MotionEvent.PointerCoords().apply { x = cx + offset; y = cy + offset * 0.4f; pressure = 1f; size = 1f }
        )

        withContext(Dispatchers.Main) {
            val view = obtainWebView()
            ensureMeasured(view)
            val props = makeProps()
            val c = makeCoords(startOffset)
            val down0 = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, 1, arrayOf(props[0]), arrayOf(c[0]), 0, 0, 1f, 1f, 0, 0, 0, 0)
            view.dispatchTouchEvent(down0)
            down0.recycle()
            val down1 = MotionEvent.obtain(downTime, downTime + 10, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, props, c, 0, 0, 1f, 1f, 0, 0, 0, 0)
            view.dispatchTouchEvent(down1)
            down1.recycle()
        }

        try {
            for (i in 1..steps) {
                val t = i.toFloat() / steps
                val offset = startOffset + (endOffset - startOffset) * t
                delay(stepDelay)
                withContext(Dispatchers.Main) {
                    val view = obtainWebView()
                    val move = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, 2, makeProps(), makeCoords(offset), 0, 0, 1f, 1f, 0, 0, 0, 0)
                    view.dispatchTouchEvent(move)
                    move.recycle()
                }
            }

            withContext(Dispatchers.Main) {
                val view = obtainWebView()
                val now = SystemClock.uptimeMillis()
                val props = makeProps()
                val c = makeCoords(endOffset)
                val up1 = MotionEvent.obtain(downTime, now, MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, props, c, 0, 0, 1f, 1f, 0, 0, 0, 0)
                view.dispatchTouchEvent(up1)
                up1.recycle()
                val up0 = MotionEvent.obtain(downTime, now + 10, MotionEvent.ACTION_UP, 1, arrayOf(props[0]), arrayOf(c[0]), 0, 0, 1f, 1f, 0, 0, 0, 0)
                view.dispatchTouchEvent(up0)
                up0.recycle()
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable + Dispatchers.Main) {
                webView?.let { view ->
                    val cancel = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, cx, cy, 0)
                    view.dispatchTouchEvent(cancel)
                    cancel.recycle()
                }
            }
            throw e
        }
    }

    suspend fun goBack(): Boolean = withContext(Dispatchers.Main) {
        val view = obtainWebView()
        if (view.canGoBack()) {
            view.goBack()
            true
        } else {
            false
        }
    }

    private suspend fun toPixels(normX: Float, normY: Float, jitterPx: Float): Pair<Float, Float> {
        return withContext(Dispatchers.Main) {
            val view = obtainWebView()
            ensureMeasured(view)
            val w = view.width.coerceAtLeast(360)
            val h = view.height.coerceAtLeast(640)
            val x = (normX.coerceIn(0f, 1000f) / 1000f) * w + (Random.nextFloat() * 2f - 1f) * jitterPx
            val y = (normY.coerceIn(0f, 1000f) / 1000f) * h + (Random.nextFloat() * 2f - 1f) * jitterPx
            x.coerceIn(0f, w.toFloat()) to y.coerceIn(0f, h.toFloat())
        }
    }

    private fun ensureMeasured(view: WebView) {
        if (view.width <= 0 || view.height <= 0) {
            val widthSpec = View.MeasureSpec.makeMeasureSpec(OFFSCREEN_WIDTH, View.MeasureSpec.EXACTLY)
            val heightSpec = View.MeasureSpec.makeMeasureSpec(OFFSCREEN_HEIGHT, View.MeasureSpec.EXACTLY)
            view.measure(widthSpec, heightSpec)
            view.layout(0, 0, OFFSCREEN_WIDTH, OFFSCREEN_HEIGHT)
        }
    }

    private suspend fun evaluateJs(view: WebView, script: String): String? =
        suspendCancellableCoroutine { cont ->
            view.evaluateJavascript(script) { value ->
                if (cont.isActive) cont.resume(value)
            }
        }

    companion object {
        const val OFFSCREEN_WIDTH = 720
        const val OFFSCREEN_HEIGHT = 1280

        fun normalizeHttpUrl(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val candidate = if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) {
                trimmed
            } else {
                "https://$trimmed"
            }
            return runCatching {
                val uri = URI(candidate)
                val scheme = uri.scheme?.lowercase()
                if ((scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()) {
                    uri.toString()
                } else {
                    null
                }
            }.getOrNull()
        }
    }
}
