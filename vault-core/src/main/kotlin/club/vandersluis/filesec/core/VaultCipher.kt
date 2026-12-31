package club.vandersluis.filesec.core

import com.google.crypto.tink.subtle.AesGcmHkdfStreaming
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.security.DigestInputStream
import java.security.MessageDigest

enum class BlobKind { CONTENT, THUMBNAIL }

class EncryptResult(val size: Long, val sha256: ByteArray)

/**
 * Encrypts vault files with Tink's streaming AES-256-GCM.
 *
 * Every file has its own random key. The file ID and kind are authenticated, so one encrypted
 * file cannot be swapped for another without detection.
 */
object VaultCipher {
    private const val SEGMENT_BYTES = 64 * 1024
    private val idPattern = Regex("[0-9a-f]{32}")

    fun newId(): String = randomBytes(16).toHex()

    fun isValidId(id: String): Boolean = idPattern.matches(id)

    fun newFileKey(): ByteArray = randomBytes(KEY_BYTES)

    fun wrapFileKey(masterKey: ByteArray, fileKey: ByteArray, id: String): ByteArray =
        KeyWrap.wrap(masterKey, fileKey, fileKeyContext(id))

    fun unwrapFileKey(masterKey: ByteArray, wrapped: ByteArray, id: String): ByteArray =
        KeyWrap.unwrap(masterKey, wrapped, fileKeyContext(id))

    /** Closing the returned stream writes the final segment and closes [destination]. */
    fun encryptingStream(destination: OutputStream, fileKey: ByteArray, id: String, kind: BlobKind): OutputStream =
        streaming(fileKey).newEncryptingStream(destination, blobContext(id, kind))

    /** Reads [source] to its end. Closes [destination] but not [source]. */
    fun encrypt(
        source: InputStream,
        destination: OutputStream,
        fileKey: ByteArray,
        id: String,
        kind: BlobKind,
        onProgress: (Long) -> Unit = {},
    ): EncryptResult {
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        encryptingStream(destination, fileKey, id, kind).use { out ->
            val input = DigestInputStream(source, digest)
            val buffer = ByteArray(SEGMENT_BYTES)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                out.write(buffer, 0, read)
                size += read
                onProgress(size)
            }
        }
        return EncryptResult(size, digest.digest())
    }

    /**
     * Random access to the decrypted content. Each segment is authenticated before any of it is
     * returned, and the last segment is checked here so that a shortened file fails on opening.
     */
    fun openSeekable(
        source: SeekableByteChannel,
        fileKey: ByteArray,
        id: String,
        kind: BlobKind,
    ): SeekableByteChannel {
        val channel = streaming(fileKey).newSeekableDecryptingChannel(source, blobContext(id, kind))
        // Tink needs one read before size() is available, and a zero-length read is enough for that.
        channel.read(ByteBuffer.allocate(0))
        val size = channel.size()
        if (size > 0) {
            channel.position(size - 1)
            if (channel.read(ByteBuffer.allocate(1)) != 1) throw IOException("Truncated vault file")
        } else if (channel.read(ByteBuffer.allocate(1)) != -1) {
            throw IOException("Corrupt vault file")
        }
        channel.position(0)
        return channel
    }

    fun decryptingStream(source: InputStream, fileKey: ByteArray, id: String, kind: BlobKind): InputStream =
        streaming(fileKey).newDecryptingStream(source, blobContext(id, kind))

    /** Decrypts everything and compares it with what was encrypted. Run before deleting an original. */
    fun matches(
        source: InputStream,
        fileKey: ByteArray,
        id: String,
        kind: BlobKind,
        expected: EncryptResult,
    ): Boolean = try {
        val (size, sha256) = digest(decryptingStream(source, fileKey, id, kind))
        size == expected.size && MessageDigest.isEqual(sha256, expected.sha256)
    } catch (_: IOException) {
        false
    }

    /** Size and SHA-256 of everything left in [input]. */
    fun digest(input: InputStream): Pair<Long, ByteArray> {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(SEGMENT_BYTES)
        var size = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
            size += read
        }
        return size to digest.digest()
    }

    internal fun streaming(key: ByteArray) =
        AesGcmHkdfStreaming(key, "HmacSha256", KEY_BYTES, SEGMENT_BYTES, 0)

    private fun fileKeyContext(id: String) = "filesec/file-key/v1/$id"

    private fun blobContext(id: String, kind: BlobKind) = "filesec/blob/v1/$id/$kind".toByteArray()
}

fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
