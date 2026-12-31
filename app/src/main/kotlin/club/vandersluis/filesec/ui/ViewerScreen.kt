package club.vandersluis.filesec.ui

import android.view.SurfaceView
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import coil3.compose.SubcomposeAsyncImage
import club.vandersluis.filesec.R
import club.vandersluis.filesec.data.Item
import club.vandersluis.filesec.data.OpenVault
import club.vandersluis.filesec.media.EncryptedDataSource
import club.vandersluis.filesec.media.VaultPhoto
import java.text.DateFormat
import java.util.Date

@OptIn(UnstableApi::class)
@Composable
fun ViewerScreen(model: AppModel, vault: OpenVault, albumId: String?, startId: String) {
    val items by remember(vault, albumId) {
        if (albumId == null) vault.dao.allItems() else vault.dao.albumItems(albumId)
    }.collectSafely(null)
    val list = items ?: return Box(Modifier.fillMaxSize().background(Color.Black))
    if (list.isEmpty()) return LaunchedEffect(Unit) { model.back() }

    val pager = rememberPagerState(list.indexOfFirst { it.id == startId }.coerceAtLeast(0)) { list.size }
    var bars by remember { mutableStateOf(true) }
    var action by remember { mutableStateOf<ItemAction?>(null) }
    var details by remember { mutableStateOf(false) }
    var zoomed by remember { mutableStateOf(false) }
    val current = list[pager.currentPage.coerceIn(list.indices)]

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(pager, Modifier.fillMaxSize(), key = { list[it].id }, userScrollEnabled = !zoomed) { page ->
            val item = list[page]
            val visible = page == pager.settledPage
            when {
                item.isImage -> Zoomable(visible, { if (visible) zoomed = it }, { bars = !bars }) {
                    SubcomposeAsyncImage(
                        VaultPhoto(item.id), item.name, app.images, Modifier.fillMaxSize(),
                        loading = { Box(contentAlignment = Alignment.Center) { CircularProgressIndicator() } },
                        error = { Unsupported(item) },
                    )
                }
                item.isVideo -> if (visible) Video(vault, item) { bars = it }
                else -> Unsupported(item)
            }
        }
        if (bars) Surface(color = Color(0xAA000000), contentColor = Color.White, modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.statusBarsPadding().fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconAction(R.drawable.ic_back, "Back") { model.back() }
                Spacer(Modifier.weight(1f))
                IconAction(R.drawable.ic_info, "Details") { details = true }
                IconAction(R.drawable.ic_share, "Share") { action = ItemAction.SHARE }
                IconAction(R.drawable.ic_move_out, "Move out") { action = ItemAction.MOVE_OUT }
                IconAction(R.drawable.ic_folder, "Change album") { action = ItemAction.ALBUM }
                IconAction(R.drawable.ic_delete, "Delete") { action = ItemAction.DELETE }
            }
        }
    }
    action?.let { ItemActionDialog(model, vault, it, listOf(current)) { action = null } }
    if (details) DetailsDialog(current) { details = false }
}

@Composable
private fun DetailsDialog(item: Item, onClose: () -> Unit) = AlertDialog(
    onDismissRequest = onClose,
    title = { Text(item.name) },
    text = {
        val dates = DateFormat.getDateTimeInstance()
        val size = android.text.format.Formatter.formatFileSize(LocalContext.current, item.size)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Taken: ${dates.format(Date(item.takenAt))}")
            item.modifiedAt?.let { Text("Modified: ${dates.format(Date(it))}") }
            Text("Added: ${dates.format(Date(item.addedAt))}")
            Text("Size: $size")
            Text("Type: ${item.mimeType}")
            item.folder?.let { Text("Original folder: $it") }
        }
    },
    confirmButton = { TextButton(onClose) { Text("Close") } },
)

@Composable
private fun Unsupported(item: Item) = Column(
    Modifier.fillMaxSize().padding(32.dp), Arrangement.spacedBy(12.dp, Alignment.CenterVertically), Alignment.CenterHorizontally,
) {
    Icon(painterResource(R.drawable.ic_file), null, Modifier.size(64.dp), Color.White)
    Text(item.name, color = Color.White)
    Text("FileSec cannot show this file. You can share it or move it out to open it in another app.", color = Color.LightGray)
}

/** Pinch or double-tap to zoom, drag to pan. Swiping between pages works while not zoomed. */
@Composable
private fun Zoomable(visible: Boolean, onZoomed: (Boolean) -> Unit, onTap: () -> Unit, content: @Composable () -> Unit) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var size by remember { mutableStateOf(IntSize.Zero) }

    fun apply(newScale: Float, newOffset: Offset) {
        scale = newScale.coerceIn(1f, 8f)
        val limitX = size.width * (scale - 1) / 2
        val limitY = size.height * (scale - 1) / 2
        offset = Offset(newOffset.x.coerceIn(-limitX, limitX), newOffset.y.coerceIn(-limitY, limitY))
        onZoomed(scale > 1f)
    }
    LaunchedEffect(visible) { if (!visible) { scale = 1f; offset = Offset.Zero } else onZoomed(false) }

    Box(
        Modifier.fillMaxSize().onSizeChanged { size = it }
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = { at ->
                        val center = Offset(size.width / 2f, size.height / 2f)
                        if (scale > 1f) apply(1f, Offset.Zero) else apply(3f, (center - at) * 2f)
                    },
                )
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val fingers = event.changes.count { it.pressed }
                        if (fingers >= 2 || scale > 1f) {
                            val zoom = event.calculateZoom()
                            val center = Offset(size.width / 2f, size.height / 2f)
                            val from = event.calculateCentroid(useCurrent = false).takeIf { it != Offset.Unspecified } ?: center
                            val next = (scale * zoom).coerceIn(1f, 8f)
                            apply(next, (offset - (from - center)) * (next / scale) + (from - center) + event.calculatePan())
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
            .graphicsLayer {
                scaleX = scale; scaleY = scale
                translationX = offset.x; translationY = offset.y
            },
    ) { content() }
}

@OptIn(UnstableApi::class)
@Composable
private fun Video(vault: OpenVault, item: Item, onControls: (Boolean) -> Unit) {
    val context = LocalContext.current
    var player by remember { mutableStateOf<ExoPlayer?>(null) }
    var position by remember { mutableLongStateOf(0L) }
    var failed by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }

    // Released whenever the app leaves the screen, so no decrypted video is held while locked.
    LifecycleStartEffect(item.id) {
        val source = ProgressiveMediaSource.Factory(EncryptedDataSource.Factory { vault.openContent(item) })
            .createMediaSource(MediaItem.fromUri("filesec://${item.id}"))
        val created = ExoPlayer.Builder(context).build().apply {
            setMediaSource(source)
            seekTo(position)
            addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) { failed = true }
                override fun onIsPlayingChanged(isPlaying: Boolean) { playing = isPlaying }
            })
            prepare()
            playWhenReady = position == 0L
        }
        player = created
        onStopOrDispose {
            position = created.currentPosition
            player = null
            created.release()
        }
    }
    if (failed) return Unsupported(item)
    AndroidView(
        factory = {
            PlayerView(it).apply {
                (videoSurfaceView as? SurfaceView)?.setSecure(true)
                setShowNextButton(false)
                setShowPreviousButton(false)
                setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility -> onControls(visibility == android.view.View.VISIBLE) })
            }
        },
        update = {
            it.player = player
            it.keepScreenOn = playing // the screen turning off would lock the vault
        },
        onRelease = { it.player = null },
        modifier = Modifier.fillMaxSize().navigationBarsPadding(),
    )
}
