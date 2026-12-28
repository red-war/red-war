package com.redwar.flashbrowser

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Lets the game go on while the player is in another app, so that it stays connected.
 *
 * Android freezes apps soon after they are out of sight, unless they have a service with a notification like this one.
 */
class GameService : Service() {
    /** Keeps the device from sleeping when its screen is off, which would stop the game too. */
    private val wakeLock by lazy {
        getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "redwar:game")
            .apply { setReferenceCounted(false) }
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            // With the ID, this does nothing if the player has left again in the meantime.
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, createNotification(), type)
        wakeLock.acquire(MAX_WORK_TIME)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (wakeLock.isHeld) wakeLock.release()
        super.onDestroy()
    }

    private fun createNotification() = NotificationCompat.Builder(this, CHANNEL).run {
        val channel = NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(getString(R.string.background_channel))
            .setShowBadge(false)
            .build()
        NotificationManagerCompat.from(this@GameService).createNotificationChannel(channel)

        val launch = packageManager.getLaunchIntentForPackage(packageName)
        setContentIntent(PendingIntent.getActivity(this@GameService, 0, launch, PendingIntent.FLAG_IMMUTABLE))
        setSmallIcon(R.drawable.ic_star)
        setContentTitle(getString(R.string.background_title))
        setContentText(getString(R.string.background_text))
        setOngoing(true)
        build()
    }

    companion object {
        /** How long the game goes on for without a flow. Afterwards, the player has probably forgotten about it. */
        const val MAX_TIME = 2 * 60 * 60_000L

        /** No flow takes longer than this. */
        private const val MAX_WORK_TIME = 12 * 60 * 60_000L

        private const val ACTION_STOP = "stop"
        private const val CHANNEL = "background"
        private const val NOTIFICATION_ID = 1

        fun start(context: Context) = tryTo {
            ContextCompat.startForegroundService(context, Intent(context, GameService::class.java))
        }

        /** Unlike `stopService`, this is safe even if the service hasn't got to show its notification yet. */
        fun stop(context: Context) = tryTo {
            context.startService(Intent(context, GameService::class.java).setAction(ACTION_STOP))
        }

        /** The system may refuse this to an app that isn't visible. If there was a service, it has ended it by then. */
        private fun tryTo(call: () -> Unit) = try {
            call()
        } catch (e: IllegalStateException) {
            Log.w("GameService", e)
        }
    }
}
