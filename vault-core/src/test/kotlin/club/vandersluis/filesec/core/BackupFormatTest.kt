package club.vandersluis.filesec.core

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.random.Random

class BackupFormatTest {
    private val master = KeySlots.newMasterKey()
    private val vault = VaultCipher.newId()
    private val secret = RecoveryPhrase.newSecret()
    private val slot = KeySlots.createRecovery(master, vault, secret)
    private val album = BackupManifest.Album(VaultCipher.newId(), "Holiday 🏖", 5)
    private val contents = List(3) { Random(it).nextBytes(100_000 * it + 7) }
    private val blobs = mutableMapOf<String, ByteArray>()

    private val items = contents.mapIndexed { index, plain ->
        val id = VaultCipher.newId()
        val key = VaultCipher.newFileKey()
        val out = ByteArrayOutputStream()
        val result = VaultCipher.encrypt(ByteArrayInputStream(plain), out, key, id, BlobKind.CONTENT)
        blobs[id] = out.toByteArray()
        BackupManifest.Item(id, album.id.takeIf { index > 0 }, "SECRET-NAME-$index.jpg", "image/jpeg", result.size,
            result.sha256, 1, 2, 3, "DCIM/Camera/", true, null, VaultCipher.wrapFileKey(master, key, id), false)
    }
    private val manifest = BackupManifest(listOf(album), items)

    private fun write(manifest: BackupManifest = this.manifest, include: Collection<String> = blobs.keys): ByteArray {
        val out = ByteArrayOutputStream()
        BackupFormat.write(out, vault, master, slot, manifest, include.asSequence().map { id ->
            val bytes = blobs.getValue(id)
            BackupFormat.Blob(id, BlobKind.CONTENT, bytes.size.toLong()) { ByteArrayInputStream(bytes) }
        })
        return out.toByteArray()
    }

    private fun restore(backup: ByteArray): Map<String, ByteArray> {
        val restored = mutableMapOf<String, ByteArray>()
        val opened = BackupFormat.open(ByteArrayInputStream(backup), secret)
        opened.readBlobs { id, _, _, content -> restored[id] = content.readBytes() }
        return restored
    }

    @Test fun `restores every file using only the phrase`() {
        val backup = write()
        val opened = BackupFormat.open(ByteArrayInputStream(backup), secret)
        assertEquals(vault, opened.vaultId)
        assertEquals(listOf(album), opened.manifest.albums)
        val restored = restore(backup)
        opened.manifest.items.forEachIndexed { index, item ->
            val key = VaultCipher.unwrapFileKey(opened.masterKey, item.wrappedKey, item.id)
            val plain = VaultCipher.decryptingStream(
                ByteArrayInputStream(restored.getValue(item.id)), key, item.id, BlobKind.CONTENT).readBytes()
            assertArrayEquals(contents[index], plain)
        }
    }

    @Test fun `verify accepts a good backup and rejects a damaged one`() {
        val backup = write()
        BackupFormat.verify(ByteArrayInputStream(backup), master)
        assertThrows(BackupException::class.java) {
            BackupFormat.verify(ByteArrayInputStream(backup.copyOf(backup.size - 1)), master)
        }
    }

    @Test fun `empty vault round trips`() {
        val empty = BackupManifest(emptyList(), emptyList())
        assertTrue(restore(write(empty, emptyList())).isEmpty())
    }

    @Test fun `file names are not readable in the backup`() {
        assertFalse(write().toString(Charsets.ISO_8859_1).contains("SECRET-NAME"))
    }

    @Test fun `wrong phrase is reported as such`() {
        assertThrows(WrongKeyException::class.java) {
            BackupFormat.open(ByteArrayInputStream(write()), RecoveryPhrase.newSecret())
        }
    }

    @Test fun `truncated or modified backups are rejected`() {
        val backup = write()
        for (length in listOf(0, 5, 100, backup.size / 2, backup.size - 1)) {
            assertThrows("cut at $length", BackupException::class.java) { restore(backup.copyOf(length)) }
        }
        for (position in listOf(0, backup.size / 2, backup.size - 1)) {
            val broken = backup.clone().also { it[position] = (it[position].toInt() xor 1).toByte() }
            assertThrows("byte $position", BackupException::class.java) { restore(broken) }
        }
    }

    @Test fun `missing or unexpected files are rejected`() {
        assertThrows(BackupException::class.java) { restore(write(include = blobs.keys.drop(1))) }
        assertThrows(BackupException::class.java) { restore(write(BackupManifest(listOf(album), items.drop(1)))) }
    }

    @Test fun `ids that could escape the vault folder are rejected`() {
        val evil = BackupManifest(listOf(BackupManifest.Album("../../evil", "x", 0)), emptyList())
        assertThrows(BackupException::class.java) { restore(write(evil, emptyList())) }
    }

    @Test fun `a storage error while restoring is not reported as damage`() {
        val error = assertThrows(IOException::class.java) {
            BackupFormat.open(ByteArrayInputStream(write()), secret).readBlobs { _, _, _, _ -> throw IOException("disk full") }
        }
        assertEquals("disk full", error.message)
    }
}
