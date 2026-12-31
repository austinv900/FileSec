package club.vandersluis.filesec.core

import java.io.ByteArrayOutputStream

class NotJpegException(message: String) : IllegalArgumentException(message)

/**
 * JPEG metadata changes done purely in memory. AndroidX ExifInterface writes a temporary
 * plaintext file when saving, so it must not be used on vault content.
 */
object Jpeg {
    private const val SOI = 0xD8
    private const val EOI = 0xD9
    private const val SOS = 0xDA
    private const val APP0 = 0xE0
    private const val APP1 = 0xE1
    private const val APP2 = 0xE2
    private const val APP14 = 0xEE
    private const val APP15 = 0xEF
    private const val COMMENT = 0xFE
    private const val ORIENTATION_TAG = 0x0112
    private val exifHeader = "Exif\u0000\u0000".toByteArray()
    private val iccHeader = "ICC_PROFILE\u0000".toByteArray()

    /**
     * Returns a copy without location, dates, camera details, captions or embedded extras such as
     * motion-photo video. Pixels, color profile and orientation are kept.
     */
    fun withoutMetadata(jpeg: ByteArray): ByteArray {
        val orientation = orientation(jpeg)
        val out = ByteArrayOutputStream(jpeg.size)
        out.write(0xFF); out.write(SOI)
        if (orientation != 1) out.write(exifSegment(orientation))
        walk(jpeg) { marker, start, end ->
            val keep = when (marker) {
                APP0, APP14 -> true // JFIF, and the Adobe color transform needed to decode CMYK
                APP2 -> jpeg.hasAt(start + 4, iccHeader)
                in APP1..APP15, COMMENT -> false
                else -> true
            }
            if (keep) out.write(jpeg, start, end - start)
        }
        // Anything after the end marker (motion photo video, gain maps) is dropped with it.
        out.write(0xFF); out.write(EOI)
        return out.toByteArray()
    }

    /** EXIF orientation, 1 to 8. Missing or unreadable means 1 (upright). */
    fun orientation(jpeg: ByteArray): Int {
        val at = orientationOffset(jpeg) ?: return 1
        val value = if (at.littleEndian) jpeg.u8(at.offset) else jpeg.u8(at.offset + 1)
        return value.takeIf { it in 1..8 } ?: 1
    }

    /** Sets the orientation and leaves all other metadata alone. */
    fun withOrientation(jpeg: ByteArray, orientation: Int): ByteArray {
        require(orientation in 1..8)
        if (orientation(jpeg) == orientation) return jpeg
        val at = orientationOffset(jpeg)
        if (at != null) {
            return jpeg.clone().also {
                it[at.offset] = (if (at.littleEndian) orientation else 0).toByte()
                it[at.offset + 1] = (if (at.littleEndian) 0 else orientation).toByte()
            }
        }
        return jpeg.copyOf(2) + exifSegment(orientation) + jpeg.copyOfRange(2, jpeg.size)
    }

    private class Offset(val offset: Int, val littleEndian: Boolean)

    private fun orientationOffset(jpeg: ByteArray): Offset? {
        var found: Offset? = null
        walk(jpeg) { marker, start, end ->
            if (found == null && marker == APP1 && jpeg.hasAt(start + 4, exifHeader)) {
                found = findOrientation(jpeg, start + 4 + exifHeader.size, end)
            }
        }
        return found
    }

    private fun findOrientation(data: ByteArray, tiff: Int, end: Int): Offset? {
        if (tiff + 8 > end) return null
        val little = when {
            data.hasAt(tiff, "II".toByteArray()) -> true
            data.hasAt(tiff, "MM".toByteArray()) -> false
            else -> return null
        }
        fun u16(at: Int) =
            if (little) data.u8(at) or (data.u8(at + 1) shl 8) else (data.u8(at) shl 8) or data.u8(at + 1)
        fun u32(at: Int) =
            if (little) u16(at).toLong() or (u16(at + 2).toLong() shl 16) else (u16(at).toLong() shl 16) or u16(at + 2).toLong()

        val directory = tiff + u32(tiff + 4)
        if (directory + 2 > end) return null
        val count = u16(directory.toInt())
        for (index in 0 until count) {
            val entry = directory.toInt() + 2 + index * 12
            if (entry + 12 > end) return null
            if (u16(entry) == ORIENTATION_TAG) return Offset(entry + 8, little)
        }
        return null
    }

    private fun exifSegment(orientation: Int): ByteArray {
        val tiff = byteArrayOf(
            'M'.code.toByte(), 'M'.code.toByte(), 0, 42, 0, 0, 0, 8, // header, first directory at 8
            0, 1, // one entry
            0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, orientation.toByte(), 0, 0, // orientation, SHORT, count 1
            0, 0, 0, 0, // no next directory
        )
        val length = 2 + exifHeader.size + tiff.size
        return byteArrayOf(0xFF.toByte(), APP1.toByte(), (length shr 8).toByte(), length.toByte()) + exifHeader + tiff
    }

    /** Visits each segment between SOI and EOI. A scan's compressed data belongs to its SOS segment. */
    private inline fun walk(jpeg: ByteArray, visit: (marker: Int, start: Int, end: Int) -> Unit) {
        if (jpeg.size < 4 || jpeg.u8(0) != 0xFF || jpeg.u8(1) != SOI) throw NotJpegException("Not a JPEG")
        var at = 2
        while (true) {
            while (at + 1 < jpeg.size && jpeg.u8(at) == 0xFF && jpeg.u8(at + 1) == 0xFF) at++ // fill bytes
            if (at + 1 >= jpeg.size || jpeg.u8(at) != 0xFF) throw NotJpegException("Damaged JPEG")
            val marker = jpeg.u8(at + 1)
            if (marker == EOI) return
            if (at + 4 > jpeg.size) throw NotJpegException("Damaged JPEG")
            var end = at + 2 + ((jpeg.u8(at + 2) shl 8) or jpeg.u8(at + 3))
            if (end > jpeg.size || end < at + 4) throw NotJpegException("Damaged JPEG")
            if (marker == SOS) {
                // Inside scan data FF is followed by 00 (escaped) or D0..D7 (restart markers).
                while (end + 1 < jpeg.size && !(jpeg.u8(end) == 0xFF && jpeg.u8(end + 1).let { it != 0 && it !in 0xD0..0xD7 && it != 0xFF })) end++
                if (end + 1 >= jpeg.size) throw NotJpegException("Damaged JPEG")
            }
            visit(marker, at, end)
            at = end
        }
    }

    private fun ByteArray.u8(at: Int) = this[at].toInt() and 0xFF

    private fun ByteArray.hasAt(at: Int, expected: ByteArray): Boolean =
        at + expected.size <= size && expected.indices.all { this[at + it] == expected[it] }
}
