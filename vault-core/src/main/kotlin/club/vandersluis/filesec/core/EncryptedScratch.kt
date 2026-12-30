package club.vandersluis.filesec.core

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * A temporary encrypted file that can be written in any order, for a video recorder that goes back
 * to fill in headers. Finished recordings are copied into the normal vault format.
 *
 * The key exists only in memory and is never saved, so after a crash the file is unreadable. Each
 * page is encrypted whole with a new random nonce every time it is written.
 */
class EncryptedScratch(private val file: File) : Closeable {
    private val key = randomBytes(KEY_BYTES)
    private val keySpec = SecretKeySpec(key, "AES")
    private val storage = RandomAccessFile(file, "rw").apply { setLength(0) }
    private var closed = false

    /** Recently used pages. Recorders make many small writes, mostly to the end and the header. */
    private val pages = object : LinkedHashMap<Long, Page>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<Long, Page>): Boolean {
            if (size <= CACHED_PAGES) return false
            save(eldest.key, eldest.value)
            return true
        }
    }

    var size = 0L
        private set

    private class Page(val data: ByteArray, var dirty: Boolean)

    @Synchronized
    fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        checkOpen()
        if (position >= size) return 0
        val count = minOf(length.toLong(), size - position).toInt()
        eachPage(position, count) { page, inPage, done, part -> page.data.copyInto(buffer, offset + done, inPage, inPage + part) }
        return count
    }

    @Synchronized
    fun write(position: Long, buffer: ByteArray, offset: Int, length: Int) {
        checkOpen()
        eachPage(position, length) { page, inPage, done, part ->
            buffer.copyInto(page.data, inPage, offset + done, offset + done + part)
            page.dirty = true
        }
        size = maxOf(size, position + length)
    }

    fun inputStream(): InputStream = object : InputStream() {
        private var position = 0L
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            val count = this@EncryptedScratch.read(position, buffer, offset, length)
            position += count
            return if (count == 0) -1 else count
        }
    }

    /** Deletes the file and forgets the key. */
    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        pages.values.forEach { it.data.wipe() }
        pages.clear()
        key.wipe()
        storage.close()
        file.delete()
    }

    private fun checkOpen() { if (closed) throw IOException("The recording is closed") }

    private inline fun eachPage(position: Long, length: Int, use: (Page, inPage: Int, done: Int, part: Int) -> Unit) {
        var done = 0
        while (done < length) {
            val at = position + done
            val inPage = (at % PAGE_BYTES).toInt()
            val part = minOf(PAGE_BYTES - inPage, length - done)
            use(load(at / PAGE_BYTES), inPage, done, part)
            done += part
        }
    }

    private fun load(index: Long): Page {
        pages[index]?.let { return it }
        val data = ByteArray(PAGE_BYTES)
        val at = index * STORED_BYTES
        if (at < storage.length()) {
            val stored = ByteArray(STORED_BYTES)
            storage.seek(at)
            storage.readFully(stored)
            // A page skipped over by a write further on was never saved and reads as zeros.
            if (stored.any { it != 0.toByte() }) {
                try {
                    cipher(Cipher.DECRYPT_MODE, index, stored).doFinal(stored, NONCE_BYTES, STORED_BYTES - NONCE_BYTES, data)
                } catch (e: GeneralSecurityException) {
                    throw IOException("The recording was damaged", e)
                }
            }
        }
        return Page(data, false).also { pages[index] = it }
    }

    private fun save(index: Long, page: Page) {
        if (page.dirty) {
            val nonce = randomBytes(NONCE_BYTES)
            val stored = ByteArray(STORED_BYTES)
            nonce.copyInto(stored)
            cipher(Cipher.ENCRYPT_MODE, index, nonce).doFinal(page.data, 0, PAGE_BYTES, stored, NONCE_BYTES)
            // setLength fills any gap with zeros, which load() recognizes.
            if (storage.length() < index * STORED_BYTES) storage.setLength(index * STORED_BYTES)
            storage.seek(index * STORED_BYTES)
            storage.write(stored)
        }
        page.data.wipe()
    }

    private fun cipher(mode: Int, index: Long, nonce: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, keySpec, GCMParameterSpec(TAG_BYTES * 8, nonce, 0, NONCE_BYTES))
        updateAAD(ByteBuffer.allocate(8).putLong(index).array())
    }

    private companion object {
        const val PAGE_BYTES = 256 * 1024
        const val NONCE_BYTES = 12
        const val TAG_BYTES = 16
        const val STORED_BYTES = NONCE_BYTES + PAGE_BYTES + TAG_BYTES
        const val CACHED_PAGES = 6
    }
}
