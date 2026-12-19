package oukki.nyx.adb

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
import android.os.PowerManager
import android.util.Log

/**
 * Foreground service + timed partial wakelock while the terminal shell is open.
 *
 * START_NOT_STICKY: if the process is killed, do NOT resurrect a headless service
 * holding a wakelock with nobody to stop it.
 */
class TerminalKeepAliveService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelfSafe()
                return START_NOT_STICKY
            }
        }
        startAsForeground()
        acquireWakeLock()
        // If system kills us, do not auto-restart without the terminal UI.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    private fun startAsForeground() {
        ensureChannel()
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, TerminalActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.fgs_title))
            .setContentText(getString(R.string.fgs_text))
            .setSmallIcon(android.R.drawable.ic_lock_power_off)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIF_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.fgs_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.fgs_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        try {
            val pm = getSystemService(PowerManager::class.java) ?: return
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "NyxADB:TerminalShell"
            ).also {
                it.setReferenceCounted(false)
                // Hard cap: even if stop is missed, device can sleep after 6 hours
                it.acquire(WAKELOCK_TIMEOUT_MS)
            }
        } catch (e: Exception) {
            Log.e(TAG, "wakelock", e)
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun stopSelfSafe() {
        releaseWakeLock()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf()
    }

    companion object {
        private const val TAG = "NyxADB"
        private const val CHANNEL_ID = "nyx_terminal_keepalive"
        private const val NOTIF_ID = 42
        private const val WAKELOCK_TIMEOUT_MS = 6L * 60L * 60L * 1000L // 6 hours
        const val ACTION_STOP = "oukki.nyx.adb.STOP_KEEPALIVE"

        fun start(context: Context) {
            val i = Intent(context, TerminalKeepAliveService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(i)
                } else {
                    context.startService(i)
                }
            } catch (e: Exception) {
                Log.e(TAG, "start FGS", e)
            }
        }

        fun stop(context: Context) {
            try {
                context.startService(
                    Intent(context, TerminalKeepAliveService::class.java).setAction(ACTION_STOP)
                )
            } catch (_: Exception) {
                try {
                    context.stopService(Intent(context, TerminalKeepAliveService::class.java))
                } catch (_: Exception) {
                }
            }
        }
    }
}
