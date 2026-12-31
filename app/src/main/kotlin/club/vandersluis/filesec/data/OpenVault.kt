package club.vandersluis.filesec.data

import android.system.Os
import android.system.OsConstants
import club.vandersluis.filesec.core.*
import club.vandersluis.filesec.media.Thumbnails
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption.READ

/** A file on its way into the vault. */
class Incoming(
    val name: String,
    val mimeType: String,
    val takenAt: Long,
    val modifiedAt: Long? = null,
    val folder: String? = null,
    val favorite: Boolean = false,
    /** Opened once. */
    val open: () -> InputStream,
)

/**
 * An unlocked vault. Holds the master key, so it is reference counted: locking releases the
 * interface's hold, and the key is wiped when any running transfer has finished as well.
 */
class OpenVault(
    private val masterKey: ByteArray,
    val vaultId: String,
    private val dir: File,
    private val db: VaultDb,
) {
    private var holds = 1
    private val adding: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    val dao: VaultDao = db.dao()

    @Synchronized
    fun retain(): Boolean {
        if (holds == 0) return false
        holds++
        return true
    }

    @Synchronized
    fun release() {
        check(holds > 0)
        if (--holds == 0) {
            masterKey.wipe()
            db.close()
        }
    }

    /** Runs [block] with a private copy of the master key. */
    fun <T> withMasterKey(block: (ByteArray) -> T): T {
        val copy = synchronized(this) {
            check(holds > 0) { "Vault is locked" }
            masterKey.clone()
        }
        try {
            return block(copy)
        } finally {
            copy.wipe()
        }
    }

    fun hasMasterKey(other: ByteArray): Boolean = withMasterKey { java.security.MessageDigest.isEqual(it, other) }

    fun blobFile(id: String, kind: BlobKind): File {
        require(VaultCipher.isValidId(id))
        return File(dir, id + if (kind == BlobKind.CONTENT) ".c" else ".t")
    }

    fun fileKey(item: Item): ByteArray = withMasterKey { VaultCipher.unwrapFileKey(it, item.wrappedKey, item.id) }

    fun openContent(item: Item): SeekableByteChannel = openBlob(item.id, BlobKind.CONTENT, fileKey(item))

    /** Works after locking, for sharing: needs only this file's key. */
    fun openBlob(id: String, kind: BlobKind, key: ByteArray): SeekableByteChannel {
        val source = Files.newByteChannel(blobFile(id, kind).toPath(), READ)
        try {
            return VaultCipher.openSeekable(source, key, id, kind)
        } catch (e: Exception) {
            source.close()
            throw e
        }
    }

    fun readContent(item: Item): InputStream =
        VaultCipher.decryptingStream(blobFile(item.id, BlobKind.CONTENT).inputStream().buffered(), fileKey(item), item.id, BlobKind.CONTENT)

    fun readThumbnail(item: Item): ByteArray =
        VaultCipher.decryptingStream(blobFile(item.id, BlobKind.THUMBNAIL).inputStream(), fileKey(item), item.id, BlobKind.THUMBNAIL)
            .use { it.readBytes() }

    /**
     * Encrypts, syncs, decrypts again to compare, then commits. When this returns, the file is
     * safely in the vault. A failed import leaves at most encrypted files that nothing refers to.
     */
    suspend fun add(incoming: Incoming, albumId: String?, original: ((String) -> Original?)? = null, onProgress: (Long) -> Unit = {}): Item {
        val id = VaultCipher.newId().also(adding::add)
        val key = VaultCipher.newFileKey()
        val content = blobFile(id, BlobKind.CONTENT)
        val thumbnail = blobFile(id, BlobKind.THUMBNAIL)
        val temporary = File(dir, "$id.c.tmp")
        val context = currentCoroutineContext()
        var keep = false
        try {
            val result = incoming.open().use { source ->
                VaultCipher.encrypt(source, SyncedOutput(temporary), key, id, BlobKind.CONTENT) {
                    context.ensureActive()
                    onProgress(it)
                }
            }
            val intact = temporary.inputStream().buffered().use { VaultCipher.matches(it, key, id, BlobKind.CONTENT, result) }
            if (!intact) throw IOException("The encrypted copy did not match the original")
            rename(temporary, content)

            val preview = Thumbnails.create(incoming.mimeType, result.size) { openBlob(id, BlobKind.CONTENT, key) }
            preview?.jpeg?.let { jpeg ->
                VaultCipher.encrypt(jpeg.inputStream(), SyncedOutput(thumbnail), key, id, BlobKind.THUMBNAIL)
            }
            syncFolder()
            context.ensureActive()

            val item = Item(
                id = id, albumId = albumId, name = incoming.name, mimeType = incoming.mimeType,
                size = result.size, sha256 = result.sha256, takenAt = incoming.takenAt,
                addedAt = System.currentTimeMillis(), modifiedAt = incoming.modifiedAt, folder = incoming.folder,
                favorite = incoming.favorite, durationMs = preview?.durationMs,
                wrappedKey = withMasterKey { VaultCipher.wrapFileKey(it, key, id) },
                hasThumbnail = preview?.jpeg != null,
            )
            val note = original?.invoke(id)
            // A cancelled save may or may not have reached the database, so it is never cancelled.
            // If it fails, the files stay until removeLeftovers can tell whether they are needed.
            keep = true
            withContext(NonCancellable) { dao.insertImported(item, note) }
            return item
        } finally {
            key.wipe()
            if (!keep) {
                temporary.delete()
                content.delete()
                thumbnail.delete()
            }
            adding.remove(id)
        }
    }

    /** The row goes first: without its wrapped key, a leftover blob is unreadable noise. */
    suspend fun delete(item: Item) {
        dao.deleteItem(item.id)
        blobFile(item.id, BlobKind.CONTENT).delete()
        blobFile(item.id, BlobKind.THUMBNAIL).delete()
    }

    /** Removes files left by an import that was killed, and leaves those still being added alone. */
    suspend fun removeLeftovers() {
        // Listed first: a file added after this cannot be mistaken for a leftover.
        val files = dir.listFiles().orEmpty()
        val busy = adding.toSet()
        val known = dao.itemIds().toHashSet()
        files.filter { it.name.substringBefore('.') !in busy }
            .filter { it.name.endsWith(".tmp") || (it.extension in setOf("c", "t") && it.nameWithoutExtension !in known) }
            .forEach { it.delete() }
    }

    fun newBlobOutput(id: String, kind: BlobKind): OutputStream = SyncedOutput(blobFile(id, kind))

    fun syncFolder() {
        runCatching {
            val fd = Os.open(dir.path, OsConstants.O_RDONLY, 0)
            try { Os.fsync(fd) } finally { Os.close(fd) }
        }
    }

    private fun rename(from: File, to: File) {
        if (!from.renameTo(to)) throw IOException("Could not save the encrypted file")
    }

    /** Reaches the disk before close() returns. */
    private class SyncedOutput(file: File) : FilterOutputStream(FileOutputStream(file)) {
        private var closed = false
        override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
        override fun close() {
            if (closed) return
            closed = true
            (out as FileOutputStream).use { it.flush(); it.fd.sync() }
        }
    }
}
