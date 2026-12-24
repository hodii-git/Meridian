package com.meridian.app

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.meridian.core.Engine
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class BotService : Service() {
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private var job: ScheduledFuture<*>? = null
    private var engine: Engine? = null
    private var wake: PowerManager.WakeLock? = null
    private var failures = 0
    private val settings by lazy { Settings(this) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        foreground("Starting")
        when (intent?.action) {
            "STOP" -> { shutdown("Stopped. Stops stay on Binance, positions stay open."); return START_NOT_STICKY }
            "KILL" -> {
                settings.state().put("halted", "Kill switch")
                job?.cancel(false)
                worker.execute {
                    try { (engine ?: settings.engine(settings::log)).kill(); settings.log("Kill switch done. Confirm on Binance.") }
                    catch (e: Exception) { settings.log("KILL FAILED: ${e.message}. Close positions in Binance now.") }
                    // Keep looping: the engine retries the flatten while halted
                    start()
                }
            }
            "START" -> start()
            else -> if (settings.running) start() else { shutdown("Idle"); return START_NOT_STICKY }
        }
        return START_STICKY
    }

    @Synchronized
    private fun start() {
        job?.cancel(false)
        settings.running = true
        if (wake?.isHeld != true) wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "meridian:bot").apply { acquire() }
        job = worker.scheduleWithFixedDelay({
            try {
                val e = engine ?: settings.engine(settings::log).also { engine = it }
                update("${if (settings.live) "LIVE" else "TESTNET"} | ${e.cycle()}")
                failures = 0
            } catch (ex: Exception) {
                failures++
                update("Connection problem ($failures): ${ex.message}")
                if (failures == 1 || failures % 15 == 0) settings.log("Cycle failed: ${ex.message}")
            }
        }, 0, 20, TimeUnit.SECONDS)
    }

    private fun shutdown(status: String) {
        settings.running = false
        job?.cancel(false)
        settings.store.put("status", status)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun notification(text: String): Notification {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("bot", "Bot status", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "bot").setSmallIcon(R.drawable.icon).setContentTitle("Meridian")
            .setContentText(text).setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).build()
    }

    private fun foreground(text: String) {
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, notification(text), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(1, notification(text))
    }

    private fun update(text: String) {
        settings.store.put("status", text)
        getSystemService(NotificationManager::class.java).notify(1, notification(text))
    }

    override fun onDestroy() {
        wake?.takeIf { it.isHeld }?.release()
        worker.shutdown()
        super.onDestroy()
    }
}
