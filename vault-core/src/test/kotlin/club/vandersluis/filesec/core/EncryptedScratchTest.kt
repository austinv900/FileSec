package club.vandersluis.filesec.core

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.random.Random

class EncryptedScratchTest {
    private val file = File.createTempFile("scratch", ".tmp")

    @Test fun `behaves like a normal file under random writes`() {
        val random = Random(5)
        val expected = ByteArray(6_000_000)
        var size = 0
        EncryptedScratch(file).use { scratch ->
            repeat(400) {
                val length = random.nextInt(1, 60_000)
                val at = if (it % 3 == 0) random.nextInt(expected.size - length) else minOf(size, expected.size - length)
                val data = random.nextBytes(length)
                scratch.write(at.toLong(), data, 0, length)
                data.copyInto(expected, at)
                size = maxOf(size, at + length)
            }
            assertEquals(size.toLong(), scratch.size)
            assertArrayEquals(expected.copyOf(size), scratch.inputStream().readBytes())
        }
        assertFalse("deleted on close", file.exists())
    }

    @Test fun `gaps read as zeros`() = EncryptedScratch(file).use { scratch ->
        scratch.write(5_000_000, byteArrayOf(7), 0, 1)
        val all = scratch.inputStream().readBytes()
        assertEquals(5_000_001, all.size)
        assertEquals(7, all.sumOf { it.toInt() })
    }

    @Test fun `content on disk is not readable and tampering is detected`() {
        EncryptedScratch(file).use { scratch ->
            val text = "PLAINTEXT-MARKER".repeat(200_000).toByteArray()
            scratch.write(0, text, 0, text.size)
            assertFalse(file.readText(Charsets.ISO_8859_1).contains("PLAINTEXT"))
            RandomAccessFile(file, "rw").use { it.seek(5000); val b = it.read(); it.seek(5000); it.write(b xor 1) }
            assertThrows(IOException::class.java) { scratch.inputStream().readBytes() }
        }
    }
}
