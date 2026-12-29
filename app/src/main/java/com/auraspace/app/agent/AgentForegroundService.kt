package com.auraspace.app.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.auraspace.app.AuraApplication
import com.auraspace.app.MainActivity
import com.example.R

class AgentForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                (application as? AuraApplication)?.orchestrator?.stopAllSessions(saveReport = true)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                (application as? AuraApplication)?.orchestrator?.pauseAllSessions()
                return START_NOT_STICKY
            }
            ACTION_RESUME -> {
                (application as? AuraApplication)?.orchestrator?.resumeAllSessions()
                return START_NOT_STICKY
            }
            ACTION_UPDATE -> {
                val target = intent.getStringExtra(EXTRA_TARGET).orEmpty().ifBlank { "Sandbox" }
                val status = intent.getStringExtra(EXTRA_STATUS).orEmpty().ifBlank { "Running..." }
                val isPaused = intent.getBooleanExtra(EXTRA_IS_PAUSED, false)
                val nm = getSystemService(NotificationManager::class.java)
                nm?.notify(NOTIFICATION_ID, buildNotification(target, status, isPaused))
            }
            else -> {
                val target = intent?.getStringExtra(EXTRA_TARGET).orEmpty().ifBlank { "Sandbox" }
                val status = intent?.getStringExtra(EXTRA_STATUS).orEmpty().ifBlank { "Agent active" }
                val isPaused = intent?.getBooleanExtra(EXTRA_IS_PAUSED, false) ?: false
                val notification = buildNotification(target, status, isPaused)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                isForegroundActive = true
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15+ enforces a 6-hour daily timeout for dataSync foreground services.
        (application as? AuraApplication)?.orchestrator?.stopAllSessions(saveReport = true)
        isForegroundActive = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    override fun onDestroy() {
        isForegroundActive = false
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_desc)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(target: String, status: String, isPaused: Boolean): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val toggleActionIntent = PendingIntent.getService(
            this,
            if (isPaused) 2 else 3,
            Intent(this, AgentForegroundService::class.java).setAction(
                if (isPaused) ACTION_RESUME else ACTION_PAUSE
            ),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AgentForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_auraspace)
            .setContentTitle("AuraSpace AI • $target")
            .setContentText(status)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(
                if (isPaused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause,
                getString(if (isPaused) R.string.action_resume_ai else R.string.action_pause_ai),
                toggleActionIntent
            )
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.action_stop_ai),
                stopIntent
            )
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "auraspace_agent_channel"
        private const val NOTIFICATION_ID = 1007
        private const val ACTION_START = "com.auraspace.app.action.START"
        private const val ACTION_UPDATE = "com.auraspace.app.action.UPDATE"
        private const val ACTION_PAUSE = "com.auraspace.app.action.PAUSE"
        private const val ACTION_RESUME = "com.auraspace.app.action.RESUME"
        private const val ACTION_STOP = "com.auraspace.app.action.STOP"
        private const val EXTRA_TARGET = "extra_target"
        private const val EXTRA_STATUS = "extra_status"
        private const val EXTRA_IS_PAUSED = "extra_is_paused"

        @Volatile
        private var isForegroundActive: Boolean = false

        fun startOrUpdate(context: Context, target: String, status: String, isPaused: Boolean = false) {
            if (isForegroundActive) {
                updateStatus(context, target, status, isPaused)
            } else {
                start(context, target, status, isPaused)
            }
        }

        fun start(context: Context, target: String, status: String, isPaused: Boolean = false) {
            val intent = Intent(context, AgentForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TARGET, target)
                putExtra(EXTRA_STATUS, status)
                putExtra(EXTRA_IS_PAUSED, isPaused)
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun updateStatus(context: Context, target: String, status: String, isPaused: Boolean = false) {
            val intent = Intent(context, AgentForegroundService::class.java).apply {
                action = ACTION_UPDATE
                putExtra(EXTRA_TARGET, target)
                putExtra(EXTRA_STATUS, status)
                putExtra(EXTRA_IS_PAUSED, isPaused)
            }
            val updated = runCatching { context.startService(intent) }.isSuccess
            if (!updated) {
                isForegroundActive = false
            }
        }

        fun stop(context: Context) {
            isForegroundActive = false
            runCatching {
                context.stopService(Intent(context, AgentForegroundService::class.java))
            }
        }
    }
}
