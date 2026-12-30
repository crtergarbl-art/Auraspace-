package com.auraspace.app.sandbox

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import androidx.annotation.Keep
import com.auraspace.app.IAuraShellService
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlin.system.exitProcess

class UserService() : IAuraShellService.Stub() {

    private var appContext: Context? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    @Volatile
    private var displayWidth: Int = 720
    @Volatile
    private var displayHeight: Int = 1280
    @Volatile
    private var currentDisplayId: Int = -1

    @Keep
    constructor(context: Context) : this() {
        appContext = context
    }

    override fun destroy() {
        releaseVirtualDisplay()
        exitProcess(0)
    }

    @Synchronized
    override fun createVirtualDisplay(width: Int, height: Int, densityDpi: Int): Int {
        releaseVirtualDisplay()
        displayWidth = width.coerceIn(360, 1440)
        displayHeight = height.coerceIn(640, 2560)
        val dpi = densityDpi.coerceIn(120, 640)

        val baseContext = appContext ?: return -1
        val displayContext = runCatching {
            baseContext.createPackageContext("com.android.shell", Context.CONTEXT_IGNORE_SECURITY)
        }.getOrDefault(baseContext)

        val displayManager = displayContext.getSystemService(DisplayManager::class.java)
            ?: return -1

        val thread = HandlerThread("AuraVirtualDisplay").apply { start() }
        handlerThread = thread
        val reader = ImageReader.newInstance(displayWidth, displayHeight, PixelFormat.RGBA_8888, 2)
        imageReader = reader

        val primaryFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION

        val vd = runCatching {
            displayManager.createVirtualDisplay(
                "AuraSpaceSandbox",
                displayWidth,
                displayHeight,
                dpi,
                reader.surface,
                primaryFlags,
                null,
                Handler(thread.looper)
            )
        }.getOrElse {
            runCatching {
                displayManager.createVirtualDisplay(
                    "AuraSpaceSandbox",
                    displayWidth,
                    displayHeight,
                    dpi,
                    reader.surface,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
                )
            }.getOrNull()
        }

        virtualDisplay = vd
        currentDisplayId = vd?.display?.displayId ?: -1
        return currentDisplayId
    }

    @Synchronized
    override fun releaseVirtualDisplay() {
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { handlerThread?.quitSafely() }
        handlerThread = null
        currentDisplayId = -1
    }

    override fun getVirtualDisplayId(): Int = currentDisplayId

    override fun launchComponent(componentName: String?): Boolean {
        val clean = componentName?.trim().orEmpty()
        if (!SAFE_COMPONENT_REGEX.matches(clean)) return false
        val args = mutableListOf("am", "start", "-n", clean)
        if (currentDisplayId > 0) {
            args.add("--display")
            args.add(currentDisplayId.toString())
        }
        return runCommand(args).first
    }

    override fun captureScreenJpeg(quality: Int): ByteArray? {
        val q = quality.coerceIn(30, 95)
        val fromReader = captureFromImageReader(q)
        if (fromReader != null && fromReader.isNotEmpty()) return fromReader

        val args = mutableListOf("screencap", "-p")
        if (currentDisplayId > 0) {
            args.add("-d")
            args.add(currentDisplayId.toString())
        }
        val rawPng = runCommandBytes(args) ?: return null
        return runCatching {
            val bmp = BitmapFactory.decodeByteArray(rawPng, 0, rawPng.size) ?: return rawPng
            val scaled = if (bmp.width > 720) {
                val ratio = 720f / bmp.width
                Bitmap.createScaledBitmap(
                    bmp,
                    720,
                    (bmp.height * ratio).toInt().coerceAtLeast(1),
                    true
                ).also { if (it !== bmp) bmp.recycle() }
            } else {
                bmp
            }
            ByteArrayOutputStream().use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, q, out)
                scaled.recycle()
                out.toByteArray()
            }
        }.getOrDefault(rawPng)
    }

    override fun dumpUiHierarchy(): String {
        val tmpPath = "/data/local/tmp/auraspace_ui.xml"
        val (ok, _) = runCommand(listOf("uiautomator", "dump", "--compressed", tmpPath))
        if (!ok) {
            // Retry once without --compressed for older Android / OEM UI automators
            val (retryOk, _) = runCommand(listOf("uiautomator", "dump", tmpPath))
            if (!retryOk) return ""
        }
        val (_, xml) = runCommand(listOf("cat", tmpPath))
        runCommand(listOf("rm", "-f", tmpPath))
        return xml
    }

    override fun injectTap(x: Float, y: Float, durationMs: Int): Boolean {
        val px = ((x.coerceIn(0f, 1000f) / 1000f) * displayWidth).roundToInt()
        val py = ((y.coerceIn(0f, 1000f) / 1000f) * displayHeight).roundToInt()
        val dur = durationMs.coerceIn(45, 2500)
        val args = mutableListOf("input")
        if (currentDisplayId > 0) {
            args.add("-d")
            args.add(currentDisplayId.toString())
        }
        if (dur > 140) {
            args.addAll(listOf("swipe", "$px", "$py", "$px", "$py", "$dur"))
        } else {
            args.addAll(listOf("tap", "$px", "$py"))
        }
        return runCommand(args).first
    }

    override fun injectSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Int): Boolean {
        val sx = ((x1.coerceIn(0f, 1000f) / 1000f) * displayWidth).roundToInt()
        val sy = ((y1.coerceIn(0f, 1000f) / 1000f) * displayHeight).roundToInt()
        val ex = ((x2.coerceIn(0f, 1000f) / 1000f) * displayWidth).roundToInt()
        val ey = ((y2.coerceIn(0f, 1000f) / 1000f) * displayHeight).roundToInt()
        val dur = durationMs.coerceIn(80, 3000)
        val args = mutableListOf("input")
        if (currentDisplayId > 0) {
            args.add("-d")
            args.add(currentDisplayId.toString())
        }
        args.addAll(listOf("swipe", "$sx", "$sy", "$ex", "$ey", "$dur"))
        return runCommand(args).first
    }

    override fun injectText(text: String?): Boolean {
        val cleaned = text.orEmpty()
            .replace("\n", " ")
            .replace("\r", "")
            .filter { it.code in 32..126 }
        if (cleaned.isEmpty()) return false
        // Escape shell metacharacters since Android's `input text` re-parses the argument in sh.
        val escaped = buildString {
            for (ch in cleaned) {
                when (ch) {
                    ' ' -> append("%s")
                    '\\', '"', '\'', '&', '|', ';', '(', ')', '<', '>', '`', '$', '*', '?', '#', '~', '!', '[', ']' -> {
                        append('\\')
                        append(ch)
                    }
                    else -> append(ch)
                }
            }
        }
        val args = mutableListOf("input")
        if (currentDisplayId > 0) {
            args.add("-d")
            args.add(currentDisplayId.toString())
        }
        args.addAll(listOf("text", escaped))
        return runCommand(args).first
    }

    override fun injectKeyEvent(keyCode: Int): Boolean {
        if (keyCode !in 1..300) return false
        val args = mutableListOf("input")
        if (currentDisplayId > 0) {
            args.add("-d")
            args.add(currentDisplayId.toString())
        }
        args.addAll(listOf("keyevent", "$keyCode"))
        return runCommand(args).first
    }

    override fun executeElevatedAction(op: String?, target: String?): Boolean {
        val action = op?.trim()?.lowercase().orEmpty()
        val rawTarget = target?.trim().orEmpty()
        return when (action) {
            "force_stop" -> {
                if (!SAFE_PACKAGE_REGEX.matches(rawTarget)) return false
                runCommand(listOf("am", "force-stop", rawTarget)).first
            }
            "clear_data" -> {
                if (!SAFE_PACKAGE_REGEX.matches(rawTarget)) return false
                runCommand(listOf("pm", "clear", rawTarget)).first
            }
            "open_settings" -> {
                val settingsAction = if (rawTarget.isNotBlank() && SAFE_SETTINGS_ACTION_REGEX.matches(rawTarget)) {
                    rawTarget
                } else {
                    "android.settings.SETTINGS"
                }
                val args = mutableListOf("am", "start", "-a", settingsAction)
                if (currentDisplayId > 0) {
                    args.add("--display")
                    args.add(currentDisplayId.toString())
                }
                runCommand(args).first
            }
            "app_info" -> {
                if (!SAFE_PACKAGE_REGEX.matches(rawTarget)) return false
                val args = mutableListOf(
                    "am", "start",
                    "-a", "android.settings.APPLICATION_DETAILS_SETTINGS",
                    "-d", "package:$rawTarget"
                )
                if (currentDisplayId > 0) {
                    args.add("--display")
                    args.add(currentDisplayId.toString())
                }
                runCommand(args).first
            }
            "install_apk" -> {
                if (!SAFE_APK_PATH_REGEX.matches(rawTarget) || rawTarget.contains("..")) return false
                val file = java.io.File(rawTarget)
                if (!file.exists() || !file.isFile || !file.name.endsWith(".apk", ignoreCase = true)) return false
                runCommand(listOf("pm", "install", "-r", rawTarget)).first
            }
            else -> false
        }
    }

    private fun captureFromImageReader(quality: Int): ByteArray? = runCatching {
        val image = imageReader?.acquireLatestImage() ?: return null
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            if (pixelStride <= 0 || image.width <= 0 || image.height <= 0) return null
            val rowPadding = (rowStride - pixelStride * image.width).coerceAtLeast(0)
            val rawBitmap = Bitmap.createBitmap(
                image.width + rowPadding / pixelStride,
                image.height,
                Bitmap.Config.ARGB_8888
            )
            rawBitmap.copyPixelsFromBuffer(buffer)
            val cropped = Bitmap.createBitmap(rawBitmap, 0, 0, image.width, image.height)
            if (cropped !== rawBitmap) rawBitmap.recycle()
            ByteArrayOutputStream().use { out ->
                cropped.compress(Bitmap.CompressFormat.JPEG, quality, out)
                cropped.recycle()
                out.toByteArray()
            }
        } finally {
            image.close()
        }
    }.getOrNull()

    private fun runCommand(args: List<String>): Pair<Boolean, String> = runCatching {
        val process = ProcessBuilder(args)
            .redirectErrorStream(true)
            .start()
        val output = StringBuilder()
        val readerThread = Thread {
            runCatching {
                process.inputStream.bufferedReader().use { output.append(it.readText()) }
            }
        }.apply { isDaemon = true; start() }
        val finished = waitForWithTimeout(process, 8_000L)
        if (!finished) {
            destroyProcessSafely(process)
            readerThread.join(250L)
            return false to "timeout"
        }
        readerThread.join(500L)
        (process.exitValue() == 0) to output.toString()
    }.getOrDefault(false to "")

    private fun runCommandBytes(args: List<String>): ByteArray? = runCatching {
        val process = ProcessBuilder(args).start()
        var bytes: ByteArray? = null
        val readerThread = Thread {
            runCatching {
                bytes = process.inputStream.use { it.readBytes() }
            }
        }.apply { isDaemon = true; start() }
        // Drain stderr separately so binary stdout stays clean and stderr pipe never deadlocks.
        val errThread = Thread {
            runCatching {
                process.errorStream.use { it.readBytes() }
            }
        }.apply { isDaemon = true; start() }
        val finished = waitForWithTimeout(process, 8_000L)
        if (!finished) {
            destroyProcessSafely(process)
            readerThread.join(250L)
            errThread.join(100L)
            return null
        }
        readerThread.join(500L)
        errThread.join(100L)
        val result = bytes
        if (process.exitValue() == 0 && result != null && result.isNotEmpty()) result else null
    }.getOrNull()

    private fun waitForWithTimeout(process: Process, timeoutMs: Long): Boolean {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            return process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            try {
                process.exitValue()
                return true
            } catch (_: IllegalThreadStateException) {
                Thread.sleep(25L)
            }
        }
        return false
    }

    private fun destroyProcessSafely(process: Process) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            process.destroyForcibly()
        } else {
            process.destroy()
        }
    }

    companion object {
        private val SAFE_COMPONENT_REGEX = Regex("^[a-zA-Z0-9._$]+/[a-zA-Z0-9._$]+$")
        private val SAFE_PACKAGE_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")
        private val SAFE_SETTINGS_ACTION_REGEX = Regex("^android\\.settings\\.[A-Z0-9_]+$")
        private val SAFE_APK_PATH_REGEX = Regex("^(/data/local/tmp|/sdcard|/storage/emulated/0)/[a-zA-Z0-9._/-]+\\.apk$")
    }
}
