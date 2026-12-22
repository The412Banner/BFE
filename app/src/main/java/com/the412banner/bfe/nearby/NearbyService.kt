package com.the412banner.bfe.nearby

import com.the412banner.bfe.i18n.L
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import com.the412banner.bfe.R

/**
 * Keeps this device awake and reachable while a paired device copies from or to it, so the copy goes on
 * with the screen off. Starts with the first file and stops itself shortly after the last one.
 */
class NearbyService : Service() {
    companion object {
        private const val CHANNEL_ID = "nearby_channel"
        private const val NOTIFICATION_ID = 9021
        private const val ACTION_STOP = "com.the412banner.bfe.nearby.STOP"

        fun start(ctx: Context) {
            val i = Intent(ctx, NearbyService::class.java)
            runCatching { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i) else ctx.startService(i) }
                .onFailure { Log.w("BFE_NEARBY", "Couldn't start the service", it) }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var wifi: WifiManager.WifiLock? = null
    private var wake: PowerManager.WakeLock? = null
    private val check = object : Runnable {
        override fun run() {
            if (!NearbyManager.isBusy()) { stopSelf(); return }
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, notification())
            main.postDelayed(this, 5_000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onCreate() {
        super.onCreate()
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, L("Nearby devices"), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
        )
        wifi = runCatching {
            (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "bfe:nearby").apply { setReferenceCounted(false); acquire() }
        }.getOrNull()
        wake = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bfe:nearby")
            .apply { setReferenceCounted(false); acquire() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(NOTIFICATION_ID, notification())
        if (intent?.action == ACTION_STOP) { NearbyManager.setEnabled(false); stopSelf(); return START_NOT_STICKY }
        main.removeCallbacks(check)
        main.postDelayed(check, 2_000)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        main.removeCallbacks(check)
        wifi?.let { runCatching { it.release() } }
        wake?.let { runCatching { it.release() } }
        super.onDestroy()
    }

    private fun notification(): Notification {
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val stop = PendingIntent.getService(this, 1, Intent(this, NearbyService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val who = NearbyManager.state.value.sending
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_server)
            .setContentTitle(L("Nearby devices"))
            .setContentText(if (who.isEmpty()) L("Copying files") else L("Copying files with %1\$s", who.joinToString()))
            .setOngoing(true).setOnlyAlertOnce(true)
            .apply { if (open != null) setContentIntent(open) }
            .addAction(Notification.Action.Builder(null, L("Turn off"), stop).build())
            .build()
    }
}
