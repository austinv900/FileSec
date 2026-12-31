package club.vandersluis.filesec.share

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import club.vandersluis.filesec.FileSecApp
import java.io.FileNotFoundException

/**
 * Lets other apps read shared files. Data is decrypted as it is read, so no plaintext file is
 * created. Not exported: only an app that was given a link through the share sheet can use it.
 */
class VaultShareProvider : ContentProvider() {
    private val registry get() = (context!!.applicationContext as FileSecApp).shares

    override fun onCreate() = true

    override fun getType(uri: Uri): String? = runCatching { registry.find(uri).mimeType }.getOrNull()

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor {
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(columns)
        runCatching { registry.find(uri) }.getOrNull()?.let { file ->
            cursor.addRow(
                columns.map {
                    when (it) {
                        OpenableColumns.DISPLAY_NAME -> file.name
                        OpenableColumns.SIZE -> file.size
                        "mime_type" -> file.mimeType
                        else -> null
                    }
                },
            )
        }
        return cursor
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Read only")
        val file = registry.find(uri)
        val reader = file.reader()
        val thread = HandlerThread("filesec-share").apply { start() }
        try {
            return context!!.getSystemService(StorageManager::class.java).openProxyFileDescriptor(
                ParcelFileDescriptor.MODE_READ_ONLY,
                object : ProxyFileDescriptorCallback() {
                    override fun onGetSize() = file.size

                    override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                        if (file.stopped) throw ErrnoException("read", OsConstants.EIO)
                        registry.touch()
                        return try {
                            reader.read(offset, data, size)
                        } catch (e: Exception) {
                            throw ErrnoException("read", OsConstants.EIO, e)
                        }
                    }

                    override fun onRelease() {
                        reader.close()
                        thread.quitSafely()
                    }
                },
                Handler(thread.looper),
            )
        } catch (e: Exception) {
            reader.close()
            thread.quitSafely()
            throw FileNotFoundException("Could not open the shared file").apply { initCause(e) }
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
}
