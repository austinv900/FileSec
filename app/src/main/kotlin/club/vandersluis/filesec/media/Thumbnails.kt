package club.vandersluis.filesec.media

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

/** Decodes vault content from memory. Nothing here touches storage. */
object Thumbnails {
    private const val THUMBNAIL_PX = 512
    private const val MAX_IMAGE_BYTES = 256L * 1024 * 1024

    class Preview(val jpeg: ByteArray?, val durationMs: Long?)

    /** Null, or a preview without an image, when the format is not supported. Never fails an import. */
    fun create(mimeType: String, size: Long, open: () -> SeekableByteChannel): Preview? = try {
        when {
            mimeType.startsWith("image/") -> decodeImage(open(), size, THUMBNAIL_PX, forViewing = false)?.let { Preview(it.toJpeg(), null) }
            mimeType.startsWith("video/") -> video(open())
            else -> null
        }
    } catch (_: IOException) {
        null
    } catch (_: RuntimeException) { // MediaMetadataRetriever reports unsupported files this way
        null
    } catch (_: OutOfMemoryError) {
        null
    }

    /** Scales down so neither side exceeds [maxPx]. Applies the photo's orientation. Closes [channel]. */
    fun decodeImage(channel: SeekableByteChannel, size: Long, maxPx: Int, forViewing: Boolean = true): Bitmap? {
        if (size > MAX_IMAGE_BYTES) return channel.close().let { null }
        val bytes = ByteBuffer.allocate(size.toInt())
        channel.use { while (bytes.hasRemaining() && it.read(bytes) >= 0) continue }
        bytes.flip()
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(bytes)) { decoder, info, _ ->
            val longest = maxOf(info.size.width, info.size.height)
            if (longest > maxPx) {
                val scale = maxPx.toFloat() / longest
                decoder.setTargetSize(
                    (info.size.width * scale).toInt().coerceAtLeast(1),
                    (info.size.height * scale).toInt().coerceAtLeast(1),
                )
            }
            if (!forViewing) decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    }

    private fun video(channel: SeekableByteChannel): Preview {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(ChannelMediaSource(channel))
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            val frame = retriever.getScaledFrameAtTime(
                -1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, THUMBNAIL_PX, THUMBNAIL_PX,
            )
            return Preview(frame?.toJpeg(), duration)
        } finally {
            retriever.release()
            channel.close()
        }
    }

    private fun Bitmap.toJpeg(): ByteArray =
        ByteArrayOutputStream().also { compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()

    private class ChannelMediaSource(private val channel: SeekableByteChannel) : MediaDataSource() {
        @Synchronized
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (size == 0) return 0
            if (position >= channel.size()) return -1
            channel.position(position)
            return channel.read(ByteBuffer.wrap(buffer, offset, size))
        }

        override fun getSize(): Long = channel.size()

        override fun close() = channel.close()
    }
}
