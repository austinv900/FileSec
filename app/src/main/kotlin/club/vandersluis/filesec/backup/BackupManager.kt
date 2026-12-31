package club.vandersluis.filesec.backup

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import club.vandersluis.filesec.core.BackupFormat
import club.vandersluis.filesec.core.BackupManifest
import club.vandersluis.filesec.core.BlobKind
import club.vandersluis.filesec.data.Album
import club.vandersluis.filesec.data.Item
import club.vandersluis.filesec.data.OpenVault
import club.vandersluis.filesec.security.VaultManager
import club.vandersluis.filesec.transfer.Report
import club.vandersluis.filesec.transfer.TransferManager
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

/** Saves and restores the whole vault as one encrypted file. */
class BackupManager(private val context: Context, private val vaults: VaultManager, private val transfers: TransferManager) {
    private val resolver = context.contentResolver

    /** False if another transfer is running. */
    fun create(vault: OpenVault, destination: Uri): Boolean = transfers.startWithVault(vault, "Backing up", 1) { update ->
        try {
            val recovery = checkNotNull(vaults.config.value).recovery
            val items = vault.dao.itemsNow()
            val manifest = BackupManifest(
                vault.dao.albumsNow().map { BackupManifest.Album(it.id, it.name, it.createdAt) },
                items.map {
                    BackupManifest.Item(
                        id = it.id, albumId = it.albumId, name = it.name, mimeType = it.mimeType, size = it.size, sha256 = it.sha256,
                        takenAt = it.takenAt, addedAt = it.addedAt, modifiedAt = it.modifiedAt, folder = it.folder, favorite = it.favorite,
                        durationMs = it.durationMs, wrappedKey = it.wrappedKey, hasThumbnail = it.hasThumbnail,
                    )
                },
            )
            val files = items.flatMap { item ->
                listOfNotNull(BlobKind.CONTENT, BlobKind.THUMBNAIL.takeIf { item.hasThumbnail }).map { item.id to it }
            }
            val total = files.sumOf { (id, kind) -> vault.blobFile(id, kind).length() }.coerceAtLeast(1)
            // Writing is the first half of the progress bar and checking is the second.
            val counter = Counter(currentCoroutineContext()) { update(0, it / (2f * total)) }
            val blobs = files.asSequence().map { (id, kind) ->
                val file = vault.blobFile(id, kind)
                BackupFormat.Blob(id, kind, file.length()) { counter.count(file.inputStream()) }
            }
            val out = resolver.openOutputStream(destination, "wt") ?: throw IOException("The backup file could not be written")
            vault.withMasterKey { BackupFormat.write(out.buffered(), vault.vaultId, it, recovery, manifest, blobs) }
            val written = resolver.openInputStream(destination) ?: throw IOException("The backup file could not be checked")
            written.use { source -> vault.withMasterKey { BackupFormat.verify(counter.count(source.buffered()), it) } }
            Report(
                "Backup complete",
                listOf(
                    "The backup was read back and is complete. It holds ${items.size} ${if (items.size == 1) "item" else "items"}.",
                    "To restore it you need the recovery phrase that is active now. Keep a copy of the file somewhere other than this phone.",
                ),
            )
        } catch (e: Throwable) {
            runCatching { DocumentsContract.deleteDocument(resolver, destination) } // an incomplete backup is worse than none
            throw e
        }
    }

    /** Reads just enough to check that the phrase fits. Throws WrongKeyException or BackupException. */
    fun check(source: Uri, recoverySecret: ByteArray) {
        open(source).use { BackupFormat.open(it, recoverySecret) }
    }

    fun restore(source: Uri, recoverySecret: ByteArray, pin: CharArray): Boolean = transfers.start("Restoring") { update ->
        open(source).use { input ->
            val total = runCatching { resolver.openAssetFileDescriptor(source, "r")?.use { it.length } }.getOrNull()?.takeIf { it > 0 }
            transfers.requireSpace(total)
            val counter = Counter(currentCoroutineContext()) { if (total != null) update(0, it.toFloat() / total) }
            val backup = BackupFormat.open(counter.count(input), recoverySecret)
            vaults.restore(backup, pin) { vault ->
                backup.readBlobs { id, kind, _, content -> vault.newBlobOutput(id, kind).use { content.copyTo(it) } }
                vault.syncFolder()
                vault.dao.insertRestored(
                    backup.manifest.albums.map { Album(it.id, it.name, it.createdAt) },
                    backup.manifest.items.map {
                        Item(
                            id = it.id, albumId = it.albumId, name = it.name, mimeType = it.mimeType, size = it.size, sha256 = it.sha256,
                            takenAt = it.takenAt, addedAt = it.addedAt, modifiedAt = it.modifiedAt, folder = it.folder, favorite = it.favorite,
                            durationMs = it.durationMs, wrappedKey = it.wrappedKey, hasThumbnail = it.hasThumbnail,
                        )
                    },
                )
            }
            Report("Vault restored", listOf("${backup.manifest.items.size} items are back in the vault."))
        }
    }

    private fun open(source: Uri): InputStream =
        resolver.openInputStream(source)?.buffered(256 * 1024) ?: throw IOException("The backup file could not be opened")

    /** Counts bytes read across several streams and stops when the transfer is cancelled. */
    private class Counter(private val job: kotlin.coroutines.CoroutineContext, private val onCount: (Long) -> Unit) {
        private var total = 0L

        fun count(stream: InputStream): InputStream = object : FilterInputStream(stream) {
            override fun read() = super.read().also { if (it >= 0) add(1) }
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, len).also { if (it > 0) add(it) }
        }

        private fun add(count: Int) {
            job.ensureActive()
            total += count
            onCount(total)
        }
    }
}
