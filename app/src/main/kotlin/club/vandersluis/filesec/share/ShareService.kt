package club.vandersluis.filesec.share

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import club.vandersluis.filesec.FileSecApp
import club.vandersluis.filesec.R
import club.vandersluis.filesec.transfer.TransferService

/** Keeps shared files readable until the user stops sharing or nothing has read them for a while. */
class ShareService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val shares get() = (application as FileSecApp).shares

    private val checkIdle = object : Runnable {
        override fun run() {
            if (shares.count.value == 0 || SystemClock.elapsedRealtime() - shares.lastReadAt >= IDLE_MS) stopSelf()
            else handler.postDelayed(this, 15_000)
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(ID, notification(), FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        handler.removeCallbacks(checkIdle)
        if (intent?.action == ACTION_STOP) stopSelf() else handler.postDelayed(checkIdle, 15_000)
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) = stopSelf()

    override fun onDestroy() {
        handler.removeCallbacks(checkIdle)
        shares.stopAll()
    }

    private fun notification(): Notification {
        TransferService.createChannel(this, CHANNEL, "Sharing")
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ShareService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_lock)
            .setContentTitle("Sharing files")
            .setContentText("The app you chose can read them until you stop.")
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop sharing", stop).build())
            .build()
    }

    companion object {
        private const val ID = 2
        private const val CHANNEL = "sharing"
        private const val ACTION_STOP = "stop"
        private const val IDLE_MS = 10 * 60 * 1000L

        fun start(context: Context) {
            context.startForegroundService(Intent(context, ShareService::class.java))
        }
    }
}
