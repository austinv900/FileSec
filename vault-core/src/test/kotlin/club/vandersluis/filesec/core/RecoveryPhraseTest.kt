package club.vandersluis.filesec.core

import org.junit.Assert.*
import org.junit.Test

/** Expected phrases are the 256-bit vectors from the reference BIP39 implementation. */
class RecoveryPhraseTest {
    private fun bytes(value: Int) = ByteArray(32) { value.toByte() }

    @Test fun `matches published vectors`() {
        assertEquals("abandon ".repeat(23) + "art", RecoveryPhrase.encode(bytes(0)).joinToString(" "))
        assertEquals("zoo ".repeat(23) + "vote", RecoveryPhrase.encode(bytes(0xff)).joinToString(" "))
        assertEquals(
            "legal winner thank year wave sausage worth useful legal winner thank year wave sausage worth useful " +
                "legal winner thank year wave sausage worth title",
            RecoveryPhrase.encode(bytes(0x7f)).joinToString(" "),
        )
    }

    @Test fun `round trips`() = repeat(200) {
        val secret = RecoveryPhrase.newSecret()
        assertArrayEquals(secret, RecoveryPhrase.decode(RecoveryPhrase.encode(secret).joinToString(" ")))
    }

    @Test fun `ignores case and spacing`() {
        val messy = "  " + "ABANDON \n\t".repeat(23) + "Art "
        assertArrayEquals(bytes(0), RecoveryPhrase.decode(messy))
    }

    @Test fun `rejects bad phrases`() {
        listOf("", "abandon", "abandon ".repeat(24), "abandon ".repeat(23) + "nonsense", "abandon ".repeat(24) + "art")
            .forEach { assertThrows(InvalidPhraseException::class.java) { RecoveryPhrase.decode(it) } }
    }
}
