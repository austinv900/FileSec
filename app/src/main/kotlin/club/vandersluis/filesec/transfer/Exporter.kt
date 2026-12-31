package club.vandersluis.filesec.transfer

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import club.vandersluis.filesec.core.VaultCipher
import club.vandersluis.filesec.data.Item
import club.vandersluis.filesec.data.OpenVault
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.io.OutputStream

class Exported(val uri: Uri, val dateRestored: Boolean, val folderRestored: Boolean)

/** Writes decrypted files to main storage. This is the only code in FileSec that does. */
class Exporter(private val context: Context) {
    private val resolver: ContentResolver = context.contentResolver

    /** Keeps [removeUnfinished] away from a file that is still being written. */
    private val writing = Mutex()

    /** Returns only after the written file has been read back and matches the vault copy. */
    suspend fun export(vault: OpenVault, item: Item, tree: Uri?, onProgress: (Long) -> Unit): Exported = writing.withLock {
        if (tree != null) toTree(vault, item, tree, onProgress) else toMediaStore(vault, item, onProgress)
    }

    private suspend fun toMediaStore(vault: OpenVault, item: Item, onProgress: (Long) -> Unit): Exported {
        val target = targetFor(item)
        val values = ContentValues().apply {
            put(MediaColumns.DISPLAY_NAME, item.name)
            put(MediaColumns.MIME_TYPE, item.mimeType)
            put(MediaColumns.RELATIVE_PATH, target.folder)
            put(MediaColumns.IS_PENDING, 1) // hidden from other apps until complete
            if (item.isImage || item.isVideo) put(MediaColumns.DATE_TAKEN, item.takenAt)
        }
        val uri = insert(target.collection, values, item)
        return guarded(uri, { resolver.delete(uri, null, null) }) {
            write(vault, item, uri, onProgress)
            verify(item, uri)
            // Set before publishing, because Android records the date when it publishes the file.
            item.modifiedAt?.let { setModified(uri, it) }
            val published = resolver.update(uri, ContentValues().apply { put(MediaColumns.IS_PENDING, 0) }, null, null)
            if (published != 1) throw IOException("Android did not keep ${item.name}")
            Exported(uri, dateRestored = hasModified(uri, item.modifiedAt), folderRestored = target.folder == item.folder)
        }
    }

    private class Target(val collection: Uri, val folder: String)

    /** Android only accepts certain top-level folders for each kind of file. */
    private fun targetFor(item: Item): Target {
        val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
        val images = MediaStore.Images.Media.getContentUri(volume)
        val videos = MediaStore.Video.Media.getContentUri(volume)
        val downloads = MediaStore.Downloads.getContentUri(volume)
        val folder = item.folder?.takeIf { ".." !in it }
        return when (folder?.substringBefore('/')) {
            "DCIM", "Pictures" -> if (item.isImage) Target(images, folder) else if (item.isVideo) Target(videos, folder) else null
            "Movies" -> if (item.isVideo) Target(videos, folder) else null
            "Download" -> Target(downloads, folder)
            "Documents" -> Target(MediaStore.Files.getContentUri(volume), folder)
            else -> null
        } ?: when {
            item.isImage -> Target(images, "Pictures/FileSec/")
            item.isVideo -> Target(videos, "Movies/FileSec/")
            else -> Target(downloads, "Download/FileSec/")
        }
    }

    private fun insert(collection: Uri, values: ContentValues, item: Item): Uri = try {
        resolver.insert(collection, values)
    } catch (_: IllegalArgumentException) { // an unusual file type or folder
        values.put(MediaColumns.RELATIVE_PATH, "Download/FileSec/")
        resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
    } ?: throw IOException("Android did not allow creating ${item.name}")

    private suspend fun toTree(vault: OpenVault, item: Item, tree: Uri, onProgress: (Long) -> Unit): Exported {
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val uri = DocumentsContract.createDocument(resolver, parent, item.mimeType, item.name)
            ?: throw IOException("Could not create the file in that folder")
        return guarded(uri, { DocumentsContract.deleteDocument(resolver, uri) }) {
            write(vault, item, uri, onProgress)
            verify(item, uri)
            Exported(uri, dateRestored = item.modifiedAt == null, folderRestored = true)
        }
    }

    private inline fun <T> guarded(uri: Uri, remove: () -> Unit, block: () -> T): T = try {
        block()
    } catch (e: Throwable) {
        runCatching(remove).onFailure { e.addSuppressed(it) }
        throw e
    }

    private suspend fun write(vault: OpenVault, item: Item, uri: Uri, onProgress: (Long) -> Unit) {
        val context = currentCoroutineContext()
        val file = resolver.openFileDescriptor(uri, "w") ?: throw IOException("Could not write ${item.name}")
        file.use { descriptor ->
            val out: OutputStream = ParcelFileDescriptor.AutoCloseOutputStream(descriptor.dup())
            out.use {
                vault.readContent(item).use { input ->
                    val buffer = ByteArray(64 * 1024)
                    var written = 0L
                    while (true) {
                        context.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        written += read
                        onProgress(written)
                    }
                }
            }
            runCatching { descriptor.fileDescriptor.sync() } // some document providers do not support this
        }
    }

    private fun verify(item: Item, uri: Uri) {
        val (size, sha256) = resolver.openInputStream(uri)?.use(VaultCipher::digest) ?: throw IOException("Could not check ${item.name}")
        if (size != item.size || !sha256.contentEquals(item.sha256)) throw IOException("${item.name} was not written correctly")
    }

    private fun setModified(uri: Uri, millis: Long) {
        runCatching {
            @Suppress("DEPRECATION") // the only way to reach the file's date
            resolver.query(uri, arrayOf(MediaColumns.DATA), null, null, null)?.use {
                if (it.moveToFirst()) File(it.getString(0)).setLastModified(millis)
            }
        }
    }

    private fun hasModified(uri: Uri, millis: Long?): Boolean = millis == null || runCatching {
        resolver.query(uri, arrayOf(MediaColumns.DATE_MODIFIED), null, null, null)?.use {
            it.moveToFirst() && it.getLong(0) == millis / 1000
        }
    }.getOrNull() == true

    /** Deletes unfinished plaintext files from an export that was killed. */
    suspend fun removeUnfinished() = writing.withLock {
        runCatching<Unit> {
            val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val query = Bundle().apply {
                putString(
                    ContentResolver.QUERY_ARG_SQL_SELECTION,
                    "${MediaColumns.IS_PENDING} = 1 AND ${MediaColumns.OWNER_PACKAGE_NAME} = ?",
                )
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(context.packageName))
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            }
            resolver.query(collection, arrayOf(MediaColumns._ID), query, null)?.use {
                while (it.moveToNext()) resolver.delete(ContentUris.withAppendedId(collection, it.getLong(0)), null, null)
            }
        }
    }
}
