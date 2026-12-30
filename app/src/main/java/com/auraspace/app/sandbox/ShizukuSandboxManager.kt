package com.auraspace.app.sandbox

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.IBinder
import android.util.Xml
import android.view.KeyEvent
import com.auraspace.app.IAuraShellService
import com.auraspace.app.ai.ObservationRedactor
import com.auraspace.app.model.UiNodeSummary
import com.example.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import rikka.shizuku.Shizuku
import java.io.StringReader

data class ShizukuStatus(
    val isAvailable: Boolean = false,
    val hasPermission: Boolean = false,
    val isBound: Boolean = false,
    val virtualDisplayId: Int = -1,
    val message: String = "Shizuku not detected (Accessibility fallback active)"
)

class ShizukuSandboxManager(private val context: Context) {

    private val _status = MutableStateFlow(ShizukuStatus())
    val status: StateFlow<ShizukuStatus> = _status.asStateFlow()

    private val _lastFrame = MutableStateFlow<Bitmap?>(null)
    val lastFrame: StateFlow<Bitmap?> = _lastFrame.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var shellService: IAuraShellService? = null

    @Volatile
    private var displayWidth: Int = 720

    @Volatile
    private var displayHeight: Int = 1280

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(context, UserService::class.java))
            .daemon(false)
            .processNameSuffix("auraspace_shell")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val stub = IAuraShellService.Stub.asInterface(service)
            shellService = stub
            scope.launch {
                val displayId = runCatching {
                    stub?.createVirtualDisplay(displayWidth, displayHeight, 320) ?: -1
                }.getOrDefault(-1)
                _status.value = _status.value.copy(
                    isAvailable = true,
                    hasPermission = true,
                    isBound = stub != null && runCatching { stub.asBinder()?.isBinderAlive == true }.getOrDefault(false),
                    virtualDisplayId = displayId,
                    message = if (displayId > 0) {
                        "Virtual Display #$displayId ready"
                    } else {
                        "Shizuku connected"
                    }
                )
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            shellService = null
            _status.value = _status.value.copy(
                isBound = false,
                virtualDisplayId = -1,
                message = "Shizuku service disconnected"
            )
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshStatus()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        shellService = null
        _status.value = ShizukuStatus(
            isAvailable = false,
            hasPermission = false,
            isBound = false,
            message = "Shizuku binder stopped"
        )
    }

    private val permissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == SHIZUKU_PERMISSION_REQ_CODE) {
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    bindUserService()
                } else {
                    _status.value = _status.value.copy(
                        hasPermission = false,
                        message = "Shizuku permission denied"
                    )
                }
            }
        }

    init {
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionListener)
        }
        refreshStatus()
    }

    fun isReady(): Boolean {
        val service = shellService ?: return false
        val alive = runCatching { service.asBinder()?.isBinderAlive == true }.getOrDefault(false)
        return alive && _status.value.isBound
    }

    fun release() {
        runCatching {
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
            Shizuku.removeRequestPermissionResultListener(permissionListener)
        }
        unbindUserService()
    }

    fun refreshStatus() {
        val available = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!available) {
            _status.value = ShizukuStatus(
                isAvailable = false,
                hasPermission = false,
                isBound = false,
                message = "Shizuku inactive — Accessibility fallback ready"
            )
            return
        }
        val granted = runCatching {
            !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

        _status.value = _status.value.copy(
            isAvailable = true,
            hasPermission = granted,
            isBound = shellService != null,
            message = when {
                shellService != null -> "Virtual Display #${_status.value.virtualDisplayId} active"
                granted -> "Ready to bind Shizuku Display"
                else -> "Tap to grant Shizuku permission"
            }
        )
    }

    fun requestPermissionOrBind() {
        refreshStatus()
        if (!_status.value.isAvailable) return
        if (_status.value.hasPermission) {
            bindUserService()
        } else {
            runCatching { Shizuku.requestPermission(SHIZUKU_PERMISSION_REQ_CODE) }
        }
    }

    fun bindUserService() {
        runCatching {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
        }.onFailure { err ->
            _status.value = _status.value.copy(
                isBound = false,
                message = "Bind failed: ${err.message?.take(48)}"
            )
        }
    }

    fun unbindUserService() {
        runCatching {
            shellService?.releaseVirtualDisplay()
            Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
        }
        shellService = null
        _status.value = _status.value.copy(isBound = false, virtualDisplayId = -1)
    }

    suspend fun launchComponent(componentName: String): Boolean = withContext(Dispatchers.IO) {
        val service = shellService ?: return@withContext false
        runCatching {
            if (service.virtualDisplayId <= 0) {
                service.createVirtualDisplay(displayWidth, displayHeight, 320)
            }
            service.launchComponent(componentName)
        }.getOrDefault(false)
    }

    suspend fun captureScreenJpeg(quality: Int = 72): ByteArray? = withContext(Dispatchers.IO) {
        val bytes = runCatching { shellService?.captureScreenJpeg(quality) }.getOrNull()
        if (bytes != null && bytes.isNotEmpty()) {
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            if (bmp != null) _lastFrame.value = bmp
        }
        bytes
    }

    suspend fun dumpUiNodes(): List<UiNodeSummary> = withContext(Dispatchers.IO) {
        val xml = runCatching { shellService?.dumpUiHierarchy() }.getOrNull().orEmpty()
        if (xml.isBlank()) return@withContext emptyList()
        parseUiAutomatorXml(xml)
    }

    suspend fun tap(normX: Float, normY: Float, durationMs: Int = 70): Boolean =
        withContext(Dispatchers.IO) {
            runCatching { shellService?.injectTap(normX, normY, durationMs) ?: false }.getOrDefault(false)
        }

    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Int = 360): Boolean =
        withContext(Dispatchers.IO) {
            runCatching { shellService?.injectSwipe(x1, y1, x2, y2, durationMs) ?: false }.getOrDefault(false)
        }

    suspend fun fling(x1: Float, y1: Float, x2: Float, y2: Float): Boolean =
        swipe(x1, y1, x2, y2, durationMs = 130)

    suspend fun longPressDrag(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Int = 850): Boolean =
        swipe(x1, y1, x2, y2, durationMs = durationMs.coerceIn(600, 2600))

    suspend fun pinch(pinchOut: Boolean): Boolean =
        pressKey(if (pinchOut) android.view.KeyEvent.KEYCODE_ZOOM_IN else android.view.KeyEvent.KEYCODE_ZOOM_OUT)

    suspend fun typeText(x: Float, y: Float, text: String): Boolean = withContext(Dispatchers.IO) {
        val service = shellService ?: return@withContext false
        runCatching {
            service.injectTap(x, y, 65)
            Thread.sleep(180)
            service.injectText(text)
        }.getOrDefault(false)
    }

    suspend fun pressKey(keyCode: Int): Boolean = withContext(Dispatchers.IO) {
        runCatching { shellService?.injectKeyEvent(keyCode) ?: false }.getOrDefault(false)
    }

    suspend fun executeElevatedAction(op: String, target: String): Boolean = withContext(Dispatchers.IO) {
        val service = shellService ?: return@withContext false
        runCatching { service.executeElevatedAction(op, target) }.getOrDefault(false)
    }

    suspend fun extractVisiblePageText(maxChars: Int = 2400): Pair<String, String> = withContext(Dispatchers.IO) {
        val nodes = dumpUiNodes()
        val text = nodes.map { it.label }
            .filter { it.isNotBlank() && it != "[REDACTED_SECRET]" }
            .distinct()
            .joinToString("\n")
            .take(maxChars)
        val lower = text.lowercase()
        val alert = buildString {
            if ("verify you are human" in lower || "captcha" in lower) {
                append("CAPTCHA / human verification screen detected. ")
            }
            if ("session expired" in lower || "log in again" in lower) {
                append("Session login prompt detected.")
            }
        }.trim()
        ObservationRedactor.redact(text) to alert
    }

    suspend fun clickElement(index: Int, resourceId: String, label: String): Pair<Boolean, String> {
        val nodes = dumpUiNodes()
        val target = resolveUiNode(nodes, index, resourceId, label, preferEditable = false)
            ?: return false to "Element not found in Shizuku UI tree"
        val ok = tap(target.x.toFloat(), target.y.toFloat(), 70)
        return ok to if (ok) {
            "Clicked \"${target.label}\" @ (${target.x},${target.y})"
        } else {
            "Failed clicking \"${target.label}\""
        }
    }

    suspend fun fillField(
        index: Int,
        resourceId: String,
        label: String,
        text: String,
        submit: Boolean = false
    ): Pair<Boolean, String> {
        val nodes = dumpUiNodes()
        val target = resolveUiNode(nodes, index, resourceId, label, preferEditable = true)
            ?: return false to "Editable field not found in Shizuku UI tree"
        val ok = typeText(target.x.toFloat(), target.y.toFloat(), text)
        if (ok && submit) {
            delay(150L)
            pressKey(KeyEvent.KEYCODE_ENTER)
        }
        return ok to if (ok) {
            "Filled \"${target.label}\"${if (submit) " & submitted" else ""}"
        } else {
            "Failed filling \"${target.label}\""
        }
    }

    suspend fun waitForContent(expectedText: String, timeoutMs: Long = 5000L): Pair<Boolean, String> {
        val clean = expectedText.trim().lowercase()
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(400L, 10_000L)
        while (System.currentTimeMillis() < deadline) {
            val nodes = dumpUiNodes()
            if (clean.isEmpty()) {
                if (nodes.isNotEmpty()) return true to "UI tree loaded (${nodes.size} elements)"
            } else if (nodes.any { clean in it.label.lowercase() }) {
                return true to "Found '$expectedText' in UI tree"
            }
            delay(400L)
        }
        return false to "Timed out waiting for '${expectedText.ifBlank { "UI tree" }}'"
    }

    private fun resolveUiNode(
        nodes: List<UiNodeSummary>,
        index: Int,
        resourceId: String,
        label: String,
        preferEditable: Boolean
    ): UiNodeSummary? {
        if (index in nodes.indices) return nodes[index]
        if (resourceId.isNotBlank()) {
            nodes.firstOrNull { it.resourceId.equals(resourceId, ignoreCase = true) }?.let { return it }
        }
        if (label.isNotBlank()) {
            val clean = label.trim().lowercase()
            val pool = if (preferEditable) nodes.filter { it.editable }.ifEmpty { nodes } else nodes
            pool.firstOrNull { it.label.lowercase() == clean }?.let { return it }
            pool.firstOrNull { clean in it.label.lowercase() }?.let { return it }
        }
        return null
    }

    private fun parseUiAutomatorXml(xml: String): List<UiNodeSummary> = runCatching {
        val parser = Xml.newPullParser()
        parser.setInput(StringReader(xml))
        val results = mutableListOf<UiNodeSummary>()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT && results.size < 60) {
            if (event == XmlPullParser.START_TAG && parser.name == "node") {
                val text = parser.getAttributeValue(null, "text").orEmpty()
                val desc = parser.getAttributeValue(null, "content-desc").orEmpty()
                val resId = parser.getAttributeValue(null, "resource-id").orEmpty().substringAfterLast('/').take(36)
                val clickable = parser.getAttributeValue(null, "clickable") == "true"
                val isPassword = parser.getAttributeValue(null, "password") == "true"
                val checkedRaw = parser.getAttributeValue(null, "checked")
                val checkable = parser.getAttributeValue(null, "checkable") == "true"
                val className = parser.getAttributeValue(null, "class").orEmpty().substringAfterLast('.')
                val isEditable = className.contains("EditText", ignoreCase = true) ||
                    className.contains("AutoComplete", ignoreCase = true)
                val bounds = parser.getAttributeValue(null, "bounds").orEmpty()
                val rawLabel = (text.ifBlank { desc }.ifBlank { resId }).trim()
                val label = if (isPassword || (isEditable && ObservationRedactor.isSensitiveFieldHint(resId, rawLabel))) {
                    "[REDACTED_SECRET]"
                } else {
                    ObservationRedactor.redact(rawLabel).take(80)
                }
                if (clickable || isEditable || label.isNotBlank()) {
                    val match = BOUNDS_REGEX.find(bounds)
                    if (match != null) {
                        val (l, t, r, b) = match.destructured
                        val w = displayWidth.coerceAtLeast(1).toFloat()
                        val h = displayHeight.coerceAtLeast(1).toFloat()
                        val cx = (((l.toInt() + r.toInt()) / 2f) / w * 1000f).toInt().coerceIn(0, 1000)
                        val cy = (((t.toInt() + b.toInt()) / 2f) / h * 1000f).toInt().coerceIn(0, 1000)
                        results.add(
                            UiNodeSummary(
                                label = label.ifBlank { className },
                                kind = className,
                                x = cx,
                                y = cy,
                                bounds = bounds,
                                index = results.size,
                                resourceId = resId,
                                clickable = clickable,
                                editable = isEditable,
                                checked = if (checkable) checkedRaw == "true" else null
                            )
                        )
                    }
                }
            }
            event = parser.next()
        }
        results
    }.getOrDefault(emptyList())

    companion object {
        private const val SHIZUKU_PERMISSION_REQ_CODE = 4201
        private val BOUNDS_REGEX = Regex("\\[(\\d+),(\\d+)]\\[(\\d+),(\\d+)]")
    }
}
