package com.morsen.ts3xclient

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.morsen.ts3xclient.protocol.ScreenShareOptions

/** Android 14+ requires this foreground service before consuming a projection consent token. */
class ScreenShareService : Service() {
    private var captureTicket: String? = null
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val controller = VoiceSession.backend(this).screenSharing
        if (intent?.action == STOP) {
            controller.stopPublishing(); stopSelf(); return START_NOT_STICKY
        }
        val ticket = intent?.getStringExtra(TICKET)
        val data = if (Build.VERSION.SDK_INT >= 33) intent?.getParcelableExtra(DATA, Intent::class.java)
            else @Suppress("DEPRECATION") (intent?.getParcelableExtra(DATA) as? Intent)
        val options = ticket?.let(controller::captureOptions)
        if (ticket == null || options == null) { stopSelf(); return START_NOT_STICKY }
        val camera = options.source == ScreenShareOptions.Source.CAMERA
        if (!camera && data == null) { controller.cancelCapture(ticket); stopSelf(); return START_NOT_STICKY }
        captureTicket = ticket
        try {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL,
                getString(R.string.screen_share), NotificationManager.IMPORTANCE_LOW))
            val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val stop = PendingIntent.getService(this, 1, Intent(this, ScreenShareService::class.java).setAction(STOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val notification = NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_slideshow)
                .setContentTitle(getString(if (camera) R.string.stream_camera_active else R.string.screen_sharing_active))
                .setContentText(getString(if (camera) R.string.stream_camera_notification else R.string.screen_sharing_notification))
                .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
                .addAction(0, getString(R.string.screen_share_stop), stop).build()
            if (camera && Build.VERSION.SDK_INT >= 30) {
                val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                    (if (options.captureAudio) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
                startForeground(NOTIFICATION, notification, types)
            } else if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION, notification,
                    if (camera) ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else startForeground(NOTIFICATION, notification)
            controller.startCapture(ticket, data)
        } catch (error: Exception) {
            controller.captureFailed(ticket, error); stopSelf()
        }
        return START_NOT_STICKY // Projection consent is never replayed after process death.
    }
    override fun onDestroy() {
        VoiceSession.backend(this).screenSharing.projectionServiceStopped(captureTicket)
        super.onDestroy()
    }
    companion object {
        private const val CHANNEL = "screen_share"
        private const val NOTIFICATION = 3462
        const val STOP = "com.morsen.ts3xclient.STOP_SCREEN_SHARE"
        const val TICKET = "capture_ticket"
        const val DATA = "projection_data"
    }
}
