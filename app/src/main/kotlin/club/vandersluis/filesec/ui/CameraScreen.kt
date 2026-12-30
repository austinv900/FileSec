package club.vandersluis.filesec.ui

import android.Manifest.permission.CAMERA
import android.Manifest.permission.RECORD_AUDIO
import android.annotation.SuppressLint
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.video.FileDescriptorOutputOptions
import androidx.camera.video.Recording
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.camera.view.video.AudioConfig
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import club.vandersluis.filesec.R
import club.vandersluis.filesec.camera.CameraSaver
import club.vandersluis.filesec.camera.EncryptedRecording
import club.vandersluis.filesec.data.OpenVault
import kotlinx.coroutines.delay

@SuppressLint("MissingPermission") // sound is only requested when RECORD_AUDIO was granted
@Composable
fun CameraScreen(model: AppModel, vault: OpenVault, albumId: String?) {
    val host = activity
    val owner = LocalLifecycleOwner.current
    fun has(permission: String) = host.checkSelfPermission(permission) == PERMISSION_GRANTED
    var allowed by remember { mutableStateOf(has(CAMERA)) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { allowed = has(CAMERA) }
    fun request() {
        model.app.autoLock.allowBriefExit()
        ask.launch(arrayOf(CAMERA, RECORD_AUDIO))
    }
    LaunchedEffect(Unit) { if (!allowed) request() }
    if (!allowed) return Page("Camera", model::back) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(24.dp), Arrangement.spacedBy(16.dp, Alignment.CenterVertically)) {
            Text("FileSec needs the camera to take photos and videos straight into the vault. If Android no longer asks, allow it in the phone's settings for FileSec.")
            Button(::request) { Text("Allow camera") }
        }
    }

    val executor = remember { ContextCompat.getMainExecutor(host) }
    val saver = remember { CameraSaver(model.app) { text -> host.runOnUiThread { model.message = text } } }
    val controller = remember {
        LifecycleCameraController(host).apply { imageCaptureMode = ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY }
    }
    var video by remember { mutableStateOf(false) }
    var front by remember { mutableStateOf(false) }
    var recording by remember { mutableStateOf<Recording?>(null) }
    var seconds by remember { mutableLongStateOf(0L) }
    var saved by remember { mutableIntStateOf(0) }
    var ready by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        val starting = controller.initializationFuture
        starting.addListener({
            try {
                starting.get()
                ready = true
            } catch (e: Exception) {
                model.message = "The camera could not start. ${e.cause?.message.orEmpty()}"
            }
        }, executor)
    }

    LaunchedEffect(video) { controller.setEnabledUseCases(if (video) CameraController.VIDEO_CAPTURE else CameraController.IMAGE_CAPTURE) }
    LaunchedEffect(front) {
        runCatching { controller.cameraSelector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA }
    }
    DisposableEffect(owner) {
        controller.bindToLifecycle(owner)
        onDispose {
            recording?.stop() // what was recorded so far is still saved
            controller.unbind()
        }
    }
    LaunchedEffect(recording) {
        val started = SystemClock.elapsedRealtime()
        while (recording != null) { seconds = (SystemClock.elapsedRealtime() - started) / 1000; delay(250) }
        seconds = 0
    }

    fun takePicture() = controller.takePicture(executor, object : ImageCapture.OnImageCapturedCallback() {
        override fun onCaptureSuccess(image: ImageProxy) { saved++; saver.photo(vault, albumId, image) }
        override fun onError(e: ImageCaptureException) { model.message = "The photo could not be taken. ${e.message.orEmpty()}" }
    })

    /** CameraX throws if the camera is switching modes or was taken by another app. */
    fun photo() = try {
        takePicture()
    } catch (e: IllegalStateException) {
        model.message = "The camera is not ready yet. Try again."
    }

    fun record() {
        if (!vault.retain()) return
        var file: EncryptedRecording? = null
        try {
            val target = EncryptedRecording(host.applicationContext).also { file = it }
            val options = FileDescriptorOutputOptions.Builder(target.descriptor).build()
            recording = controller.startRecording(options, AudioConfig.create(has(RECORD_AUDIO)), executor) { event ->
                if (event !is VideoRecordEvent.Finalize) return@startRecording
                recording = null
                // Leaving the app reports an error too, but the video up to that point is good.
                val usable = event.error in setOf(
                    VideoRecordEvent.Finalize.ERROR_NONE, VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE,
                    VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE,
                )
                if (usable) { saved++; saver.video(vault, albumId, target) }
                else {
                    target.close()
                    vault.release()
                    model.message = "The video could not be recorded (error ${event.error})."
                }
            }
        } catch (e: Exception) {
            file?.close()
            vault.release()
            model.message = "Recording could not start. ${e.message.orEmpty()}"
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        val filming = recording != null
        AndroidView(
            { PreviewView(it).apply { this.controller = controller } }, Modifier.fillMaxSize(), onRelease = { it.controller = null },
            update = { it.keepScreenOn = filming }, // the screen turning off would end the recording
        )
        CompositionLocalProvider(LocalContentColor provides Color.White) {
            Row(Modifier.statusBarsPadding().fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconAction(R.drawable.ic_back, "Back") { model.back() }
                Spacer(Modifier.weight(1f))
                if (recording != null) Text(formatDuration(seconds * 1000), Modifier.background(Color(0xCCB3261E), CircleShape).padding(12.dp, 4.dp))
                else if (saved > 0) Text("${plural(saved, "item")} added to the vault", Modifier.background(Color(0x99000000), CircleShape).padding(12.dp, 4.dp))
                Spacer(Modifier.weight(1f))
                IconAction(R.drawable.ic_flip, "Switch camera", enabled = recording == null) { front = !front }
            }
            Column(
                Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 24.dp),
                Arrangement.spacedBy(16.dp), Alignment.CenterHorizontally,
            ) {
                val active = recording
                Box(
                    Modifier.size(76.dp).border(4.dp, Color.White, CircleShape).padding(8.dp).clip(CircleShape)
                        .background((if (video) Color(0xFFD93025) else Color.White).copy(alpha = if (ready) 1f else 0.4f))
                        .semantics { contentDescription = if (!video) "Take photo" else if (active == null) "Start recording" else "Stop recording" }
                        .clickable(enabled = ready, role = Role.Button) { if (!video) photo() else if (active == null) record() else active.stop() },
                    Alignment.Center,
                ) { if (active != null) Box(Modifier.size(24.dp).background(Color.White, MaterialTheme.shapes.extraSmall)) }
                if (active == null) Row(Modifier.background(Color(0x99000000), CircleShape)) {
                    for ((mode, label) in listOf(false to "Photo", true to "Video")) TextButton({ video = mode }) {
                        Text(label, color = if (video == mode) Color.White else Color(0xFFAAAAAA))
                    }
                }
            }
        }
    }
}
