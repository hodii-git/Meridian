package com.meridian.app

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.meridian.core.CandleCache
import java.io.File

/** Keeps backtests running after the app is closed. */
class WorkService : Service() {
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("work", "Backtests", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val note = Notification.Builder(this, "work").setSmallIcon(R.drawable.icon).setContentTitle("Meridian")
            .setContentText("Backtest running").setContentIntent(open).setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(2, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(2, note)
        if (jobs == 0) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } else if (wake?.isHeld != true) wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "meridian:work").apply { acquire() }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        wake?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    /** Lives as long as the process, so a reopened screen finds the running test. */
    companion object {
        @Volatile private var jobs = 0
        private lateinit var app: Context
        private var shared: Backtests? = null
        @Volatile var testing = false
        @Volatile var progress = ""
        @Volatile var percent = 0

        fun cache(context: Context) = CandleCache(File(context.filesDir, "history"))

        @Synchronized
        fun backtests(context: Context): Backtests {
            app = context.applicationContext
            return shared ?: Backtests(Settings(app), cache(app), ::end).also { shared = it }
        }

        @Synchronized
        fun begin(context: Context) {
            app = context.applicationContext
            jobs++
            app.startForegroundService(Intent(app, WorkService::class.java))
        }

        @Synchronized
        fun end() {
            jobs--
            runCatching { app.startService(Intent(app, WorkService::class.java)) }
        }
    }
}
