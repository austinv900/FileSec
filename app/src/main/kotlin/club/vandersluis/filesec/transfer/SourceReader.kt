package club.vandersluis.filesec.transfer

import android.Manifest.permission.ACCESS_MEDIA_LOCATION
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import club.vandersluis.filesec.data.Incoming
import java.io.FileNotFoundException

/** What can be done with the original once its copy is safe in the vault. */
enum class OriginalStatus {
    /** FileSec can ask Android to delete it. */
    DELETABLE,

    /** Android may have hidden the location from us, so the original must not be offered for deletion. */
    MAY_LACK_LOCATION,

    /** The app that supplied it does not allow deletion. */
    NOT_DELETABLE,
}

class Source(
    val incoming: Incoming, val size: Long?, val original: Uri, val status: OriginalStatus,
    /** Changes when the original is edited. For documents this is the modified date. */
    val generation: Long?,
)

/** Reads names, dates and folders, and makes sure photos arrive with their location intact. */
class SourceReader(private val context: Context) {
    private val resolver: ContentResolver = context.contentResolver

    fun read(uri: Uri): Source {
        val media = asMediaItem(uri)
        if (media != null) runCatching { return readMedia(media) }
        return readOther(uri)
    }

    /** Media items can be read in full and deleted; the same photo through a document link cannot. */
    private fun asMediaItem(uri: Uri): Uri? = when {
        isMediaItem(uri) -> uri
        DocumentsContract.isDocumentUri(context, uri) ->
            runCatching { MediaStore.getMediaUri(context, uri) }.getOrNull()?.takeIf(::isMediaItem)
        else -> null
    }

    private fun isMediaItem(uri: Uri) =
        uri.authority == MediaStore.AUTHORITY && uri.pathSegments.firstOrNull() != "picker" &&
            uri.lastPathSegment?.toLongOrNull() != null

    private fun readMedia(uri: Uri): Source {
        val columns = arrayOf(
            MediaColumns.DISPLAY_NAME, MediaColumns.MIME_TYPE, MediaColumns.SIZE, MediaColumns.DATE_TAKEN,
            MediaColumns.DATE_MODIFIED, MediaColumns.RELATIVE_PATH, MediaColumns.IS_FAVORITE,
            MediaColumns.GENERATION_MODIFIED,
        )
        return resolver.query(uri, columns, null, null, null).use { row ->
            if (row == null || !row.moveToFirst()) throw FileNotFoundException("The file no longer exists")
            val type = row.text(MediaColumns.MIME_TYPE) ?: "application/octet-stream"
            val modified = row.number(MediaColumns.DATE_MODIFIED)?.times(1000)
            val isMedia = type.startsWith("image/") || type.startsWith("video/")
            val hasLocationAccess = context.checkSelfPermission(ACCESS_MEDIA_LOCATION) == PERMISSION_GRANTED
            Source(
                Incoming(
                    name = row.text(MediaColumns.DISPLAY_NAME) ?: "Untitled",
                    mimeType = type,
                    takenAt = row.number(MediaColumns.DATE_TAKEN) ?: modified ?: System.currentTimeMillis(),
                    modifiedAt = modified,
                    folder = row.text(MediaColumns.RELATIVE_PATH),
                    favorite = row.number(MediaColumns.IS_FAVORITE) == 1L,
                    // Without setRequireOriginal, Android blanks out the location in what we read.
                    open = { open(if (isMedia && hasLocationAccess) MediaStore.setRequireOriginal(uri) else uri) },
                ),
                size = row.number(MediaColumns.SIZE),
                original = uri,
                status = if (isMedia && !hasLocationAccess) OriginalStatus.MAY_LACK_LOCATION else OriginalStatus.DELETABLE,
                generation = row.number(MediaColumns.GENERATION_MODIFIED),
            )
        }
    }

    private fun readOther(uri: Uri): Source {
        var name: String? = null
        var size: Long? = null
        var modified: Long? = null
        var flags = 0L
        runCatching {
            resolver.query(uri, null, null, null, null)?.use { row ->
                if (row.moveToFirst()) {
                    name = row.text(OpenableColumns.DISPLAY_NAME)
                    size = row.number(OpenableColumns.SIZE)
                    modified = row.number(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    flags = row.number(DocumentsContract.Document.COLUMN_FLAGS) ?: 0
                }
            }
        }
        val type = resolver.getType(uri)
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.orEmpty().substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"
        val isMedia = type.startsWith("image/") || type.startsWith("video/")
        val deletable = DocumentsContract.isDocumentUri(context, uri) &&
            flags and DocumentsContract.Document.FLAG_SUPPORTS_DELETE.toLong() != 0L
        return Source(
            Incoming(name ?: "Untitled", type, modified ?: System.currentTimeMillis(), modified, open = { open(uri) }),
            size, uri,
            when {
                !deletable -> OriginalStatus.NOT_DELETABLE
                isMedia -> OriginalStatus.MAY_LACK_LOCATION
                else -> OriginalStatus.DELETABLE
            },
            generation = modified,
        )
    }

    private fun open(uri: Uri) = resolver.openInputStream(uri) ?: throw FileNotFoundException("The file could not be opened")
}

internal fun Cursor.text(column: String): String? =
    getColumnIndex(column).takeIf { it >= 0 && !isNull(it) }?.let(::getString)

internal fun Cursor.number(column: String): Long? =
    getColumnIndex(column).takeIf { it >= 0 && !isNull(it) }?.let(::getLong)
