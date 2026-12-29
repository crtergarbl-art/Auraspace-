package com.auraspace.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import com.auraspace.app.model.EngineSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlin.math.abs

data class VaultStats(
    val savedCount: Int = 0,
    val diskUsageKb: Long = 0L,
    val usedThisMinute: Int = 0,
    val maxPerMinute: Int = 1,
    val nextSlotSeconds: Int = 0,
    val retentionMinutes: Int = 120,
    val totalSkippedUnchanged: Int = 0,
    val totalSkippedRateLimit: Int = 0,
    val estimatedTokensSaved: Int = 0
)

sealed interface CaptureDecision {
    data class Captured(
        val bytes: ByteArray,
        val filePath: String,
        val diffPercent: Float,
        val isFirstForAgent: Boolean
    ) : CaptureDecision

    data class SkippedUnchanged(val diffPercent: Float) : CaptureDecision
    data class SkippedRateLimit(val retryInSeconds: Int) : CaptureDecision
    data object Failed : CaptureDecision
}

class ScreenshotVaultManager(context: Context) {

    private val screenshotsDir = File(context.cacheDir, "auraspace_screenshots").apply { mkdirs() }
    private val baselinesDir = File(context.cacheDir, "auraspace_baselines").apply { mkdirs() }

    private val captureTimestamps = ArrayDeque<Long>()
    private val lastThumbnailsByAgent = HashMap<String, IntArray>()
    private val lock = Any()

    private val _stats = MutableStateFlow(VaultStats())
    val stats: StateFlow<VaultStats> = _stats.asStateFlow()

    private var skippedUnchanged = 0
    private var skippedRateLimit = 0

    fun purgeExpired(settings: EngineSettings) {
        val now = System.currentTimeMillis()
        val maxAgeMs = settings.screenshotRetentionMinutes.coerceIn(1, 10_080) * 60_000L
        synchronized(lock) {
            screenshotsDir.listFiles()?.forEach { file ->
                if (file.isFile && (now - file.lastModified()) > maxAgeMs) {
                    runCatching { file.delete() }
                }
            }
            pruneWindowLocked(now)
            refreshStatsLocked(settings, now)
        }
    }

    fun purgeAllScreenshots(settings: EngineSettings) {
        synchronized(lock) {
            screenshotsDir.listFiles()?.forEach { file ->
                if (file.isFile) runCatching { file.delete() }
            }
            captureTimestamps.clear()
            lastThumbnailsByAgent.clear()
            refreshStatsLocked(settings, System.currentTimeMillis())
        }
    }

    fun canCaptureNow(settings: EngineSettings): Pair<Boolean, Int> {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            pruneWindowLocked(now)
            val maxPerMin = settings.maxScreenshotsPerMinute.coerceIn(1, 60)
            if (captureTimestamps.size < maxPerMin) return true to 0
            val oldest = captureTimestamps.first()
            val retrySec = (((oldest + 60_000L) - now) / 1000L).toInt().coerceAtLeast(1)
            return false to retrySec
        }
    }

    /**
     * Evaluates rate limit + perceptual change detection before allowing a screenshot
     * to be persisted and sent to the AI model.
     */
    suspend fun evaluateAndCapture(
        agentKey: String,
        settings: EngineSettings,
        forceExactMoment: Boolean = false,
        captureFn: suspend () -> ByteArray?
    ): CaptureDecision {
        purgeExpired(settings)
        val (allowed, retrySec) = canCaptureNow(settings)
        if (!allowed) {
            synchronized(lock) {
                skippedRateLimit++
                refreshStatsLocked(settings, System.currentTimeMillis())
            }
            return CaptureDecision.SkippedRateLimit(retrySec)
        }

        val rawBytes = captureFn() ?: return CaptureDecision.Failed
        val bitmap = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size)
            ?: return CaptureDecision.Failed
        val thumb = toLumaThumbnail(bitmap)
        bitmap.recycle()

        val previousThumb = synchronized(lock) { lastThumbnailsByAgent[agentKey] }
        val isFirst = previousThumb == null
        val diffPercent = if (previousThumb != null) computeDiffPercent(previousThumb, thumb) else 100f

        if (!forceExactMoment && settings.changeDetectionEnabled && !isFirst && diffPercent < settings.changeThresholdPercent) {
            synchronized(lock) {
                skippedUnchanged++
                refreshStatsLocked(settings, System.currentTimeMillis())
            }
            return CaptureDecision.SkippedUnchanged(diffPercent)
        }

        val now = System.currentTimeMillis()
        val fileName = "shot_${now}_${UUID.randomUUID().toString().take(6)}.jpg"
        val outFile = safeChild(screenshotsDir, fileName)
        runCatching {
            FileOutputStream(outFile).use { it.write(rawBytes) }
        }

        synchronized(lock) {
            captureTimestamps.addLast(now)
            lastThumbnailsByAgent[agentKey] = thumb
            refreshStatsLocked(settings, now)
        }

        return CaptureDecision.Captured(
            bytes = rawBytes,
            filePath = outFile.absolutePath,
            diffPercent = diffPercent,
            isFirstForAgent = isFirst
        )
    }

    fun saveBaselineImage(targetId: String, bytes: ByteArray): String? = runCatching {
        val safeName = "baseline_${targetId.replace(Regex("[^a-zA-Z0-9_-]"), "_")}_${System.currentTimeMillis()}.jpg"
        val outFile = safeChild(baselinesDir, safeName)
        FileOutputStream(outFile).use { it.write(bytes) }
        outFile.absolutePath
    }.getOrNull()

    fun deleteFileIfConfined(path: String) {
        if (path.isBlank()) return
        val file = File(path)
        val canonical = runCatching { file.canonicalPath }.getOrNull() ?: return
        val inShots = canonical.startsWith(screenshotsDir.canonicalPath + File.separator)
        val inBases = canonical.startsWith(baselinesDir.canonicalPath + File.separator)
        if (inShots || inBases) {
            runCatching { file.delete() }
        }
    }

    fun compareWithBaseline(baselinePath: String, currentBytes: ByteArray): Pair<Float, String>? = runCatching {
        val baseBmp = BitmapFactory.decodeFile(baselinePath) ?: return null
        val currBmp = BitmapFactory.decodeByteArray(currentBytes, 0, currentBytes.size) ?: run {
            baseBmp.recycle()
            return null
        }

        val w = 144
        val h = 256
        val baseScaled = Bitmap.createScaledBitmap(baseBmp, w, h, true)
        val currScaled = Bitmap.createScaledBitmap(currBmp, w, h, true)
        baseBmp.recycle()
        currBmp.recycle()

        val diffBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        var changedPixels = 0
        val totalPixels = w * h

        for (y in 0 until h) {
            for (x in 0 until w) {
                val p1 = baseScaled.getPixel(x, y)
                val p2 = currScaled.getPixel(x, y)
                val delta = abs(Color.red(p1) - Color.red(p2)) +
                    abs(Color.green(p1) - Color.green(p2)) +
                    abs(Color.blue(p1) - Color.blue(p2))
                if (delta > 42) {
                    changedPixels++
                    diffBmp.setPixel(x, y, Color.argb(255, 255, 90, 101))
                } else {
                    val gray = (Color.red(p2) * 0.299f + Color.green(p2) * 0.587f + Color.blue(p2) * 0.114f).toInt() / 2
                    diffBmp.setPixel(x, y, Color.argb(255, gray, gray, gray))
                }
            }
        }
        baseScaled.recycle()
        currScaled.recycle()

        val diffPercent = (changedPixels.toFloat() / totalPixels.toFloat()) * 100f
        val diffFile = safeChild(screenshotsDir, "diff_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}.jpg")
        FileOutputStream(diffFile).use { out ->
            diffBmp.compress(Bitmap.CompressFormat.JPEG, 78, out)
        }
        diffBmp.recycle()

        diffPercent to diffFile.absolutePath
    }.getOrNull()

    fun refreshStats(settings: EngineSettings) {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            pruneWindowLocked(now)
            refreshStatsLocked(settings, now)
        }
    }

    private fun pruneWindowLocked(now: Long) {
        while (captureTimestamps.isNotEmpty() && (now - captureTimestamps.first()) >= 60_000L) {
            captureTimestamps.removeFirst()
        }
    }

    private fun refreshStatsLocked(settings: EngineSettings, now: Long) {
        val files = screenshotsDir.listFiles()?.filter { it.isFile }.orEmpty()
        val totalBytes = files.sumOf { it.length() }
        val maxPerMin = settings.maxScreenshotsPerMinute.coerceIn(1, 60)
        val nextSlotSec = if (captureTimestamps.size >= maxPerMin && captureTimestamps.isNotEmpty()) {
            (((captureTimestamps.first() + 60_000L) - now) / 1000L).toInt().coerceAtLeast(1)
        } else {
            0
        }
        val skipped = skippedUnchanged + skippedRateLimit
        _stats.value = VaultStats(
            savedCount = files.size,
            diskUsageKb = (totalBytes / 1024L),
            usedThisMinute = captureTimestamps.size,
            maxPerMinute = maxPerMin,
            nextSlotSeconds = nextSlotSec,
            retentionMinutes = settings.screenshotRetentionMinutes,
            totalSkippedUnchanged = skippedUnchanged,
            totalSkippedRateLimit = skippedRateLimit,
            estimatedTokensSaved = skipped * 1000
        )
    }

    private fun safeChild(baseDir: File, fileName: String): File {
        val candidate = File(baseDir, fileName)
        val baseCanonical = baseDir.canonicalPath + File.separator
        require(candidate.canonicalPath.startsWith(baseCanonical)) {
            "Invalid screenshot path"
        }
        return candidate
    }

    private fun toLumaThumbnail(src: Bitmap): IntArray {
        val scaled = Bitmap.createScaledBitmap(src, THUMB_W, THUMB_H, true)
        val out = IntArray(THUMB_W * THUMB_H)
        for (y in 0 until THUMB_H) {
            for (x in 0 until THUMB_W) {
                val p = scaled.getPixel(x, y)
                out[y * THUMB_W + x] = (
                    (Color.red(p) * 30 + Color.green(p) * 59 + Color.blue(p) * 11) / 100
                )
            }
        }
        if (scaled !== src) {
            scaled.recycle()
        }
        return out
    }

    private fun computeDiffPercent(a: IntArray, b: IntArray): Float {
        if (a.size != b.size || a.isEmpty()) return 100f
        var changed = 0
        for (i in a.indices) {
            if (abs(a[i] - b[i]) > 14) changed++
        }
        return (changed.toFloat() / a.size.toFloat()) * 100f
    }

    companion object {
        private const val THUMB_W = 48
        private const val THUMB_H = 84
    }
}
