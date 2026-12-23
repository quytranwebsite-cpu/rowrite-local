package com.local.rowrite.ble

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
import androidx.core.app.ServiceCompat
import com.local.rowrite.MainActivity

/**
 * Keeps the app process (and therefore the BLE connection) alive while the screen is off,
 * like the original app. Shows an ongoing notification while a pad is connected.
 */
class BleForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: "Đang kết nối bảng RoWrite"
        val notification = buildNotification(this, text)
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                } else {
                    0
                }
            )
        } catch (e: Throwable) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    companion object {
        private const val CHANNEL_ID = "rowrite_connection"
        private const val NOTIFICATION_ID = 4201
        private const val EXTRA_TEXT = "text"

        private fun buildNotification(context: Context, text: String): Notification {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Kết nối bảng RoWrite",
                    NotificationManager.IMPORTANCE_LOW
                )
                nm.createNotificationChannel(channel)
            }
            val open = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("QUYTM ROWRITE")
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(open)
                .build()
        }

        fun start(context: Context, text: String) {
            val intent = Intent(context, BleForegroundService::class.java).putExtra(EXTRA_TEXT, text)
            try {
                androidx.core.content.ContextCompat.startForegroundService(context, intent)
            } catch (e: Throwable) {
                // Starting from the background can be refused on Android 12+; the app keeps working in foreground
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, BleForegroundService::class.java))
            } catch (e: Throwable) {
            }
        }
    }
}
