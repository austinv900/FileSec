package club.vandersluis.filesec.ui

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import club.vandersluis.filesec.data.Item
import club.vandersluis.filesec.data.OpenVault
import club.vandersluis.filesec.share.ShareRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class ItemAction { SHARE, MOVE_OUT, ALBUM, DELETE }

@Composable
fun ItemActionDialog(model: AppModel, vault: OpenVault, action: ItemAction, items: List<Item>, onClose: (done: Boolean) -> Unit) {
    if (items.isEmpty()) return LaunchedEffect(Unit) { onClose(true) }
    val count = plural(items.size, "item")
    when (action) {
        ItemAction.DELETE -> Ask(
            "Delete $count?", "This cannot be undone. There is no other copy unless you made a backup.", "Delete", { onClose(false) },
        ) {
            onClose(true)
            model.attempt { items.forEach { vault.delete(it) } }
        }
        ItemAction.ALBUM -> AlbumDialog(model, vault, items, onClose)
        ItemAction.MOVE_OUT -> MoveOutDialog(model, vault, items, onClose)
        ItemAction.SHARE -> ShareDialog(model, vault, items, onClose)
    }
}

@Composable
private fun AlbumDialog(model: AppModel, vault: OpenVault, items: List<Item>, onClose: (Boolean) -> Unit) {
    val albums by remember(vault) { vault.dao.albumSummaries() }.collectSafely(emptyList())
    fun choose(albumId: String?) {
        onClose(true)
        model.attempt { vault.dao.moveItems(items.map { it.id }, albumId) }
    }
    AlertDialog(
        onDismissRequest = { onClose(false) },
        title = { Text("Put in album") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                for (album in albums) Text(album.name, Modifier.fillMaxWidth().clickable { choose(album.id) }.padding(vertical = 14.dp))
                Text("No album", Modifier.fillMaxWidth().clickable { choose(null) }.padding(vertical = 14.dp), color = MaterialTheme.colorScheme.secondary)
            }
        },
        confirmButton = { TextButton({ onClose(false) }) { Text("Cancel") } },
    )
}

@Composable
private fun MoveOutDialog(model: AppModel, vault: OpenVault, items: List<Item>, onClose: (Boolean) -> Unit) {
    var original by remember { mutableStateOf(true) }
    var keep by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        val open = model.app.vaults.open.value
        if (tree != null && open != null && !model.app.transfers.export(open, items, tree, remove = !keep)) model.message = AppModel.BUSY
        onClose(tree != null)
    }
    Ask(
        "Move out ${plural(items.size, "item")}?",
        "The files will be decrypted in main storage, where other apps can read them and cloud backup may pick them up.",
        "Move out", { onClose(false) },
        content = {
            Option("Original folder", original) { original = true }
            Option("Choose a folder", !original) { original = false }
            Choice("Keep a copy in the vault", keep) { keep = it }
        },
    ) {
        if (original) {
            if (!model.app.transfers.export(vault, items, null, remove = !keep)) model.message = AppModel.BUSY
            onClose(true)
        } else {
            model.app.autoLock.allowBriefExit()
            picker.launch(null)
        }
    }
}

@Composable
private fun Option(text: String, selected: Boolean, onClick: () -> Unit) =
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onClick)
        Text(text)
    }

@Composable
private fun ShareDialog(model: AppModel, vault: OpenVault, items: List<Item>, onClose: (Boolean) -> Unit) {
    val host = activity
    var clean by remember { mutableStateOf(false) }
    val cleanable = items.count(ShareRegistry::canClean)
    val media = items.count { it.isImage || it.isVideo }
    Ask(
        "Share ${plural(items.size, "item")}?",
        "The app or person you choose gets a normal, unencrypted copy that FileSec cannot take back. The vault copy stays.",
        "Choose app", { onClose(false) },
        content = {
            if (cleanable > 0) {
                Choice("Remove location and other photo details", clean) { clean = it }
                if (clean && cleanable < media) Text(
                    "This works only for JPEG photos. ${plural(media - cleanable, "other photo or video", "other photos and videos")} will keep all details.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                )
            }
        },
    ) {
        model.attempt {
            val intent: Intent = withContext(Dispatchers.IO) { model.app.shares.createIntent(vault, items, clean) }
            model.app.autoLock.allowBriefExit()
            host.startActivity(intent)
        }
        onClose(true)
    }
}
