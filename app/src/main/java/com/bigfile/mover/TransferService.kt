package com.bigfile.mover

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import kotlin.concurrent.thread

/** Foreground service: multi-GB transfers keep running with the screen off or the app in the background. */
class TransferService : Service() {
    override fun onBind(i: Intent?): IBinder? = null

    private fun notif(text: String, pct: Int, ongoing: Boolean): Notification {
        val b = Notification.Builder(this, "transfer").setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Big File Mover").setContentText(text).setOngoing(ongoing).setOnlyAlertOnce(true)
        if (ongoing) b.setProgress(100, pct, false)
        return b.build()
    }

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("transfer", "File transfer", NotificationManager.IMPORTANCE_LOW))
        val n = notif("Starting…", 0, true)
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(1, n)
        val mode = i?.getStringExtra("mode") ?: "copy"
        val move = i?.getBooleanExtra("move", false) ?: false
        val verify = i?.getBooleanExtra("verify", true) ?: true
        val split = i?.getBooleanExtra("split", false) ?: false
        val wl = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bigfile:transfer")
        wl.acquire(12L * 60 * 60 * 1000)
        thread {
            var last = 0L
            val tick: () -> Unit = {
                val t = System.currentTimeMillis()
                if (t - last > 1000) {
                    last = t
                    val pct = if (Engine.total > 0) (Engine.done * 100 / Engine.total).toInt() else 0
                    nm.notify(1, notif("${Engine.idx}/${Engine.count} ${Engine.phase}: ${Engine.cur} $pct%", pct, true))
                }
            }
            try {
                if (mode == "merge") Engine.runMerge(this, move, tick) else Engine.runCopy(this, move, verify, split, tick)
            } catch (e: Throwable) {
                Engine.L("❌ Unexpected error: " + e); Engine.running = false; Engine.phase = "done"
            } finally {
                if (wl.isHeld) wl.release()
                stopForeground(STOP_FOREGROUND_REMOVE)
                nm.notify(2, notif("Finished - open the app for details", 100, false))
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }
}
