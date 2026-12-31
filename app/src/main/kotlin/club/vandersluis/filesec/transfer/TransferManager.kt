package club.vandersluis.filesec.transfer

import android.content.Context
import android.net.Uri
import android.os.StatFs
import club.vandersluis.filesec.data.Item
import club.vandersluis.filesec.data.OpenVault
import club.vandersluis.filesec.data.Original
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

data class Progress(val title: String, val done: Int, val total: Int, val fraction: Float, val stoppable: Boolean = true)

/** What to tell the user when a transfer ends. */
class Report(val title: String, val lines: List<String>, val favorites: List<Uri> = emptyList())

/**
 * Runs one long job at a time, kept alive by [TransferService]. A job holds the vault itself, so
 * it can finish after the interface has locked.
 */
class TransferManager(private val context: Context, private val scope: CoroutineScope) {
    private val reader = SourceReader(context)
    private val exporter = Exporter(context)
    private var job: Job? = null

    private val _progress = MutableStateFlow<Progress?>(null)
    val progress: StateFlow<Progress?> = _progress.asStateFlow()

    private val _report = MutableStateFlow<Report?>(null)
    val report: StateFlow<Report?> = _report.asStateFlow()

    val isBusy get() = _progress.value != null

    fun dismissReport() { _report.value = null }

    fun cancel() { if (_progress.value?.stoppable == true) job?.cancel() }

    /** [work] returns the report to show. False if another job is running. */
    @Synchronized
    fun start(title: String, total: Int = 1, stoppable: Boolean = true, work: suspend (update: (done: Int, fraction: Float) -> Unit) -> Report?): Boolean {
        if (isBusy) return false
        _report.value = null
        _progress.value = Progress(title, 0, total, 0f, stoppable)
        runCatching { TransferService.start(context) } // without it the job still runs while the app is visible
        job = scope.launch(Dispatchers.IO) {
            var report: Report? = null
            try {
                report = work { done, fraction -> _progress.value = Progress(title, done, total, fraction.coerceIn(0f, 1f), stoppable) }
            } catch (_: CancellationException) {
                report = Report("Stopped", listOf("$title was stopped. Files that were not finished are unchanged."))
            } catch (e: Exception) {
                report = Report("$title failed", listOf(e.message ?: "Unknown error"))
            } finally {
                _report.value = report
                _progress.value = null
            }
        }
        return true
    }

    fun startWithVault(vault: OpenVault, title: String, total: Int, stoppable: Boolean = true, work: suspend ((Int, Float) -> Unit) -> Report?): Boolean {
        if (isBusy || !vault.retain()) return false
        val started = start(title, total, stoppable) { update ->
            try { work(update) } finally { vault.release() }
        }
        if (!started) vault.release()
        return started
    }

    fun import(vault: OpenVault, uris: List<Uri>, albumId: String?): Boolean =
        startWithVault(vault, "Moving in", uris.size) { update ->
            var added = 0
            var lacksLocation = 0
            var notDeletable = 0
            val failed = mutableListOf<String>()
            uris.forEachIndexed { index, uri ->
                update(index, 0f)
                var name = "A file"
                try {
                    val source = reader.read(uri)
                    name = source.incoming.name
                    requireSpace(source.size)
                    vault.add(
                        source.incoming, albumId,
                        original = { id ->
                            Original(source.original.toString(), id, source.generation).takeIf { source.status == OriginalStatus.DELETABLE }
                        },
                        onProgress = { read -> source.size?.takeIf { it > 0 }?.let { update(index, read.toFloat() / it) } },
                    )
                    added++
                    when (source.status) {
                        OriginalStatus.MAY_LACK_LOCATION -> lacksLocation++
                        OriginalStatus.NOT_DELETABLE -> notDeletable++
                        OriginalStatus.DELETABLE -> Unit
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failed += "$name: ${e.message ?: "could not be read"}"
                }
            }
            Report(
                "Added ${files(added)}",
                buildList {
                    if (lacksLocation > 0) add(
                        "${files(lacksLocation)} may be missing their location, because Android did not give FileSec " +
                            "full access. The originals are still in main storage and FileSec will not offer to delete them.",
                    )
                    if (notDeletable > 0) add("${files(notDeletable)} still exist where they came from. Delete them there if you want only the vault copy.")
                    addAll(failed)
                },
            ).takeIf { it.lines.isNotEmpty() }
        }

    fun export(vault: OpenVault, items: List<Item>, tree: Uri?, remove: Boolean): Boolean =
        startWithVault(vault, if (remove) "Moving out" else "Exporting", items.size) { update ->
            var done = 0
            var otherFolder = 0
            var otherDate = 0
            val favorites = mutableListOf<Uri>()
            val failed = mutableListOf<String>()
            items.forEachIndexed { index, item ->
                update(index, 0f)
                try {
                    val exported = exporter.export(vault, item, tree) { update(index, it.toFloat() / item.size.coerceAtLeast(1)) }
                    if (remove) vault.delete(item)
                    done++
                    if (tree == null && item.folder != null && !exported.folderRestored) otherFolder++
                    if (!exported.dateRestored) otherDate++
                    if (tree == null && item.favorite) favorites += exported.uri
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failed += "${item.name}: ${e.message ?: "could not be written"}. It is still in the vault."
                }
            }
            Report(
                (if (remove) "Moved out " else "Exported ") + files(done),
                buildList {
                    if (done > 0) add("Every file was checked and is identical to the one you added.")
                    if (otherFolder > 0) add("${files(otherFolder)} could not go back to the original folder. Look in a folder named FileSec.")
                    if (otherDate > 0) add("Android did not allow restoring the modified date of ${files(otherDate)}. Dates stored inside the files are intact.")
                    addAll(failed)
                },
                favorites,
            )
        }

    /** Clears up after a job that was killed. */
    suspend fun removeLeftovers(vault: OpenVault) {
        if (isBusy || !vault.retain()) return
        try {
            withContext(Dispatchers.IO) {
                vault.removeLeftovers()
                exporter.removeUnfinished()
            }
        } finally {
            vault.release()
        }
    }

    fun requireSpace(bytes: Long?) {
        if (bytes == null) return
        val free = StatFs(context.noBackupFilesDir.path).availableBytes
        if (free < bytes + SPACE_MARGIN) throw IOException("Not enough free storage")
    }

    private companion object {
        const val SPACE_MARGIN = 50L * 1024 * 1024
        fun files(count: Int) = if (count == 1) "1 file" else "$count files"
    }
}
