package club.vandersluis.filesec.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import club.vandersluis.filesec.R
import club.vandersluis.filesec.data.Item
import club.vandersluis.filesec.data.OpenVault
import club.vandersluis.filesec.media.VaultThumb

@Composable
fun ItemsScreen(model: AppModel, vault: OpenVault, albumId: String?) {
    val items by remember(vault, albumId) {
        if (albumId == null) vault.dao.allItems() else vault.dao.albumItems(albumId)
    }.collectSafely(emptyList())
    val albums by remember(vault) { vault.dao.albumSummaries() }.collectSafely(emptyList())
    val name = if (albumId == null) "All items" else albums.firstOrNull { it.id == albumId }?.name.orEmpty()
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var action by remember { mutableStateOf<ItemAction?>(null) }
    var menu by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }
    val chosen = items.filter { it.id in selected }

    BackHandler(selected.isNotEmpty()) { selected = emptySet() }

    Page(
        if (selected.isEmpty()) name else "${chosen.size} selected",
        onBack = { if (selected.isEmpty()) model.back() else selected = emptySet() },
        actions = {
            if (selected.isNotEmpty()) {
                IconAction(R.drawable.ic_share, "Share") { action = ItemAction.SHARE }
                IconAction(R.drawable.ic_move_out, "Move out") { action = ItemAction.MOVE_OUT }
                IconAction(R.drawable.ic_folder, "Change album") { action = ItemAction.ALBUM }
                IconAction(R.drawable.ic_delete, "Delete") { action = ItemAction.DELETE }
            } else Box {
                TextButton({ menu = true }) { Text("More") }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem({ Text("Select all") }, { menu = false; selected = items.mapTo(HashSet()) { it.id } }, enabled = items.isNotEmpty())
                    if (albumId != null) {
                        DropdownMenuItem({ Text("Rename album") }, { menu = false; renaming = true })
                        DropdownMenuItem({ Text("Remove album") }, { menu = false; removing = true })
                    }
                }
            }
        },
        floating = { if (selected.isEmpty()) AddButton(model, vault, albumId) },
    ) { padding ->
        LazyVerticalGrid(
            GridCells.Adaptive(110.dp),
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(2.dp, padding.calculateTopPadding(), 2.dp, padding.calculateBottomPadding() + 88.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            items(items, key = { it.id }) { item ->
                fun toggle() { selected = if (item.id in selected) selected - item.id else selected + item.id }
                ItemTile(
                    item, item.id in selected,
                    onClick = { if (selected.isEmpty()) model.open(Screen.Viewer(albumId, item.id)) else toggle() },
                    onLongClick = ::toggle,
                )
            }
        }
    }

    action?.let { ItemActionDialog(model, vault, it, chosen) { done -> action = null; if (done) selected = emptySet() } }
    if (renaming && albumId != null) AlbumNameDialog("Rename album", name, { renaming = false }) { new ->
        renaming = false
        model.attempt { vault.dao.renameAlbum(albumId, new) }
    }
    if (removing && albumId != null) Ask(
        "Remove this album?", "Its items stay in the vault under All items.", "Remove", { removing = false },
    ) {
        removing = false
        model.attempt { vault.dao.deleteAlbum(albumId); model.back() }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ItemTile(item: Item, selected: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) = Box(
    Modifier.aspectRatio(1f).background(MaterialTheme.colorScheme.surfaceVariant)
        .combinedClickable(onClick = onClick, onLongClick = onLongClick)
        .semantics { contentDescription = item.name },
) {
    if (item.hasThumbnail) AsyncImage(VaultThumb(item.id), null, app.images, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    else Column(Modifier.fillMaxSize().padding(8.dp), Arrangement.Center, Alignment.CenterHorizontally) {
        Icon(painterResource(R.drawable.ic_file), null, Modifier.size(32.dp))
        Text(item.name, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
    }
    if (item.isVideo) TileLabel(item.durationMs?.let(::formatDuration) ?: "Video", Modifier.align(Alignment.BottomEnd))
    if (selected) SelectedMark()
}

@Composable
fun TileLabel(text: String, modifier: Modifier) = Text(
    text, modifier.padding(4.dp).background(Color(0x99000000), MaterialTheme.shapes.extraSmall).padding(horizontal = 4.dp),
    color = Color.White, style = MaterialTheme.typography.labelSmall,
)

@Composable
fun BoxScope.SelectedMark() {
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)))
    Icon(
        painterResource(R.drawable.ic_check), "Selected",
        Modifier.align(Alignment.TopEnd).padding(6.dp).size(24.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary).padding(3.dp),
        MaterialTheme.colorScheme.onPrimary,
    )
}
