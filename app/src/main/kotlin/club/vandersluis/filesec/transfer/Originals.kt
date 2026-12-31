package club.vandersluis.filesec.transfer

import android.app.PendingIntent
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.net.toUri
import club.vandersluis.filesec.data.OpenVault
import club.vandersluis.filesec.data.Original

/** Deletes files from main storage after they have been moved into the vault. */
class Originals(private val context: Context) {
    /** [consent] opens Android's own confirmation. After it is accepted, call [confirmDeleted]. */
    class Plan(val media: List<Original>, val consent: PendingIntent?, val kept: Int)

    /** Deletes documents directly and prepares Android's confirmation for photos and videos. */
    suspend fun prepare(vault: OpenVault, originals: List<Original>): Plan {
        val media = mutableListOf<Original>()
        var kept = 0
        for (original in originals) {
            val uri = original.uri.toUri()
            if (uri.authority != MediaStore.AUTHORITY) {
                val unchanged = original.generation == null || documentDate(uri).let { it == null || it == original.generation }
                val deleted = unchanged && runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }.getOrDefault(false)
                if (!deleted) kept++
                vault.dao.forgetOriginal(original.uri)
                continue
            }
            when (generation(uri)) {
                null -> vault.dao.forgetOriginal(original.uri) // already gone
                original.generation -> if (media.size < MAX_PER_REQUEST) media += original
                else -> { // edited since it was copied, so the vault does not have this version
                    kept++
                    vault.dao.forgetOriginal(original.uri)
                }
            }
        }
        val consent = media.takeIf { it.isNotEmpty() }?.let { batch ->
            MediaStore.createDeleteRequest(context.contentResolver, batch.map { it.uri.toUri() })
        }
        return Plan(media, consent, kept)
    }

    suspend fun confirmDeleted(vault: OpenVault, media: List<Original>) =
        media.forEach { if (generation(it.uri.toUri()) == null) vault.dao.forgetOriginal(it.uri) }

    private fun generation(uri: Uri): Long? = runCatching {
        context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.GENERATION_MODIFIED), null, null, null)?.use {
            if (it.moveToFirst()) it.getLong(0) else null
        }
    }.getOrNull()

    private fun documentDate(uri: Uri): Long? = runCatching {
        context.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)?.use {
            if (it.moveToFirst()) it.number(DocumentsContract.Document.COLUMN_LAST_MODIFIED) else null
        }
    }.getOrNull()

    private companion object {
        const val MAX_PER_REQUEST = 1000
    }
}
