package com.jarvis.companion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log

/**
 * Foreground service for JARVIS background presence.
 *
 * IMPORTANT ANDROID LIMITATIONS (Android 14/15):
 * - Microphone foregroundServiceType allows holding the mic only while the service
 *   is started by an explicit user action and the user is informed via notification.
 * - True always-on wake-word ("Hey JARVIS") requires an on-device engine
 *   (Vosk / Porcupine / openWakeWord). Continuous cloud STT from background is
 *   restricted and battery-intensive; we do not do it.
 * - Force-stop or aggressive OEM battery optimizers will kill the service.
 * - This service provides a persistent notification and optional listen mode
 *   that the user must explicitly start.
 */
class JarvisService : Service() {

    companion object {
        const val CHANNEL_ID = "jarvis_channel"
        const val NOTIF_ID = 1001
        const val ACTION_STOP = "com.jarvis.companion.STOP"
        const val ACTION_START_LISTEN = "com.jarvis.companion.START_LISTEN"
        const val ACTION_STOP_LISTEN = "com.jarvis.companion.STOP_LISTEN"
        private const val TAG = "JarvisService"
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var listening = false

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "JARVIS::BgWakeLock").apply {
            setReferenceCounted(false)
        }
        Log.i(TAG, "JarvisService created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                Log.i(TAG, "Stop action received")
                listening = false
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START_LISTEN -> {
                listening = true
                acquireWakeLock()
                val notification = buildNotification(
                    "JARVIS Listening",
                    "Background mode ON • Tap to open • Say commands after opening app"
                )
                startForeground(NOTIF_ID, notification)
                Log.i(TAG, "Listen mode started (user-initiated)")
                return START_STICKY
            }
            ACTION_STOP_LISTEN -> {
                listening = false
                val notification = buildNotification(
                    "JARVIS active",
                    "Background ready • Open app to speak"
                )
                startForeground(NOTIF_ID, notification)
                Log.i(TAG, "Listen mode stopped")
                return START_STICKY
            }
            else -> {
                // Default start – notification only, no continuous mic
                acquireWakeLock()
                val notification = buildNotification(
                    "JARVIS active",
                    "Background ready • Open app to speak"
                )
                startForeground(NOTIF_ID, notification)
                Log.i(TAG, "Foreground service started with wake lock")
                return START_STICKY
            }
        }
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld != true) {
                // 10 min max; refresh as needed
                wakeLock?.acquire(10 * 60 * 1000L)
                Log.i(TAG, "WakeLock acquired")
            }
        } catch (e: Exception) {
            Log.e(TAG, "WakeLock acquire failed", e)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
                Log.i(TAG, "WakeLock released")
            }
        } catch (e: Exception) {
            Log.e(TAG, "WakeLock release failed", e)
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "JARVIS Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps JARVIS running in background"
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(title: String, text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, JarvisService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        return builder
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPending)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
        Log.i(TAG, "JarvisService destroyed")
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
