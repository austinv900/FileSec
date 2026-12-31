package club.vandersluis.filesec.security

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Locks when the app leaves the screen, after the delay chosen in settings. */
class AutoLock(context: Context, scope: CoroutineScope, private val vaults: VaultManager, private val onLock: () -> Unit) : DefaultLifecycleObserver {
    private val handler = Handler(Looper.getMainLooper())
    private var graceUntil = 0L
    private var lockAt = 0L
    private var hidden = false

    /** Tests turn this off to use the vault without showing the app. */
    @VisibleForTesting var lockWhenHidden = true

    init {
        // Checking a PIN or restoring a backup can finish after the user has already left.
        scope.launch {
            vaults.open.collect { if (it != null && hidden && lockAt == 0L && lockWhenHidden) lockNow() }
        }
        ProcessLifecycleOwner.get().lifecycle.addObserver(this)
        context.registerReceiver(
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    graceUntil = 0
                    if (delayMs() == 0L) lockNow()
                }
            },
            IntentFilter(Intent.ACTION_SCREEN_OFF),
        )
    }

    /** Call before opening a system screen such as a file picker, so that it does not lock the vault. */
    fun allowBriefExit() {
        graceUntil = SystemClock.elapsedRealtime() + GRACE_MS
    }

    /** Call when FileSec is in front again. */
    fun endBriefExit() { graceUntil = 0 }

    fun lockNow() {
        handler.removeCallbacksAndMessages(null)
        lockAt = 0
        vaults.lock()
        onLock()
    }

    override fun onStop(owner: LifecycleOwner) {
        hidden = true
        val now = SystemClock.elapsedRealtime()
        val wait = maxOf(graceUntil - now, delayMs())
        if (wait <= 0) return lockNow()
        lockAt = now + wait
        handler.postDelayed(::lockNow, wait)
    }

    override fun onStart(owner: LifecycleOwner) {
        hidden = false
        handler.removeCallbacksAndMessages(null)
        graceUntil = 0
        // The timer does not run while Android has the app frozen, so check the time as well.
        if (lockAt != 0L && SystemClock.elapsedRealtime() >= lockAt) lockNow()
        lockAt = 0
    }

    private fun delayMs() = (vaults.config.value?.lockDelaySeconds ?: 0) * 1000L

    private companion object {
        const val GRACE_MS = 5 * 60 * 1000L
    }
}
