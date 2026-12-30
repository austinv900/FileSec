package club.vandersluis.filesec

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import androidx.exifinterface.media.ExifInterface
import androidx.test.platform.app.InstrumentationRegistry
import club.vandersluis.filesec.core.RecoveryPhrase
import club.vandersluis.filesec.data.OpenVault
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.random.Random

object Fixtures {
    val app: FileSecApp get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as FileSecApp
    val context: Context get() = app
    const val PIN = "48209175"
    val secret: ByteArray = RecoveryPhrase.newSecret()

    /** Text placed in every test file, so that a plaintext copy anywhere can be found by searching. */
    const val MARKER = "FILESEC-PLAINTEXT-MARKER-7f3a"

    /** Opens the vault, creating it for the first test. */
    fun vault(): OpenVault = runBlocking {
        val vaults = app.vaults
        app.autoLock.lockWhenHidden = false
        if (vaults.config.value == null) vaults.create(PIN.toCharArray(), secret)
        else if (vaults.open.value == null) vaults.unlock(PIN.toCharArray())
        checkNotNull(vaults.open.value)
    }

    fun awaitIdle() {
        val deadline = System.currentTimeMillis() + 120_000
        while (app.transfers.isBusy) {
            check(System.currentTimeMillis() < deadline) { "Transfer did not finish" }
            Thread.sleep(50)
        }
    }

    fun jpegWithGps(seed: Int = 1): ByteArray {
        val bitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).drawColor(Color.rgb(Random(seed).nextInt(256), 90, 160))
        val file = File.createTempFile("fixture", ".jpg", context.cacheDir)
        try {
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            ExifInterface(file).apply {
                setLatLong(48.8584, 2.2945)
                setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2021:07:14 10:11:12")
                setAttribute(ExifInterface.TAG_MODEL, "FileSec Test Camera")
                setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, MARKER)
                saveAttributes()
            }
            return file.readBytes()
        } finally {
            file.delete()
        }
    }

    fun png(): ByteArray = ByteArrayOutputStream().also {
        Bitmap.createBitmap(300, 200, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }.compress(Bitmap.CompressFormat.PNG, 100, it)
    }.toByteArray() + MARKER.toByteArray()

    /** A valid HEIC file header with opaque content. Encoders are missing on many emulators. */
    fun heicLike(): ByteArray = byteArrayOf(0, 0, 0, 24) + "ftypheic".toByteArray() + ByteArray(4) + "mif1heic".toByteArray() +
        Random(9).nextBytes(150_000) + MARKER.toByteArray()

    /** One second of real H.264 video with a location, which Android also redacts when reading. */
    fun mp4(): ByteArray {
        val file = File.createTempFile("fixture", ".mp4", context.cacheDir)
        try {
            val format = MediaFormat.createVideoFormat("video/avc", 320, 240).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 500_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 15)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            val codec = MediaCodec.createEncoderByType("video/avc")
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec.createInputSurface()
            codec.start()
            val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer.setLocation(48.8584f, 2.2945f)
            var track = -1
            var frames = 0
            val info = MediaCodec.BufferInfo()
            fun drain(untilEnd: Boolean) {
                while (true) {
                    val index = codec.dequeueOutputBuffer(info, 20_000)
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { track = muxer.addTrack(codec.outputFormat); muxer.start() }
                    else if (index >= 0) {
                        val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (info.size > 0 && !isConfig) {
                            info.presentationTimeUs = frames++ * 66_000L
                            muxer.writeSampleData(track, codec.getOutputBuffer(index)!!, info)
                        }
                        codec.releaseOutputBuffer(index, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                    } else if (!untilEnd) return
                }
            }
            repeat(15) { frame ->
                surface.lockCanvas(null).also { it.drawColor(Color.rgb(frame * 16, 50, 200)); surface.unlockCanvasAndPost(it) }
                drain(untilEnd = false)
                Thread.sleep(40)
            }
            codec.signalEndOfInputStream()
            drain(untilEnd = true)
            muxer.stop(); muxer.release(); codec.release(); surface.release()
            // A trailing "free" box holding the marker, which players skip.
            val marker = MARKER.toByteArray()
            val size = marker.size + 8
            return file.readBytes() + byteArrayOf(0, 0, 0, size.toByte()) + "free".toByteArray() + marker
        } finally {
            file.delete()
        }
    }

    /** Publishes a file to main storage as another app would have left it. */
    fun publish(bytes: ByteArray, name: String, type: String, folder: String, modified: Long? = null): Uri {
        val resolver = context.contentResolver
        val collection = when {
            type.startsWith("image/") -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            type.startsWith("video/") -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else -> MediaStore.Downloads.EXTERNAL_CONTENT_URI
        }
        val uri = resolver.insert(collection, ContentValues().apply {
            put(MediaColumns.DISPLAY_NAME, name)
            put(MediaColumns.MIME_TYPE, type)
            put(MediaColumns.RELATIVE_PATH, folder)
            put(MediaColumns.IS_PENDING, 1)
        })!!
        resolver.openOutputStream(uri)!!.use { it.write(bytes) }
        if (modified != null) resolver.query(uri, arrayOf(MediaColumns.DATA), null, null, null)!!.use {
            it.moveToFirst()
            File(it.getString(0)).setLastModified(modified)
        }
        resolver.update(uri, ContentValues().apply { put(MediaColumns.IS_PENDING, 0) }, null, null)
        return uri
    }

    fun column(uri: Uri, name: String): String? = context.contentResolver.query(uri, arrayOf(name), null, null, null)!!.use {
        if (it.moveToFirst()) it.getString(0) else null
    }

    fun find(name: String): Uri? {
        val files = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        return context.contentResolver.query(files, arrayOf(MediaColumns._ID), "${MediaColumns.DISPLAY_NAME} = ?", arrayOf(name), null)!!.use {
            if (it.moveToFirst()) Uri.withAppendedPath(files, it.getString(0)) else null
        }
    }

    /** Every file the app can see that contains [text]. */
    fun filesContaining(text: String): List<String> {
        val roots = listOf(context.dataDir, context.externalCacheDir!!.parentFile!!, android.os.Environment.getExternalStorageDirectory())
        val needle = text.toByteArray()
        return roots.flatMap { root -> root.walkTopDown().onFail { _, _ -> }.filter { it.isFile && it.length() < 50_000_000 }.toList() }
            .distinct()
            .filter { file -> runCatching { file.readBytes().contains(needle) }.getOrDefault(false) }
            .map { it.path }
    }

    private fun ByteArray.contains(needle: ByteArray): Boolean {
        outer@ for (start in 0..size - needle.size) {
            for (index in needle.indices) if (this[start + index] != needle[index]) continue@outer
            return true
        }
        return false
    }
}
