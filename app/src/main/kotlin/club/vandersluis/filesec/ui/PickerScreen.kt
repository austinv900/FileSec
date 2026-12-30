package club.vandersluis.filesec.ui

import android.Manifest.permission.*
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.MediaStore.Files.FileColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import club.vandersluis.filesec.data.OpenVault
import club.vandersluis.filesec.media.DeviceThumb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private class DeviceMedia(val uri: Uri, val name: String, val folder: String, val isVideo: Boolean, val durationMs: Long)

private enum class Access { NONE, SOME, ALL }

private fun access(context: Context): Access {
    fun has(permission: String) = context.checkSelfPermission(permission) == PERMISSION_GRANTED
    return when {
        Build.VERSION.SDK_INT < 33 -> if (has(READ_EXTERNAL_STORAGE)) Access.ALL else Access.NONE
        has(READ_MEDIA_IMAGES) && has(READ_MEDIA_VIDEO) -> Access.ALL
        has(READ_MEDIA_IMAGES) || has(READ_MEDIA_VIDEO) -> Access.SOME
        Build.VERSION.SDK_INT >= 34 && has(READ_MEDIA_VISUAL_USER_SELECTED) -> Access.SOME
        else -> Access.NONE
    }
}

private val permissions = when {
    Build.VERSION.SDK_INT < 33 -> arrayOf(READ_EXTERNAL_STORAGE, ACCESS_MEDIA_LOCATION)
    Build.VERSION.SDK_INT < 34 -> arrayOf(READ_MEDIA_IMAGES, READ_MEDIA_VIDEO, ACCESS_MEDIA_LOCATION, POST_NOTIFICATIONS)
    else -> arrayOf(READ_MEDIA_IMAGES, READ_MEDIA_VIDEO, READ_MEDIA_VISUAL_USER_SELECTED, ACCESS_MEDIA_LOCATION, POST_NOTIFICATIONS)
}

@Composable
fun PickerScreen(model: AppModel, vault: OpenVault, albumId: String?) {
    val host = activity
    var access by remember { mutableStateOf(access(host)) }
    var reload by remember { mutableIntStateOf(0) }
    var media by remember { mutableStateOf<List<DeviceMedia>?>(null) }
    var folder by remember { mutableStateOf<String?>(null) }
    var menu by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(emptySet<Uri>()) }

    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        access = access(host)
        reload++
    }
    fun request() {
        model.app.autoLock.allowBriefExit()
        ask.launch(permissions)
    }
    LaunchedEffect(Unit) { if (access == Access.NONE) request() }
    LaunchedEffect(access, reload) { if (access != Access.NONE) media = withContext(Dispatchers.IO) { runCatching { query(host) }.getOrDefault(emptyList()) } }

    val shown = media.orEmpty().filter { folder == null || it.folder == folder }
    Page(
        if (selected.isEmpty()) "Choose photos and videos" else "${selected.size} selected",
        onBack = model::back,
        actions = {
            Box {
                TextButton({ menu = true }) { Text(folder ?: "All folders") }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem({ Text("All folders") }, { menu = false; folder = null })
                    for (name in media.orEmpty().map { it.folder }.distinct()) DropdownMenuItem({ Text(name) }, { menu = false; folder = name })
                }
            }
            val every = shown.mapTo(HashSet()) { it.uri }
            TextButton({ selected = if (selected.containsAll(every)) selected - every else selected + every }, enabled = shown.isNotEmpty()) { Text("All") }
        },
        floating = {
            if (selected.isNotEmpty()) ExtendedFloatingActionButton({
                // Keep the order shown, newest first.
                model.import(vault, media.orEmpty().map { it.uri }.filter { it in selected }, albumId)
                model.back()
            }) { Text("Move into vault") }
        },
    ) { padding ->
        if (access == Access.NONE) Column(
            Modifier.fillMaxSize().padding(padding).padding(24.dp), Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        ) {
            Text("FileSec needs access to your photos and videos to move them into the vault. If Android no longer asks, allow it in the phone's settings for FileSec, or add them through Other files.")
            Button(::request) { Text("Allow access") }
        } else LazyVerticalGrid(
            GridCells.Adaptive(110.dp), Modifier.fillMaxSize(),
            contentPadding = PaddingValues(2.dp, padding.calculateTopPadding(), 2.dp, padding.calculateBottomPadding() + 88.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp), verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (access == Access.SOME) item(span = { GridItemSpan(maxLineSpan) }) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("FileSec can only see the photos you selected.", Modifier.weight(1f))
                    TextButton(::request) { Text("Change") }
                }
            }
            items(shown, key = { it.uri.toString() }) { item ->
                Box(
                    Modifier.aspectRatio(1f).background(MaterialTheme.colorScheme.surfaceVariant)
                        .clickable { selected = if (item.uri in selected) selected - item.uri else selected + item.uri }
                        .semantics { contentDescription = item.name },
                ) {
                    AsyncImage(DeviceThumb(item.uri), null, app.images, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    if (item.isVideo) TileLabel(formatDuration(item.durationMs), Modifier.align(Alignment.BottomEnd))
                    if (item.uri in selected) SelectedMark()
                }
            }
        }
    }
}

private fun query(context: Context): List<DeviceMedia> {
    val columns = arrayOf(
        FileColumns._ID, FileColumns.MEDIA_TYPE, FileColumns.DISPLAY_NAME, FileColumns.BUCKET_DISPLAY_NAME, FileColumns.DURATION,
    )
    val types = "${FileColumns.MEDIA_TYPE} IN (${FileColumns.MEDIA_TYPE_IMAGE}, ${FileColumns.MEDIA_TYPE_VIDEO})"
    return buildList {
        context.contentResolver.query(
            MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL), columns, types, null, "${FileColumns.DATE_MODIFIED} DESC",
        )?.use { row ->
            while (row.moveToNext()) {
                val isVideo = row.getInt(1) == FileColumns.MEDIA_TYPE_VIDEO
                val collection = if (isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                add(
                    DeviceMedia(
                        ContentUris.withAppendedId(collection, row.getLong(0)),
                        row.getString(2) ?: "Untitled", row.getString(3) ?: "Main storage", isVideo, row.getLong(4),
                    ),
                )
            }
        }
    }
}
