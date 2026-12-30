package club.vandersluis.filesec

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.core.content.IntentCompat
import androidx.fragment.app.FragmentActivity
import club.vandersluis.filesec.ui.AppModel
import club.vandersluis.filesec.ui.AppRoot

class MainActivity : FragmentActivity() {
    private val model: AppModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(FLAG_SECURE, FLAG_SECURE)
        // Stops other apps from drawing over FileSec to trick taps or read them.
        if (Build.VERSION.SDK_INT >= 31) window.setHideOverlayWindows(true)
        enableEdgeToEdge()
        setContent { AppRoot(model) }
        if (savedInstanceState == null) receive(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
    }

    /** Compose does not redraw while stopped, so hide the old picture until the locked screen is ready. */
    override fun onStop() {
        super.onStop()
        window.decorView.visibility = View.INVISIBLE
    }

    override fun onStart() {
        super.onStart()
        val view = window.decorView
        view.postOnAnimation { view.postOnAnimation { view.visibility = View.VISIBLE } }
    }

    /** System screens often only pause FileSec, so the permission to leave briefly ends here. */
    override fun onResume() {
        super.onResume()
        (application as FileSecApp).autoLock.endBriefExit()
    }

    private fun receive(intent: Intent) {
        val uris = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> return
        }
        // Another app must not be able to make FileSec read its own private files or file:// paths.
        // Android also accepts a user number in front, as in content://0@authority.
        model.incoming = uris.filter { it.scheme == "content" && it.authority?.substringAfterLast('@')?.startsWith(packageName) == false }
    }
}
