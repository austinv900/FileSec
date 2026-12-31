package club.vandersluis.filesec.ui

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import club.vandersluis.filesec.FileSecApp
import club.vandersluis.filesec.data.OpenVault
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

sealed interface Screen {
    data object Home : Screen
    /** A null album means everything. */
    data class Items(val albumId: String?) : Screen
    data class Viewer(val albumId: String?, val itemId: String) : Screen
    data class Picker(val albumId: String?) : Screen
    data class Camera(val albumId: String?) : Screen
    data object Settings : Screen
}

class AppModel(application: Application) : AndroidViewModel(application) {
    val app = application as FileSecApp
    val stack = mutableStateListOf<Screen>(Screen.Home)

    /** Files another app sent through the share sheet, waiting for the vault to open. */
    var incoming by mutableStateOf<List<Uri>>(emptyList())
    var message by mutableStateOf<String?>(null)

    init {
        viewModelScope.launch {
            app.vaults.open.collect { vault ->
                if (vault == null) resetNavigation() else attempt { app.transfers.removeLeftovers(vault) }
            }
        }
    }

    fun open(screen: Screen) { stack.add(screen) }

    fun back() { if (stack.size > 1) stack.removeAt(stack.lastIndex) }

    private fun resetNavigation() {
        stack.clear()
        stack.add(Screen.Home)
        message = null
    }

    /** Runs [block] and shows any failure as a message. */
    fun attempt(block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Locking closes the vault under running work, which is not worth reporting.
                if (app.vaults.config.value == null || app.vaults.open.value != null) message = e.message ?: "Something went wrong"
            }
        }
    }

    fun import(vault: OpenVault, uris: List<Uri>, albumId: String?) {
        if (uris.isNotEmpty() && !app.transfers.import(vault, uris, albumId)) message = BUSY
    }

    companion object {
        const val BUSY = "Another transfer is still running. Try again when it finishes."
    }
}
