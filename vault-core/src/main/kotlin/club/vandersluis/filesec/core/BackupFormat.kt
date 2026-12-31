package club.vandersluis.filesec.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class BackupException(message: String, cause: Throwable? = null) : IOException(message, cause)

@Serializable
data class BackupManifest(val albums: List<Album>, val items: List<Item>) {
    @Serializable
    data class Album(val id: String, val name: String, val createdAt: Long)

    @Serializable
    class Item(
        val id: String,
        val albumId: String?,
        val name: String,
        val mimeType: String,
        val size: Long,
        val sha256: ByteArray,
        val takenAt: Long,
        val addedAt: Long,
        val modifiedAt: Long? = null,
        val folder: String? = null,
        val favorite: Boolean = false,
        val durationMs: Long?,
        val wrappedKey: ByteArray,
        val hasThumbnail: Boolean,
    )
}

/**
 * One-file backup. Layout: magic, header length, header JSON, then one encrypted stream holding
 * the manifest and every blob.
 *
 * The header reveals only a vault ID and the recovery slot. It is authenticated as part of the
 * stream. Blobs are copied still encrypted, so making a backup never decrypts a file.
 */
object BackupFormat {
    private val magic = "FSVAULT1".toByteArray()
    private const val MAX_HEADER_BYTES = 64 * 1024
    private const val MAX_MANIFEST_BYTES = 256 * 1024 * 1024
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private class Header(val vaultId: String, val recovery: KeySlot, val salt: ByteArray)

    class Blob(val id: String, val kind: BlobKind, val length: Long, val open: () -> InputStream)

    /** Closes [destination]. */
    fun write(
        destination: OutputStream,
        vaultId: String,
        masterKey: ByteArray,
        recovery: KeySlot,
        manifest: BackupManifest,
        blobs: Sequence<Blob>,
    ) {
        require(recovery.method == KeySlot.Method.RECOVERY)
        val salt = randomBytes(KEY_BYTES)
        val header = json.encodeToString(Header(vaultId, recovery, salt)).toByteArray()
        val plain = DataOutputStream(destination)
        plain.write(magic)
        plain.writeInt(header.size)
        plain.write(header)

        val stream = VaultCipher.streaming(streamKey(masterKey, salt)).newEncryptingStream(plain, magic + header)
        DataOutputStream(stream).use { out ->
            val manifestBytes = json.encodeToString(manifest).toByteArray()
            out.writeInt(manifestBytes.size)
            out.write(manifestBytes)
            for (blob in blobs) {
                out.writeBoolean(true)
                out.writeUTF(blob.id)
                out.writeByte(blob.kind.ordinal)
                out.writeLong(blob.length)
                val copied = blob.open().use { it.copyTo(out) }
                if (copied != blob.length) throw BackupException("A vault file changed during backup")
            }
            out.writeBoolean(false)
        }
    }

    class Opened internal constructor(
        val vaultId: String,
        val masterKey: ByteArray,
        val recovery: KeySlot,
        val manifest: BackupManifest,
        private val input: DataInputStream,
    ) {
        /**
         * Reads every blob. Nothing may be made permanent until this returns: only then has the
         * backup been proven complete and unmodified.
         */
        fun readBlobs(onBlob: (id: String, kind: BlobKind, length: Long, content: InputStream) -> Unit) {
            val expected = manifest.items.flatMapTo(HashSet()) { item ->
                listOfNotNull(
                    item.id to BlobKind.CONTENT,
                    (item.id to BlobKind.THUMBNAIL).takeIf { item.hasThumbnail },
                )
            }
            // onBlob runs outside reading {} so that a full disk is not reported as a damaged backup.
            while (reading { input.readBoolean() }) {
                val (id, kind, length) = reading {
                    Triple(input.readUTF(), BlobKind.entries.getOrNull(input.readUnsignedByte()), input.readLong())
                }
                if (kind == null || length < 0 || !expected.remove(id to kind)) {
                    throw BackupException("Unexpected file in backup")
                }
                val content = LimitedStream(input, length)
                onBlob(id, kind, length, content)
                check(content.remaining == 0L) { "onBlob must read the whole file" }
            }
            if (reading { input.read() } != -1) throw BackupException("Unexpected data at the end of the backup")
            if (expected.isNotEmpty()) throw BackupException("Backup is missing ${expected.size} files")
        }
    }

    /** Throws [WrongKeyException] if the phrase belongs to a different backup. */
    fun open(source: InputStream, recoverySecret: ByteArray): Opened =
        open(source) { slot, vaultId -> KeySlots.openRecovery(slot, vaultId, recoverySecret) }

    /** Reads a finished backup back in full. Throws if anything is missing or damaged. */
    fun verify(source: InputStream, masterKey: ByteArray) {
        val buffer = ByteArray(64 * 1024)
        open(source) { _, _ -> masterKey }.readBlobs { _, _, _, content ->
            do { val read = content.read(buffer) } while (read >= 0)
        }
    }

    private fun open(source: InputStream, unlock: (KeySlot, String) -> ByteArray): Opened {
        val plain = DataInputStream(source)
        val (header, headerBytes) = reading {
            val found = ByteArray(magic.size).also(plain::readFully)
            if (!found.contentEquals(magic)) throw BackupException("Not a FileSec backup")
            val bytes = plain.readBlock(MAX_HEADER_BYTES)
            json.decodeFromString<Header>(bytes.decodeToString()) to bytes
        }
        val masterKey = unlock(header.recovery, header.vaultId)
        return reading {
            val stream = VaultCipher.streaming(streamKey(masterKey, header.salt))
                .newDecryptingStream(plain, magic + headerBytes)
            val input = DataInputStream(stream)
            val manifest = json.decodeFromString<BackupManifest>(input.readBlock(MAX_MANIFEST_BYTES).decodeToString())
            validate(manifest)
            Opened(header.vaultId, masterKey, header.recovery, manifest, input)
        }
    }

    /** IDs become file names on restore, so anything but a plain ID is refused. */
    private fun validate(manifest: BackupManifest) {
        val itemIds = manifest.items.map { it.id }
        val albumIds = manifest.albums.map { it.id }
        val valid = (itemIds + albumIds).all(VaultCipher::isValidId) &&
            itemIds.toSet().size == itemIds.size &&
            albumIds.toSet().size == albumIds.size &&
            manifest.items.all { it.albumId == null || it.albumId in albumIds }
        if (!valid) throw BackupException("Backup contents are invalid")
    }

    private inline fun <T> reading(block: () -> T): T = try {
        block()
    } catch (e: BackupException) {
        throw e
    } catch (e: IOException) {
        throw BackupException("Backup is damaged or incomplete", e)
    } catch (e: SerializationException) {
        throw BackupException("Backup is damaged or incomplete", e)
    }

    private fun DataInputStream.readBlock(limit: Int): ByteArray {
        val size = readInt()
        if (size !in 0..limit) throw BackupException("Backup is damaged or incomplete")
        val bytes = readNBytesCompat(size)
        if (bytes.size != size) throw BackupException("Backup is damaged or incomplete")
        return bytes
    }

    /** Grows with the data actually present. InputStream.readNBytes needs Android 13. */
    private fun InputStream.readNBytesCompat(size: Int): ByteArray =
        LimitedStream(this, size.toLong()).readBytes()

    private fun streamKey(masterKey: ByteArray, salt: ByteArray) = hkdf(masterKey, salt, "filesec/backup/v1")

    private class LimitedStream(private val source: InputStream, var remaining: Long) : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (remaining == 0L) return -1
            val read = reading { source.read(buffer, offset, minOf(length.toLong(), remaining).toInt()) }
            if (read < 0) throw BackupException("Backup is damaged or incomplete")
            remaining -= read
            return read
        }
    }
}
