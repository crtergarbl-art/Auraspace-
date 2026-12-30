package com.auraspace.app.sandbox

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.auraspace.app.ai.ObservationRedactor
import com.auraspace.app.model.SpaceItem
import com.auraspace.app.model.TargetSessionContext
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
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URI
import kotlin.coroutines.resume
import kotlin.random.Random

enum class WebNavigationVerdict {
    ALLOW,
    BLOCK
}

data class WebNavigationCheck(
    val verdict: WebNavigationVerdict,
    val reason: String = ""
)

data class PendingWebDialog(
    val type: String, // alert, confirm, prompt
    val message: String,
    val defaultValue: String = "",
    private val jsResult: JsResult
) {
    fun resolve(accept: Boolean, promptInput: String = "") {
        runCatching {
            if (jsResult is JsPromptResult) {
                if (accept) jsResult.confirm(promptInput) else jsResult.cancel()
            } else {
                if (accept) jsResult.confirm() else jsResult.cancel()
            }
        }
    }
}

data class WebLinkEntry(
    val label: String,
    val href: String,
    val x: Int,
    val y: Int
)

data class WebPageSnapshot(
    val url: String,
    val title: String,
    val readyState: String,
    val textContent: String,
    val tabCount: Int,
    val activeTabIndex: Int,
    val pendingDialogSummary: String = "",
    val blockedNavigationUrl: String = "",
    val lastHttpErrorCode: Int? = null,
    val securityOrSessionAlert: String = "",
    val links: List<WebLinkEntry> = emptyList()
)

class WebSandboxManager(appContext: Context) {

    private val contextWrapper = MutableContextWrapper(appContext.applicationContext)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var webView: WebView? = null

    private val managedTabs = mutableListOf<WebView>()
    private val targetTabs = mutableMapOf<String, WebView>()
    private var activeTabIdx = 0

    @Volatile
    private var pendingDialog: PendingWebDialog? = null

    @Volatile
    private var navigationPolicy: ((String) -> WebNavigationCheck)? = null

    @Volatile
    var lastBlockedNavigation: String = ""
        private set

    @Volatile
    var lastHttpErrorCode: Int? = null
        private set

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

    fun setNavigationPolicy(policy: ((String) -> WebNavigationCheck)?) {
        navigationPolicy = policy
    }

    fun clearNavigationDiagnostics() {
        lastBlockedNavigation = ""
        lastHttpErrorCode = null
    }

    suspend fun activateOrSwitchTargetTab(
        targetKey: String,
        url: String,
        preserveExistingPage: Boolean = false
    ): Pair<Boolean, String> = withContext(Dispatchers.Main.immediate) {
        val existingView = targetTabs[targetKey]
        if (existingView != null) {
            webView = existingView
            val currentWebUrl = existingView.url.orEmpty()
            _currentUrl.value = currentWebUrl
            _pageTitle.value = existingView.title.orEmpty()
            updateNavState(existingView)
            if (!preserveExistingPage && url.isNotBlank() && url != currentWebUrl) {
                existingView.loadUrl(url)
                _currentUrl.value = url
            }
            return@withContext true to "Switched to tab $targetKey"
        }
        val created = createConfiguredWebView()
        targetTabs[targetKey] = created
        if (!managedTabs.contains(created)) managedTabs.add(created)
        webView = created
        val cleanUrl = url.ifBlank { "about:blank" }
        created.loadUrl(cleanUrl)
        _currentUrl.value = cleanUrl
        updateNavState(created)
        return@withContext true to "Created and loaded tab $targetKey ($cleanUrl)"
    }

    suspend fun captureCurrentTargetContext(
        item: SpaceItem,
        fallbackExactUrl: String = item.target,
        fallbackTabKey: String = item.id
    ): TargetSessionContext = withContext(Dispatchers.Main.immediate) {
        val view = webView
        val liveUrl = view?.url.orEmpty().takeUnless { it.isBlank() || it == "about:blank" }
        val currentExact = liveUrl ?: fallbackExactUrl.ifBlank { item.target }
        val sx = view?.scrollX ?: 0
        val sy = view?.scrollY ?: 0
        TargetSessionContext(
            item = item,
            exactUrl = currentExact,
            tabKey = fallbackTabKey.ifBlank { item.id },
            scrollX = sx,
            scrollY = sy
        )
    }

    suspend fun smartScroll(
        direction: String,
        amountRatio: Float = 0.75f,
        selector: String = ""
    ): Pair<Boolean, String> = withContext(Dispatchers.Main.immediate) {
        val view = webView ?: return@withContext false to "WebView not initialized"
        val ratio = amountRatio.coerceIn(0.1f, 1.0f)
        val dir = direction.lowercase().trim()
        val quotedDir = JSONObject.quote(dir)
        val quotedSelector = JSONObject.quote(selector.trim())
        val js = """
            (function() {
                var sel = $quotedSelector;
                var dir = $quotedDir;
                var rootEl = document.scrollingElement || document.documentElement || document.body;
                var el = rootEl;
                if (sel) {
                    try {
                        var candidate = document.querySelector(sel);
                        if (candidate) el = candidate;
                    } catch (e) {}
                }
                var isRoot = (el === rootEl || el === document.body || el === document.documentElement);
                var viewH = isRoot ? (window.innerHeight || el.clientHeight || 800) : (el.clientHeight || window.innerHeight || 800);
                var viewW = isRoot ? (window.innerWidth || el.clientWidth || 400) : (el.clientWidth || window.innerWidth || 400);
                var scrollH = el.scrollHeight || viewH;
                var scrollW = el.scrollWidth || viewW;
                var curY = isRoot ? (window.scrollY || el.scrollTop || 0) : (el.scrollTop || 0);
                var curX = isRoot ? (window.scrollX || el.scrollLeft || 0) : (el.scrollLeft || 0);
                var dy = Math.round(viewH * $ratio);
                var dx = Math.round(viewW * $ratio);
                var targetY = curY;
                var targetX = curX;
                if (dir === 'down') targetY = Math.min(Math.max(0, scrollH - viewH), curY + dy);
                else if (dir === 'up') targetY = Math.max(0, curY - dy);
                else if (dir === 'top') targetY = 0;
                else if (dir === 'bottom') targetY = Math.max(0, scrollH - viewH);
                else if (dir === 'right') targetX = Math.min(Math.max(0, scrollW - viewW), curX + dx);
                else if (dir === 'left') targetX = Math.max(0, curX - dx);
                if (isRoot) {
                    window.scrollTo({ top: targetY, left: targetX, behavior: 'instant' });
                } else if (typeof el.scrollTo === 'function') {
                    el.scrollTo({ top: targetY, left: targetX, behavior: 'instant' });
                } else {
                    el.scrollTop = targetY;
                    el.scrollLeft = targetX;
                }
                var afterY = isRoot ? (window.scrollY || el.scrollTop || 0) : (el.scrollTop || 0);
                var afterX = isRoot ? (window.scrollX || el.scrollLeft || 0) : (el.scrollLeft || 0);
                return JSON.stringify({
                    beforeY: curY,
                    afterY: afterY,
                    beforeX: curX,
                    afterX: afterX,
                    scrollHeight: scrollH,
                    scrollWidth: scrollW,
                    clientHeight: viewH,
                    clientWidth: viewW,
                    moved: Math.abs(afterY - curY) > 5 || Math.abs(afterX - curX) > 5,
                    canScrollMoreDown: (afterY + viewH) < (scrollH - 10),
                    canScrollMoreUp: afterY > 10
                });
            })();
        """.trimIndent()

        val raw = evaluateJs(view, js)
        val parsed = runCatching {
            val unquoted = if (raw != null && raw.startsWith("\"")) {
                JSONObject("{\"v\":$raw}").getString("v")
            } else {
                raw.orEmpty()
            }
            JSONObject(unquoted)
        }.getOrNull()
        if (parsed != null) {
            val moved = parsed.optBoolean("moved", false)
            val afterY = parsed.optInt("afterY", 0)
            val afterX = parsed.optInt("afterX", 0)
            val scrollH = parsed.optInt("scrollHeight", 0)
            val moreDown = parsed.optBoolean("canScrollMoreDown", false)
            val moreUp = parsed.optBoolean("canScrollMoreUp", false)
            val pos = if (dir == "left" || dir == "right") "${afterX}px (x)" else "${afterY}px / ${scrollH}px"
            return@withContext true to "Scrolled $dir to $pos (moved=$moved, moreDown=$moreDown, moreUp=$moreUp)"
        }
        return@withContext true to "Scrolled $dir"
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    fun obtainWebView(hostContext: Context? = null): WebView {
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "obtainWebView must be called on the main thread"
        }
        hostContext?.let { contextWrapper.baseContext = it }
        webView?.let { return it }

        val created = createConfiguredWebView()
        managedTabs.clear()
        managedTabs.add(created)
        activeTabIdx = 0
        webView = created
        return created
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun createConfiguredWebView(): WebView {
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
            settings.setSupportMultipleWindows(true)
            settings.javaScriptCanOpenWindowsAutomatically = true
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
                    val reqUrl = request?.url?.toString().orEmpty()
                    val scheme = request?.url?.scheme?.lowercase()
                    if (scheme != "http" && scheme != "https") {
                        lastBlockedNavigation = reqUrl
                        return true
                    }
                    if (request.isForMainFrame) {
                        val policy = navigationPolicy
                        if (policy != null) {
                            val check = policy(reqUrl)
                            if (check.verdict == WebNavigationVerdict.BLOCK) {
                                lastBlockedNavigation = "$reqUrl (${check.reason})"
                                return true
                            }
                        }
                    }
                    lastBlockedNavigation = ""
                    return false
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    _isLoading.value = true
                    lastHttpErrorCode = null
                    url?.let { _currentUrl.value = it }
                    updateNavState(view)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    _isLoading.value = false
                    _loadProgress.value = 100
                    url?.let { _currentUrl.value = it }
                    view?.title?.let { _pageTitle.value = it }
                    updateNavState(view)
                    runCatching { CookieManager.getInstance().flush() }
                }

                override fun onReceivedHttpError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    errorResponse: WebResourceResponse?
                ) {
                    if (request?.isForMainFrame == true) {
                        lastHttpErrorCode = errorResponse?.statusCode
                    }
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

                override fun onJsAlert(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    result: JsResult?
                ): Boolean {
                    if (result == null) return false
                    pendingDialog?.resolve(accept = false)
                    pendingDialog = PendingWebDialog(
                        type = "alert",
                        message = message.orEmpty(),
                        jsResult = result
                    )
                    return true
                }

                override fun onJsConfirm(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    result: JsResult?
                ): Boolean {
                    if (result == null) return false
                    pendingDialog?.resolve(accept = false)
                    pendingDialog = PendingWebDialog(
                        type = "confirm",
                        message = message.orEmpty(),
                        jsResult = result
                    )
                    return true
                }

                override fun onJsPrompt(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    defaultValue: String?,
                    result: JsPromptResult?
                ): Boolean {
                    if (result == null) return false
                    pendingDialog?.resolve(accept = false)
                    pendingDialog = PendingWebDialog(
                        type = "prompt",
                        message = message.orEmpty(),
                        defaultValue = defaultValue.orEmpty(),
                        jsResult = result
                    )
                    return true
                }

                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?
                ): Boolean {
                    val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                    val popupWeb = createConfiguredWebView()
                    managedTabs.add(popupWeb)
                    val prevParent = webView?.parent as? ViewGroup
                    val lp = webView?.layoutParams ?: ViewGroup.LayoutParams(OFFSCREEN_WIDTH, OFFSCREEN_HEIGHT)
                    if (prevParent != null) {
                        prevParent.removeView(webView)
                        popupWeb.layoutParams = lp
                        prevParent.addView(popupWeb)
                    } else {
                        popupWeb.layoutParams = ViewGroup.LayoutParams(OFFSCREEN_WIDTH, OFFSCREEN_HEIGHT)
                    }
                    activeTabIdx = managedTabs.lastIndex
                    webView = popupWeb
                    transport.webView = popupWeb
                    resultMsg.sendToTarget()
                    updateNavState(popupWeb)
                    return true
                }

                override fun onCloseWindow(window: WebView?) {
                    val target = window ?: return
                    val idx = managedTabs.indexOf(target)
                    if (idx >= 0 && managedTabs.size > 1) {
                        closeTabOnMain(idx)
                    }
                }
            }

            layoutParams = ViewGroup.LayoutParams(OFFSCREEN_WIDTH, OFFSCREEN_HEIGHT)
        }
    }

    private fun closeTabOnMain(idx: Int): Boolean {
        if (idx !in managedTabs.indices || managedTabs.size <= 1) return false
        val closing = managedTabs.removeAt(idx)
        val hostParent = closing.parent as? ViewGroup
        val lp = closing.layoutParams
        hostParent?.removeView(closing)
        runCatching {
            closing.stopLoading()
            closing.loadUrl("about:blank")
            closing.removeAllViews()
            closing.destroy()
        }
        val nextIdx = (idx - 1).coerceIn(0, managedTabs.lastIndex)
        activeTabIdx = nextIdx
        val nextView = managedTabs[nextIdx]
        webView = nextView
        if (hostParent != null) {
            (nextView.parent as? ViewGroup)?.removeView(nextView)
            if (lp != null) nextView.layoutParams = lp
            hostParent.addView(nextView)
        }
        _currentUrl.value = nextView.url.orEmpty()
        _pageTitle.value = nextView.title.orEmpty()
        updateNavState(nextView)
        return true
    }

    private fun updateNavState(view: WebView?) {
        _canGoBack.value = view?.canGoBack() == true
        _canGoForward.value = view?.canGoForward() == true
    }

    fun loadUrlNow(rawUrl: String): Boolean {
        val normalized = normalizeHttpUrl(rawUrl) ?: return false
        val policyCheck = navigationPolicy?.invoke(normalized)
        if (policyCheck?.verdict == WebNavigationVerdict.BLOCK) {
            lastBlockedNavigation = "$normalized (${policyCheck.reason})"
            return false
        }
        lastBlockedNavigation = ""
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
            runCatching { CookieManager.getInstance().flush() }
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
            pendingDialog?.resolve(accept = false)
            pendingDialog = null
            runCatching { CookieManager.getInstance().flush() }
            val allViews = if (managedTabs.isNotEmpty()) managedTabs.toList() else listOfNotNull(webView)
            managedTabs.clear()
            targetTabs.clear()
            webView = null
            for (view in allViews) {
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

    suspend fun loadUrl(rawUrl: String): Boolean {
        val normalized = normalizeHttpUrl(rawUrl) ?: return false
        val policyCheck = navigationPolicy?.invoke(normalized)
        if (policyCheck?.verdict == WebNavigationVerdict.BLOCK) {
            lastBlockedNavigation = "$normalized (${policyCheck.reason})"
            return false
        }
        lastBlockedNavigation = ""
        withContext(Dispatchers.Main) {
            val view = obtainWebView()
            if (view.url != normalized) {
                view.loadUrl(normalized)
            }
            _currentUrl.value = normalized
            updateNavState(view)
        }
        waitForPageStable(timeoutMs = 4500L)
        return true
    }

    suspend fun waitForPageStable(timeoutMs: Long = 4500L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(500L, 12_000L)
        delay(220L)
        while (System.currentTimeMillis() < deadline) {
            val loading = _isLoading.value
            val ready = withContext(Dispatchers.Main) {
                val view = obtainWebView()
                evaluateJs(view, "(function(){ return document.readyState || ''; })()")
            }?.trim('"') == "complete"
            if (!loading && ready) {
                delay(200L)
                return true
            }
            delay(200L)
        }
        return false
    }

    suspend fun waitForContent(textOrSelector: String, timeoutMs: Long = 5000L): Pair<Boolean, String> {
        val cleanTarget = textOrSelector.trim()
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(400L, 10_000L)
        while (System.currentTimeMillis() < deadline) {
            if (cleanTarget.isEmpty()) {
                if (waitForPageStable(1500L)) {
                    return true to "Page finished loading: ${_currentUrl.value}"
                }
            } else {
                val matched = withContext(Dispatchers.Main) {
                    val view = obtainWebView()
                    val quoted = JSONObject.quote(cleanTarget)
                    val js = """
                        (function() {
                          const q = $quoted;
                          let bySel = false;
                          try { if (document.querySelector(q)) bySel = true; } catch (e) {}
                          if (bySel) return 'selector';
                          const txt = (document.body && document.body.innerText) ? document.body.innerText : '';
                          if (txt.toLowerCase().includes(q.toLowerCase())) return 'text';
                          return '';
                        })();
                    """.trimIndent()
                    evaluateJs(view, js)?.trim('"').orEmpty()
                }
                if (matched.isNotEmpty()) {
                    return true to "Matched $matched '$cleanTarget' on ${_currentUrl.value}"
                }
            }
            delay(300L)
        }
        return false to "Timed out after ${timeoutMs}ms waiting for '${cleanTarget.ifBlank { "page load" }}'"
    }

    suspend fun listTabs(): List<Pair<Int, String>> = withContext(Dispatchers.Main) {
        obtainWebView()
        managedTabs.mapIndexed { idx, wv ->
            idx to (wv.title?.takeIf { it.isNotBlank() } ?: wv.url.orEmpty().ifBlank { "Tab ${idx + 1}" })
        }
    }

    suspend fun switchTab(index: Int): Boolean = withContext(Dispatchers.Main) {
        obtainWebView()
        if (index !in managedTabs.indices) return@withContext false
        if (index == activeTabIdx) return@withContext true
        val prev = webView
        val next = managedTabs[index]
        val parent = prev?.parent as? ViewGroup
        val lp = prev?.layoutParams
        if (parent != null && prev != null) {
            parent.removeView(prev)
            (next.parent as? ViewGroup)?.removeView(next)
            if (lp != null) next.layoutParams = lp
            parent.addView(next)
        }
        activeTabIdx = index
        webView = next
        _currentUrl.value = next.url.orEmpty()
        _pageTitle.value = next.title.orEmpty()
        updateNavState(next)
        true
    }

    suspend fun closeTab(index: Int): Boolean = withContext(Dispatchers.Main) {
        obtainWebView()
        val targetIdx = if (index < 0) activeTabIdx else index
        closeTabOnMain(targetIdx)
    }

    fun getPendingDialogSummary(): String {
        val dlg = pendingDialog ?: return ""
        return "[${dlg.type.uppercase()}] ${ObservationRedactor.redact(dlg.message).take(160)}"
    }

    fun resolvePendingDialog(accept: Boolean, promptInput: String = ""): Boolean {
        val dlg = pendingDialog ?: return false
        pendingDialog = null
        dlg.resolve(accept, promptInput)
        return true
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
              const sel = 'a[href], button, input, textarea, select, [contenteditable="true"], [role="button"], [role="link"], [role="tab"], [role="menuitem"], [role="checkbox"], [role="switch"], summary';
              const els = document.querySelectorAll(sel);
              const vw = Math.max(window.innerWidth, 1);
              const vh = Math.max(window.innerHeight, 1);
              const out = [];
              function buildSelector(el) {
                if (el.id) return '#' + CSS.escape(el.id);
                const testId = el.getAttribute('data-testid') || el.getAttribute('data-test');
                if (testId) return '[data-testid="' + testId.replace(/"/g, '\\"') + '"]';
                const name = el.getAttribute('name');
                if (name) return el.tagName.toLowerCase() + '[name="' + name.replace(/"/g, '\\"') + '"]';
                const aria = el.getAttribute('aria-label');
                if (aria && aria.length < 48) return el.tagName.toLowerCase() + '[aria-label="' + aria.replace(/"/g, '\\"') + '"]';
                let path = [];
                let cur = el;
                while (cur && cur.nodeType === 1 && path.length < 4) {
                  let tag = cur.tagName.toLowerCase();
                  if (cur.id) { path.unshift('#' + CSS.escape(cur.id)); break; }
                  let idx = 1;
                  let sib = cur.previousElementSibling;
                  while (sib) { if (sib.tagName === cur.tagName) idx++; sib = sib.previousElementSibling; }
                  path.unshift(tag + ':nth-of-type(' + idx + ')');
                  cur = cur.parentElement;
                }
                return path.join(' > ');
              }
              for (const el of els) {
                const r = el.getBoundingClientRect();
                if (r.width < 6 || r.height < 6) continue;
                if (r.bottom < 0 || r.right < 0 || r.top > vh || r.left > vw) continue;
                const style = window.getComputedStyle(el);
                if (style.visibility === 'hidden' || style.display === 'none' || parseFloat(style.opacity) === 0) continue;
                const tag = el.tagName.toLowerCase();
                const inputType = (el.getAttribute('type') || '').toLowerCase();
                const isSecret = inputType === 'password' || (el.getAttribute('autocomplete') || '').includes('password');
                const valPreview = isSecret ? '[REDACTED]' : (el.value || '');
                const rawLabel = (el.innerText || valPreview || el.getAttribute('aria-label') || el.getAttribute('placeholder') || el.getAttribute('name') || tag).trim().replace(/\s+/g, ' ');
                const cx = Math.round(((r.left + r.width / 2) / vw) * 1000);
                const cy = Math.round(((r.top + r.height / 2) / vh) * 1000);
                const isEditable = tag === 'input' || tag === 'textarea' || tag === 'select' || el.isContentEditable;
                const href = el.href ? String(el.href).slice(0, 240) : '';
                const checked = ('checked' in el && (inputType === 'checkbox' || inputType === 'radio')) ? Boolean(el.checked) : null;
                out.push({
                  index: out.length,
                  kind: inputType ? (tag + '[' + inputType + ']') : tag,
                  label: rawLabel.slice(0, 80),
                  x: Math.max(0, Math.min(1000, cx)),
                  y: Math.max(0, Math.min(1000, cy)),
                  bounds: Math.round(r.left) + ',' + Math.round(r.top) + ',' + Math.round(r.right) + ',' + Math.round(r.bottom),
                  resourceId: (el.id || el.getAttribute('name') || '').slice(0, 48),
                  selector: buildSelector(el).slice(0, 140),
                  href: href,
                  clickable: true,
                  editable: isEditable,
                  checked: checked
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
                    label = obj.optString("label", ""),
                    kind = obj.optString("kind", "el"),
                    x = obj.optInt("x", 500),
                    y = obj.optInt("y", 500),
                    bounds = obj.optString("bounds", ""),
                    index = obj.optInt("index", i),
                    resourceId = obj.optString("resourceId", ""),
                    selector = obj.optString("selector", ""),
                    href = obj.optString("href", ""),
                    clickable = obj.optBoolean("clickable", true),
                    editable = obj.optBoolean("editable", false),
                    checked = if (obj.has("checked") && !obj.isNull("checked")) obj.optBoolean("checked") else null
                )
            }
        }.getOrDefault(emptyList())
    }

    suspend fun readPageSnapshot(maxChars: Int = 2400): WebPageSnapshot = withContext(Dispatchers.Main) {
        val view = obtainWebView()
        ensureMeasured(view)
        val clamped = maxChars.coerceIn(400, 6000)
        val script = """
            (function() {
              const vw = Math.max(window.innerWidth, 1);
              const vh = Math.max(window.innerHeight, 1);
              // Clone body text without exposing password values
              const pwVals = [];
              document.querySelectorAll('input[type="password"]').forEach(el => {
                pwVals.push(el.value);
              });
              let text = (document.body && document.body.innerText) ? document.body.innerText.replace(/\s+\n/g, '\n').trim() : '';
              for (const v of pwVals) { if (v && v.length > 0) text = text.split(v).join('[REDACTED]'); }
              const links = [];
              const seenHref = new Set();
              for (const a of document.querySelectorAll('a[href]')) {
                const href = String(a.href || '').trim();
                if (!href || href.startsWith('javascript:') || seenHref.has(href)) continue;
                seenHref.add(href);
                const r = a.getBoundingClientRect();
                const cx = Math.max(0, Math.min(1000, Math.round(((r.left + r.width / 2) / vw) * 1000)));
                const cy = Math.max(0, Math.min(1000, Math.round(((r.top + r.height / 2) / vh) * 1000)));
                const lbl = (a.innerText || a.getAttribute('aria-label') || href).trim().replace(/\s+/g, ' ').slice(0, 70);
                links.push({ label: lbl, href: href.slice(0, 260), x: cx, y: cy });
                if (links.length >= 25) break;
              }
              const lower = text.toLowerCase();
              const hasCaptcha = Boolean(
                document.querySelector('iframe[src*="recaptcha"], iframe[src*="hcaptcha"], iframe[src*="turnstile"], .g-recaptcha, .h-captcha, #cf-challenge-running')
              ) || lower.includes('verify you are human') || lower.includes('unusual traffic') || lower.includes('complete the captcha');
              const hasLoginWall = lower.includes('session expired') || lower.includes('please log in again') || lower.includes('your session has timed out');
              return JSON.stringify({
                url: window.location.href || '',
                title: document.title || '',
                readyState: document.readyState || '',
                textContent: text.slice(0, $clamped),
                hasCaptcha: hasCaptcha,
                hasLoginWall: hasLoginWall,
                links: links
              });
            })();
        """.trimIndent()

        val rawJson = evaluateJs(view, script)
        val parsed = runCatching {
            val unquoted = if (rawJson != null && rawJson.startsWith("\"")) {
                JSONObject("{\"v\":$rawJson}").getString("v")
            } else {
                rawJson.orEmpty()
            }
            JSONObject(unquoted)
        }.getOrNull()

        val url = parsed?.optString("url", view.url.orEmpty()).orEmpty()
        val title = parsed?.optString("title", view.title.orEmpty()).orEmpty()
        val readyState = parsed?.optString("readyState", "").orEmpty()
        val rawText = parsed?.optString("textContent", "").orEmpty()
        val hasCaptcha = parsed?.optBoolean("hasCaptcha", false) == true
        val hasLoginWall = parsed?.optBoolean("hasLoginWall", false) == true || lastHttpErrorCode == 401
        val alertMsg = buildString {
            if (hasCaptcha) append("CAPTCHA / human verification challenge detected. ")
            if (hasLoginWall) append("Login or expired session detected (HTTP ${lastHttpErrorCode ?: 200}).")
        }.trim()

        val linksArr = parsed?.optJSONArray("links") ?: JSONArray()
        val links = List(linksArr.length()) { i ->
            val lo = linksArr.getJSONObject(i)
            WebLinkEntry(
                label = ObservationRedactor.redact(lo.optString("label", "")),
                href = ObservationRedactor.redact(lo.optString("href", "")),
                x = lo.optInt("x", 500),
                y = lo.optInt("y", 500)
            )
        }

        WebPageSnapshot(
            url = url,
            title = title,
            readyState = readyState,
            textContent = ObservationRedactor.redact(rawText),
            tabCount = managedTabs.size.coerceAtLeast(1),
            activeTabIndex = activeTabIdx,
            pendingDialogSummary = getPendingDialogSummary(),
            blockedNavigationUrl = lastBlockedNavigation,
            lastHttpErrorCode = lastHttpErrorCode,
            securityOrSessionAlert = alertMsg,
            links = links
        )
    }

    suspend fun clickElement(index: Int, selector: String, label: String): Pair<Boolean, String> {
        val nodes = extractDomNodes()
        val matchedNode = resolveDomNode(nodes, index, selector, label)
        val effectiveSelector = selector.trim().ifBlank { matchedNode?.selector.orEmpty() }
        val effectiveLabel = label.trim().ifBlank { matchedNode?.label.orEmpty() }

        if (effectiveSelector.isNotBlank() || effectiveLabel.isNotBlank()) {
            val jsRes = withContext(Dispatchers.Main) {
                val view = obtainWebView()
                val qSel = JSONObject.quote(effectiveSelector)
                val qLbl = JSONObject.quote(effectiveLabel)
                val js = """
                    (function() {
                      let target = null;
                      if ($qSel) { try { target = document.querySelector($qSel); } catch (e) {} }
                      if (!target && $qLbl) {
                        const needle = $qLbl.toLowerCase();
                        const els = document.querySelectorAll('a, button, input, [role="button"], [role="link"], [role="tab"], [role="menuitem"]');
                        for (const el of els) {
                          const t = (el.innerText || el.value || el.getAttribute('aria-label') || '').trim().toLowerCase();
                          if (t && (t === needle || t.includes(needle))) { target = el; break; }
                        }
                      }
                      if (!target) return JSON.stringify({ found: false });
                      target.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'center' });
                      const r = target.getBoundingClientRect();
                      const vw = Math.max(window.innerWidth, 1);
                      const vh = Math.max(window.innerHeight, 1);
                      const cx = Math.max(0, Math.min(1000, Math.round(((r.left + r.width / 2) / vw) * 1000)));
                      const cy = Math.max(0, Math.min(1000, Math.round(((r.top + r.height / 2) / vh) * 1000)));
                      target.focus && target.focus();
                      target.click();
                      return JSON.stringify({
                        found: true,
                        cx: cx,
                        cy: cy,
                        tag: target.tagName.toLowerCase(),
                        text: (target.innerText || target.value || '').trim().slice(0, 50)
                      });
                    })();
                """.trimIndent()
                val raw = evaluateJs(view, js).orEmpty()
                runCatching {
                    val unquoted = if (raw.startsWith("\"")) JSONObject("{\"v\":$raw}").getString("v") else raw
                    JSONObject(unquoted)
                }.getOrNull()
            }
            if (jsRes?.optBoolean("found", false) == true) {
                waitForPageStable(timeoutMs = 2200L)
                val desc = jsRes.optString("text").ifBlank { effectiveLabel.ifBlank { effectiveSelector } }
                return true to "Clicked DOM ${jsRes.optString("tag", "element")} \"$desc\""
            }
        }

        if (matchedNode != null) {
            performHumanTap(matchedNode.x.toFloat(), matchedNode.y.toFloat())
            waitForPageStable(timeoutMs = 2000L)
            return true to "Tapped element \"${matchedNode.label}\" @ (${matchedNode.x},${matchedNode.y})"
        }
        return false to "Element not found in DOM (index=$index, selector=$selector, label=$label)"
    }

    suspend fun fillField(
        index: Int,
        selector: String,
        label: String,
        text: String,
        submit: Boolean = false
    ): Pair<Boolean, String> {
        val nodes = extractDomNodes()
        val matchedNode = resolveDomNode(nodes, index, selector, label, preferEditable = true)
        val effectiveSelector = selector.trim().ifBlank { matchedNode?.selector.orEmpty() }
        val effectiveLabel = label.trim().ifBlank { matchedNode?.label.orEmpty() }

        val jsRes = withContext(Dispatchers.Main) {
            val view = obtainWebView()
            val qSel = JSONObject.quote(effectiveSelector)
            val qLbl = JSONObject.quote(effectiveLabel)
            val qVal = JSONObject.quote(text)
            val js = """
                (function() {
                  let el = null;
                  if ($qSel) { try { el = document.querySelector($qSel); } catch (e) {} }
                  if (!el && $qLbl) {
                    const needle = $qLbl.toLowerCase();
                    for (const cand of document.querySelectorAll('input, textarea, select, [contenteditable="true"]')) {
                      const hint = (cand.getAttribute('aria-label') || cand.getAttribute('placeholder') || cand.getAttribute('name') || cand.id || '').toLowerCase();
                      if (hint && (hint === needle || hint.includes(needle))) { el = cand; break; }
                    }
                  }
                  if (!el) return JSON.stringify({ found: false });
                  el.scrollIntoView({ behavior: 'instant', block: 'center' });
                  el.focus();
                  const tag = el.tagName.toLowerCase();
                  const val = $qVal;
                  if (tag === 'select') {
                    for (const opt of el.options) {
                      if (opt.value === val || opt.text.trim().toLowerCase() === val.toLowerCase()) {
                        el.value = opt.value;
                        break;
                      }
                    }
                  } else if ('value' in el) {
                    const proto = tag === 'textarea' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
                    const setter = Object.getOwnPropertyDescriptor(proto, 'value')?.set;
                    if (setter) setter.call(el, val); else el.value = val;
                  } else {
                    el.textContent = val;
                  }
                  el.dispatchEvent(new Event('input', { bubbles: true }));
                  el.dispatchEvent(new Event('change', { bubbles: true }));
                  if ($submit) {
                    el.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true }));
                    if (el.form) {
                      if (typeof el.form.requestSubmit === 'function') el.form.requestSubmit();
                      else el.form.submit();
                    }
                  }
                  return JSON.stringify({ found: true, tag: tag });
                })();
            """.trimIndent()
            val raw = evaluateJs(view, js).orEmpty()
            runCatching {
                val unquoted = if (raw.startsWith("\"")) JSONObject("{\"v\":$raw}").getString("v") else raw
                JSONObject(unquoted)
            }.getOrNull()
        }

        if (jsRes?.optBoolean("found", false) == true) {
            if (submit) waitForPageStable(timeoutMs = 2800L)
            return true to "Filled DOM ${jsRes.optString("tag", "input")}${if (submit) " and submitted" else ""}"
        }

        if (matchedNode != null) {
            typeTextAt(matchedNode.x.toFloat(), matchedNode.y.toFloat(), text)
            if (submit) waitForPageStable(timeoutMs = 2500L)
            return true to "Typed via focus at (${matchedNode.x},${matchedNode.y})"
        }
        return false to "Input field not found in DOM (index=$index, selector=$selector, label=$label)"
    }

    private fun resolveDomNode(
        nodes: List<UiNodeSummary>,
        index: Int,
        selector: String,
        label: String,
        preferEditable: Boolean = false
    ): UiNodeSummary? {
        if (index in nodes.indices) return nodes[index]
        if (selector.isNotBlank()) {
            nodes.firstOrNull { it.selector == selector || it.resourceId == selector }?.let { return it }
        }
        if (label.isNotBlank()) {
            val clean = label.trim().lowercase()
            val pool = if (preferEditable) nodes.filter { it.editable }.ifEmpty { nodes } else nodes
            pool.firstOrNull { it.label.lowercase() == clean }?.let { return it }
            pool.firstOrNull { it.label.lowercase().contains(clean) }?.let { return it }
        }
        return null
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
            updateNavState(view)
            true
        } else {
            false
        }
    }

    suspend fun goForward(): Boolean = withContext(Dispatchers.Main) {
        val view = obtainWebView()
        if (view.canGoForward()) {
            view.goForward()
            updateNavState(view)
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

    private suspend fun evaluateJs(view: WebView, script: String): String? = withContext(Dispatchers.Default) {
        withTimeoutOrNull(800L) {
            suspendCancellableCoroutine<String?> { cont ->
                mainHandler.post {
                    view.evaluateJavascript(script) { value ->
                        if (cont.isActive) cont.resume(value)
                    }
                }
            }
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
