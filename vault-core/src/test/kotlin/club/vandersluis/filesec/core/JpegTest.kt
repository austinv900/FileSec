package club.vandersluis.filesec.core

import org.junit.Assert.*
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageTypeSpecifier
import javax.imageio.ImageWriteParam

class JpegTest {
    private fun jpeg(progressive: Boolean = false): ByteArray {
        val image = BufferedImage(97, 61, BufferedImage.TYPE_INT_RGB)
        for (x in 0 until 97) for (y in 0 until 61) image.setRGB(x, y, (x * 2621) xor (y * 7919))
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val params = writer.defaultWriteParam
        if (progressive) params.progressiveMode = ImageWriteParam.MODE_DEFAULT
        val out = ByteArrayOutputStream()
        ImageIO.createImageOutputStream(out).use {
            writer.output = it
            writer.write(writer.getDefaultImageMetadata(ImageTypeSpecifier(image), params), IIOImage(image, null, null), params)
        }
        return out.toByteArray()
    }

    private fun segment(marker: Int, body: ByteArray): ByteArray {
        val length = body.size + 2
        return byteArrayOf(0xFF.toByte(), marker.toByte(), (length shr 8).toByte(), length.toByte()) + body
    }

    private fun insert(jpeg: ByteArray, vararg segments: ByteArray) =
        jpeg.copyOf(2) + segments.fold(ByteArray(0)) { all, next -> all + next } + jpeg.copyOfRange(2, jpeg.size)

    private fun littleEndianExif(orientation: Int) = "Exif\u0000\u0000II".toByteArray() +
        byteArrayOf(42, 0, 8, 0, 0, 0, 1, 0, 0x12, 1, 3, 0, 1, 0, 0, 0, orientation.toByte(), 0, 0, 0, 0, 0, 0, 0) +
        "GPS-SECRET".toByteArray()

    private fun pixels(bytes: ByteArray): IntArray =
        ImageIO.read(ByteArrayInputStream(bytes)).run { getRGB(0, 0, width, height, null, 0, width) }

    private fun ByteArray.has(text: String) = toString(Charsets.ISO_8859_1).contains(text)

    @Test fun `removes metadata and trailers but keeps pixels, profile and orientation`() {
        for (progressive in listOf(false, true)) {
            val original = jpeg(progressive)
            val dirty = insert(
                original,
                segment(0xE1, littleEndianExif(6)),
                segment(0xE1, "http://ns.adobe.com/xap/1.0/\u0000XMP-SECRET".toByteArray()),
                segment(0xE2, "ICC_PROFILE\u0000KEEP-ME".toByteArray()),
                segment(0xE2, "MPF\u0000MPF-SECRET".toByteArray()),
                segment(0xED, "Photoshop IPTC-SECRET".toByteArray()),
                segment(0xFE, "COMMENT-SECRET".toByteArray()),
            ) + "TRAILING-SECRET".toByteArray()
            val clean = Jpeg.withoutMetadata(dirty)
            assertFalse(clean.has("SECRET"))
            assertTrue(clean.has("KEEP-ME"))
            assertEquals(6, Jpeg.orientation(clean))
            val withoutFakeProfile = Jpeg.withoutMetadata(insert(original, segment(0xE1, littleEndianExif(6))))
            assertArrayEquals(pixels(original), pixels(withoutFakeProfile))
        }
    }

    @Test fun `sets orientation without touching other metadata`() {
        val dirty = insert(jpeg(), segment(0xE1, littleEndianExif(1)))
        val turned = Jpeg.withOrientation(dirty, 8)
        assertEquals(8, Jpeg.orientation(turned))
        assertEquals(dirty.size, turned.size)
        assertTrue(turned.has("GPS-SECRET"))
        assertEquals(3, Jpeg.orientation(Jpeg.withOrientation(jpeg(), 3)))
    }

    @Test fun `rejects damaged input instead of passing it on`() {
        val good = jpeg()
        listOf(ByteArray(0), "not a jpeg".toByteArray(), good.copyOf(good.size - 2), good.copyOf(30)).forEach {
            assertThrows(NotJpegException::class.java) { Jpeg.withoutMetadata(it) }
        }
    }
}
