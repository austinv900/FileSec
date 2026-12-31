package club.vandersluis.filesec.camera

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import club.vandersluis.filesec.core.EncryptedScratch
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Gives a video recorder something that looks like a file but encrypts everything written to it.
 * The recorder writes to [descriptor]; after [finish], [read] returns the recording.
 */
class EncryptedRecording(context: Context) : AutoCloseable {
    private val scratch = EncryptedScratch(File(folder(context).apply { mkdirs() }, "${System.nanoTime()}.tmp"))
    private val thread = HandlerThread("filesec-recording").apply { start() }
    private val released = CountDownLatch(1)
    @Volatile private var failure: Exception? = null

    val descriptor: ParcelFileDescriptor = context.getSystemService(StorageManager::class.java).openProxyFileDescriptor(
        ParcelFileDescriptor.MODE_READ_WRITE,
        object : ProxyFileDescriptorCallback() {
            override fun onGetSize() = scratch.size
            override fun onRead(offset: Long, size: Int, data: ByteArray) = guarded { scratch.read(offset, data, 0, size) }
            override fun onWrite(offset: Long, size: Int, data: ByteArray) = guarded { scratch.write(offset, data, 0, size); size }
            override fun onFsync() = Unit
            override fun onRelease() {
                released.countDown()
                thread.quitSafely()
            }
        },
        Handler(thread.looper),
    )

    private inline fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (e: Exception) {
        failure = e
        throw ErrnoException("recording", OsConstants.EIO, e)
    }

    /** Waits until the recorder has let go of the file, so that nothing is still on its way. Blocks. */
    fun finish() {
        descriptor.close()
        if (!released.await(30, TimeUnit.SECONDS)) throw IOException("The recording did not finish")
        failure?.let { throw IOException("The recording could not be saved", it) }
        if (scratch.size == 0L) throw IOException("The recording is empty")
    }

    val size get() = scratch.size

    fun read(): InputStream = scratch.inputStream()

    override fun close() {
        runCatching { descriptor.close() }
        scratch.close()
    }

    companion object {
        private fun folder(context: Context) = File(context.noBackupFilesDir, "recording")

        /** Leftovers from a crash cannot be decrypted by anyone. Call before any recording starts. */
        fun removeLeftovers(context: Context) { folder(context).deleteRecursively() }
    }
}
