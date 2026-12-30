package club.vandersluis.filesec.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import club.vandersluis.filesec.R
import club.vandersluis.filesec.core.VaultCipher
import club.vandersluis.filesec.data.Album
import club.vandersluis.filesec.data.OpenVault
import club.vandersluis.filesec.media.VaultThumb
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch

/** A query on a vault that has just been locked fails; keep the last value until the screen goes away. */
@Composable
fun <T> Flow<T>.collectSafely(initial: T): State<T> = remember(this) { catch { } }.collectAsState(initial)

@Composable
fun HomeScreen(model: AppModel, vault: OpenVault) {
    val albums by remember(vault) { vault.dao.albumSummaries() }.collectSafely(emptyList())
    val items by remember(vault) { vault.dao.allItems() }.collectSafely(null)
    var naming by remember { mutableStateOf(false) }

    Page(
        "FileSec", onBack = null,
        actions = {
            IconAction(R.drawable.ic_settings, "Settings") { model.open(Screen.Settings) }
            IconAction(R.drawable.ic_lock, "Lock") { model.app.autoLock.lockNow() }
        },
        floating = { AddButton(model, vault, null) { naming = true } },
    ) { padding ->
        LazyVerticalGrid(
            GridCells.Adaptive(150.dp),
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(12.dp, padding.calculateTopPadding() + 12.dp, 12.dp, padding.calculateBottomPadding() + 88.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            val all = items
            if (all != null) item {
                AlbumTile("All items", all.size, all.firstOrNull { it.hasThumbnail }?.id) { model.open(Screen.Items(null)) }
            }
            items(albums, key = { it.id }) { album ->
                AlbumTile(album.name, album.count, album.coverId) { model.open(Screen.Items(album.id)) }
            }
            if (all?.isEmpty() == true) item(span = { GridItemSpan(maxLineSpan) }) {
                Text("Tap + to move photos, videos or files into the vault.", Modifier.padding(8.dp))
            }
        }
    }

    if (naming) AlbumNameDialog("New album", "", { naming = false }) { name ->
        naming = false
        model.attempt { vault.dao.insertAlbum(Album(VaultCipher.newId(), name, System.currentTimeMillis())) }
    }
}

@Composable
private fun AlbumTile(name: String, count: Int, coverId: String?, onClick: () -> Unit) =
    Column(Modifier.clip(RoundedCornerShape(16.dp)).clickable(onClick = onClick)) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surfaceVariant),
            Alignment.Center,
        ) {
            if (coverId == null) Icon(painterResource(R.drawable.ic_folder), null, Modifier.size(48.dp), MaterialTheme.colorScheme.secondary)
            else AsyncImage(VaultThumb(coverId), null, app.images, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
        Text(name, Modifier.padding(start = 4.dp, top = 6.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text("$count", Modifier.padding(start = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
    }

@Composable
fun AlbumNameDialog(title: String, initial: String, onDismiss: () -> Unit, onName: (String) -> Unit) {
    var name by remember { mutableStateOf(initial) }
    Ask(title, null, "Save", onDismiss, enabled = name.isNotBlank(), content = {
        OutlinedTextField(name, { name = it }, label = { Text("Album name") }, singleLine = true)
    }) { onName(name.trim()) }
}

@Composable
fun AddButton(model: AppModel, vault: OpenVault, albumId: String?, onNewAlbum: (() -> Unit)? = null) {
    var open by remember { mutableStateOf(false) }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        // The vault may have been reopened while the system picker was showing.
        model.app.vaults.open.value?.let { model.import(it, uris, albumId) }
    }
    Box {
        FloatingActionButton({ open = true }) { Icon(painterResource(R.drawable.ic_add), "Add") }
        DropdownMenu(open, { open = false }) {
            DropdownMenuItem({ Text("Photos and videos") }, { open = false; model.open(Screen.Picker(albumId)) })
            DropdownMenuItem({ Text("Other files") }, {
                open = false
                model.app.autoLock.allowBriefExit()
                files.launch(arrayOf("*/*"))
            })
            DropdownMenuItem({ Text("Camera") }, { open = false; model.open(Screen.Camera(albumId)) })
            if (onNewAlbum != null) DropdownMenuItem({ Text("New album") }, { open = false; onNewAlbum() })
        }
    }
}
