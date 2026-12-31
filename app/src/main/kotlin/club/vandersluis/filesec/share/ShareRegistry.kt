package club.vandersluis.filesec.share

import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import club.vandersluis.filesec.core.BlobKind
import club.vandersluis.filesec.core.Jpeg
import club.vandersluis.filesec.core.toHex
import club.vandersluis.filesec.core.randomBytes
import club.vandersluis.filesec.core.wipe
import club.vandersluis.filesec.data.Item
import club.vandersluis.filesec.data.OpenVault
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

/**
 * Files currently offered to other apps. Holds the keys of exactly those files and never the
 * master key, so a slow transfer can finish after the vault locks.
 */
class ShareRegistry(private val context: Context) {
    class Shared internal constructor(
        val name: String,
        val mimeType: String,
        val size: Long,
        private val key: ByteArray,
        private val open: (ByteArray) -> SeekableByteChannel,
        private val cleaned: ByteArray?,
    ) {
        @Volatile var stopped = false
            private set

        /** Random access to the plaintext. A cleaned JPEG is served from memory. */
        @Synchronized
        fun reader(): Reader {
            if (stopped) throw FileNotFoundException("Sharing has stopped")
            if (cleaned != null) return MemoryReader(cleaned)
            return ChannelReader(open(key))
        }

        @Synchronized
        internal fun stop() {
            stopped = true
            key.wipe()
            cleaned?.wipe()
        }
    }

    interface Reader : AutoCloseable {
        fun read(position: Long, buffer: ByteArray, count: Int): Int
    }

    private class ChannelReader(private val channel: SeekableByteChannel) : Reader {
        override fun read(position: Long, buffer: ByteArray, count: Int): Int {
            channel.position(position)
            val target = ByteBuffer.wrap(buffer, 0, count)
            while (target.hasRemaining() && channel.read(target) >= 0) continue
            return target.position()
        }
        override fun close() = channel.close()
    }

    private class MemoryReader(private val bytes: ByteArray) : Reader {
        override fun read(position: Long, buffer: ByteArray, count: Int): Int {
            val available = (bytes.size - position).coerceIn(0, count.toLong()).toInt()
            bytes.copyInto(buffer, 0, position.toInt(), position.toInt() + available)
            return available
        }
        override fun close() = Unit
    }

    private val shared = mutableMapOf<String, Shared>()
    private val _count = MutableStateFlow(0)
    val count: StateFlow<Int> = _count.asStateFlow()

    @Volatile var lastReadAt = 0L
        private set

    fun touch() { lastReadAt = SystemClock.elapsedRealtime() }

    /** Decrypts nothing yet, except JPEGs that need their metadata removed. */
    fun createIntent(vault: OpenVault, items: List<Item>, removeMetadata: Boolean): Intent {
        val uris = ArrayList<Uri>()
        val entries = items.map { item ->
            val cleaned = if (removeMetadata && canClean(item)) Jpeg.withoutMetadata(vault.readContent(item).use { it.readBytes() }) else null
            Shared(
                name = item.name, mimeType = item.mimeType, size = cleaned?.size?.toLong() ?: item.size,
                key = vault.fileKey(item), open = { key -> vault.openBlob(item.id, BlobKind.CONTENT, key) }, cleaned = cleaned,
            )
        }
        synchronized(shared) {
            for (entry in entries) {
                val token = randomBytes(16).toHex()
                shared[token] = entry
                uris += Uri.Builder().scheme("content").authority(authority(context)).appendPath(token).build()
            }
            _count.value = shared.size
        }
        touch()
        ShareService.start(context)

        val types = items.map { it.mimeType }.distinct()
        val type = types.singleOrNull() ?: types.map { it.substringBefore('/') }.distinct().singleOrNull()?.let { "$it/*" } ?: "*/*"
        val send = Intent(if (uris.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
            this.type = type
            if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, uris[0]) else putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            clipData = ClipData(null, arrayOf(type), ClipData.Item(uris[0])).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, null)
            // Sharing back into FileSec makes no sense.
            .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf("MainActivity", "ShareTarget").map { ComponentName(context, "club.vandersluis.filesec.$it") }.toTypedArray())
    }

    fun find(uri: Uri): Shared {
        val token = uri.pathSegments.singleOrNull()
        return synchronized(shared) { shared[token] } ?: throw FileNotFoundException("Not shared")
    }

    fun stopAll() = synchronized(shared) {
        shared.values.forEach { it.stop() }
        shared.clear()
        _count.value = 0
    }

    companion object {
        fun authority(context: Context) = "${context.packageName}.share"
        fun canClean(item: Item) = item.mimeType == "image/jpeg" && item.size < 64L * 1024 * 1024
    }
}
