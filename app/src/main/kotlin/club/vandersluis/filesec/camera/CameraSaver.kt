package club.vandersluis.filesec.camera

import androidx.camera.core.ImageProxy
import club.vandersluis.filesec.FileSecApp
import club.vandersluis.filesec.core.Jpeg
import club.vandersluis.filesec.data.Incoming
import club.vandersluis.filesec.data.OpenVault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Puts what the camera captured into the vault, even if the app is left straight afterwards. */
class CameraSaver(private val app: FileSecApp, private val onError: (String) -> Unit) {
    fun photo(vault: OpenVault, albumId: String?, image: ImageProxy) {
        val now = System.currentTimeMillis()
        val bytes = image.use {
            val buffer = it.planes[0].buffer
            val jpeg = ByteArray(buffer.remaining()).also(buffer::get)
            upright(jpeg, it.imageInfo.rotationDegrees)
        }
        if (!vault.retain()) return onError("The vault is locked, so the photo was not saved.")
        app.scope.launch(Dispatchers.IO) {
            try {
                vault.add(incoming("IMG", "jpg", "image/jpeg", now) { bytes.inputStream() }, albumId)
            } catch (e: Exception) {
                onError("The photo was not saved. ${e.message.orEmpty()}")
            } finally {
                vault.release()
            }
        }
    }

    /** Takes over [recording] and the hold on [vault] that was taken when recording started. */
    fun video(vault: OpenVault, albumId: String?, recording: EncryptedRecording) {
        val now = System.currentTimeMillis()
        suspend fun save(onProgress: (Float) -> Unit) = recording.use {
            it.finish()
            app.transfers.requireSpace(it.size)
            vault.add(incoming("VID", "mp4", "video/mp4", now) { it.read() }, albumId) { done -> onProgress(done.toFloat() / it.size) }
        }
        // As a transfer it is protected from being stopped in the background. If one is already
        // running, that one keeps the app alive.
        val started = app.transfers.startWithVault(vault, "Saving video", 1, stoppable = false) { update -> save { update(0, it) }; null }
        if (started) return vault.release()
        app.scope.launch(Dispatchers.IO) {
            try {
                save { }
            } catch (e: Exception) {
                onError("The video was not saved. ${e.message.orEmpty()}")
            } finally {
                vault.release()
            }
        }
    }

    private fun incoming(prefix: String, extension: String, type: String, now: Long, open: () -> java.io.InputStream): Incoming {
        val name = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.ROOT).format(Date(now))
        return Incoming("${prefix}_$name.$extension", type, now, now, "DCIM/Camera/", open = open)
    }

    companion object {
        /** CameraX reports the rotation separately when the camera did not record it in the photo. */
        internal fun upright(jpeg: ByteArray, degrees: Int): ByteArray {
            val orientation = when (degrees) { 90 -> 6; 180 -> 3; 270 -> 8; else -> 1 }
            return if (orientation == 1 || Jpeg.orientation(jpeg) != 1) jpeg else Jpeg.withOrientation(jpeg, orientation)
        }
    }
}
