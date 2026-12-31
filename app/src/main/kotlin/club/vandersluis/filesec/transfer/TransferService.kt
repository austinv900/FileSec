package club.vandersluis.filesec.transfer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
import club.vandersluis.filesec.FileSecApp
import club.vandersluis.filesec.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Keeps a transfer running in the background. Its notification never names a file. */
class TransferService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val transfers get() = (application as FileSecApp).transfers

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(ID, notification(transfers.progress.value), FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (intent?.action == ACTION_CANCEL) transfers.cancel()
        scope.launch {
            transfers.progress.transformWhile { emit(it); it != null }.collect {
                if (it == null) stopSelf(startId)
                else {
                    getSystemService(NotificationManager::class.java).notify(ID, notification(it))
                    delay(500)
                }
            }
        }
        return START_NOT_STICKY
    }

    /** Android 15 limits how long this kind of service may run per day. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        transfers.cancel()
        stopSelf()
    }

    override fun onDestroy() = scope.cancel()

    private fun notification(progress: Progress?): Notification {
        createChannel(this, CHANNEL, "Transfers")
        val cancel = PendingIntent.getService(
            this, 0, Intent(this, TransferService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_lock)
            .setContentTitle(progress?.title ?: "Finishing")
            .setContentText(progress?.takeIf { it.total > 1 }?.let { "${it.done + 1} of ${it.total}" })
            .apply {
                if (progress != null) setProgress(1000, ((progress.done + progress.fraction) / progress.total * 1000).toInt(), false)
            }
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .apply { if (progress?.stoppable != false) addAction(Notification.Action.Builder(null, "Stop", cancel).build()) }
            .build()
    }

    companion object {
        private const val ID = 1
        private const val CHANNEL = "transfers"
        private const val ACTION_CANCEL = "cancel"

        fun start(context: Context) {
            context.startForegroundService(Intent(context, TransferService::class.java))
        }

        fun createChannel(context: Context, id: String, name: String) {
            context.getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel(id, name, NotificationManager.IMPORTANCE_LOW))
        }
    }
}
