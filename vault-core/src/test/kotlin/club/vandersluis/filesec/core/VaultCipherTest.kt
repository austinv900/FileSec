package club.vandersluis.filesec.core

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption.READ
import kotlin.random.Random

class VaultCipherTest {
    private val key = VaultCipher.newFileKey()
    private val id = VaultCipher.newId()

    private fun encrypt(plain: ByteArray): Pair<ByteArray, EncryptResult> {
        val out = ByteArrayOutputStream()
        val result = VaultCipher.encrypt(ByteArrayInputStream(plain), out, key, id, BlobKind.CONTENT)
        return out.toByteArray() to result
    }

    private fun <T> withChannel(bytes: ByteArray, block: (SeekableByteChannel) -> T): T {
        val file = Files.createTempFile("filesec", ".bin")
        try {
            Files.write(file, bytes)
            return Files.newByteChannel(file, READ).use(block)
        } finally {
            Files.delete(file)
        }
    }

    private fun readAll(channel: SeekableByteChannel, from: Long, count: Int): ByteArray {
        channel.position(from)
        val buffer = ByteBuffer.allocate(count)
        do { val read = channel.read(buffer) } while (read >= 0 && buffer.hasRemaining())
        return buffer.array().copyOf(buffer.position())
    }

    private fun decrypt(bytes: ByteArray, key: ByteArray = this.key, id: String = this.id, kind: BlobKind = BlobKind.CONTENT) =
        VaultCipher.decryptingStream(ByteArrayInputStream(bytes), key, id, kind).readBytes()

    @Test fun `round trips around segment boundaries, streaming and seekable`() {
        val segment = 64 * 1024
        val sizes = listOf(0, 1, 100, segment - 57, segment - 56, segment - 55, segment - 17, segment - 16, segment - 15,
            segment, segment + 1, 2 * segment - 72, 2 * segment - 71, 3 * segment + 12345)
        for (size in sizes) {
            val plain = Random(size).nextBytes(size)
            val (encrypted, result) = encrypt(plain)
            assertEquals(size.toLong(), result.size)
            assertArrayEquals("stream $size", plain, decrypt(encrypted))
            withChannel(encrypted) {
                val channel = VaultCipher.openSeekable(it, key, id, BlobKind.CONTENT)
                assertEquals("size $size", size.toLong(), channel.size())
                assertArrayEquals("seekable $size", plain, readAll(channel, 0, size + 10))
            }
            assertTrue(VaultCipher.matches(ByteArrayInputStream(encrypted), key, id, BlobKind.CONTENT, result))
        }
    }

    @Test fun `random seeks return the right bytes`() {
        val random = Random(7)
        val plain = random.nextBytes(500_000)
        withChannel(encrypt(plain).first) {
            val channel = VaultCipher.openSeekable(it, key, id, BlobKind.CONTENT)
            repeat(300) {
                val from = random.nextInt(plain.size)
                val count = random.nextInt(1, 100_000)
                val expected = plain.copyOfRange(from, minOf(from + count, plain.size))
                assertArrayEquals(expected, readAll(channel, from.toLong(), count))
            }
        }
    }

    @Test fun `any modified byte is detected`() {
        val (encrypted, result) = encrypt(Random(1).nextBytes(150_000))
        for (position in listOf(0, 1, 20, 39, 40, 5_000, 65_535, 65_536, 131_072, encrypted.size - 1)) {
            val broken = encrypted.clone().also { it[position] = (it[position].toInt() xor 1).toByte() }
            assertThrows("byte $position", IOException::class.java) { decrypt(broken) }
            assertFalse(VaultCipher.matches(ByteArrayInputStream(broken), key, id, BlobKind.CONTENT, result))
        }
    }

    @Test fun `truncation is detected when opening`() {
        val (encrypted, result) = encrypt(Random(2).nextBytes(200_000))
        for (length in listOf(0, 10, 40, 65_536, 131_072, encrypted.size - 1)) {
            val cut = encrypted.copyOf(length)
            assertThrows("stream $length", IOException::class.java) { decrypt(cut) }
            assertThrows("seekable $length", IOException::class.java) {
                withChannel(cut) { VaultCipher.openSeekable(it, key, id, BlobKind.CONTENT) }
            }
            assertFalse(VaultCipher.matches(ByteArrayInputStream(cut), key, id, BlobKind.CONTENT, result))
        }
    }

    @Test fun `swapped file, kind or key is detected`() {
        val (encrypted, _) = encrypt(ByteArray(1000))
        assertThrows(IOException::class.java) { decrypt(encrypted, id = VaultCipher.newId()) }
        assertThrows(IOException::class.java) { decrypt(encrypted, kind = BlobKind.THUMBNAIL) }
        assertThrows(IOException::class.java) { decrypt(encrypted, key = VaultCipher.newFileKey()) }
    }

    @Test fun `matches rejects different content`() {
        val (encrypted, _) = encrypt(ByteArray(1000))
        val (_, other) = encrypt(ByteArray(1000) { 1 })
        assertFalse(VaultCipher.matches(ByteArrayInputStream(encrypted), key, id, BlobKind.CONTENT, other))
    }

    @Test fun `file keys are tied to master key and id`() {
        val master = KeySlots.newMasterKey()
        val wrapped = VaultCipher.wrapFileKey(master, key, id)
        assertArrayEquals(key, VaultCipher.unwrapFileKey(master, wrapped, id))
        assertThrows(WrongKeyException::class.java) { VaultCipher.unwrapFileKey(master, wrapped, VaultCipher.newId()) }
        assertThrows(WrongKeyException::class.java) { VaultCipher.unwrapFileKey(KeySlots.newMasterKey(), wrapped, id) }
        assertThrows(WrongKeyException::class.java) { VaultCipher.unwrapFileKey(master, wrapped.copyOf(8), id) }
    }

    @Test fun `only plain ids are valid`() {
        assertTrue(VaultCipher.isValidId(VaultCipher.newId()))
        listOf("", "../../etc/passwd", "A".repeat(32), "a".repeat(31), "a".repeat(32) + "\n").forEach {
            assertFalse(it, VaultCipher.isValidId(it))
        }
    }
}
