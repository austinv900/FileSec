package club.vandersluis.filesec.core

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class KeySlotsTest {
    private val master = KeySlots.newMasterKey()
    private val vault = VaultCipher.newId()
    private val cheap = Argon2Cost(memoryKib = 8 * 1024, iterations = 1)
    private val device = binder(1)

    private fun binder(seed: Int) = DeviceBinder {
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(ByteArray(32) { seed.toByte() }, "HmacSHA256")) }.doFinal(it)
    }

    @Test fun `pin slot opens only with the right pin, device and vault`() {
        val slot = KeySlots.createPin(master, vault, "483920".toCharArray(), device, cheap)
        assertArrayEquals(master, KeySlots.openPin(slot, vault, "483920".toCharArray(), device))
        assertThrows(WrongKeyException::class.java) { KeySlots.openPin(slot, vault, "483921".toCharArray(), device) }
        assertThrows(WrongKeyException::class.java) { KeySlots.openPin(slot, vault, "483920".toCharArray(), binder(2)) }
        assertThrows(WrongKeyException::class.java) {
            KeySlots.openPin(slot, VaultCipher.newId(), "483920".toCharArray(), device)
        }
    }

    @Test fun `non-ascii passwords work`() {
        val slot = KeySlots.createPin(master, vault, "pässwörd🔒".toCharArray(), device, cheap)
        assertArrayEquals(master, KeySlots.openPin(slot, vault, "pässwörd🔒".toCharArray(), device))
    }

    @Test fun `passkey slot needs the prf output and the device`() {
        val prf = randomBytes(32)
        val slot = KeySlots.createPasskey(master, vault, prf, device)
        assertArrayEquals(master, KeySlots.openPasskey(slot, vault, prf, device))
        assertThrows(WrongKeyException::class.java) { KeySlots.openPasskey(slot, vault, randomBytes(32), device) }
        assertThrows(WrongKeyException::class.java) { KeySlots.openPasskey(slot, vault, prf, binder(2)) }
    }

    @Test fun `recovery slot opens from the written words`() {
        val secret = RecoveryPhrase.newSecret()
        val slot = KeySlots.createRecovery(master, vault, secret)
        val phrase = RecoveryPhrase.encode(secret).joinToString(" ")
        assertArrayEquals(master, KeySlots.openRecovery(slot, vault, RecoveryPhrase.decode(phrase)))
        assertThrows(WrongKeyException::class.java) {
            KeySlots.openRecovery(slot, vault, RecoveryPhrase.newSecret())
        }
    }

    @Test fun `slots survive serialization and cannot be used as another method`() {
        val slot = KeySlots.createPin(master, vault, "123456".toCharArray(), device, cheap)
        val copy = Json.decodeFromString<KeySlot>(Json.encodeToString(slot))
        assertArrayEquals(master, KeySlots.openPin(copy, vault, "123456".toCharArray(), device))
        assertThrows(IllegalArgumentException::class.java) { KeySlots.openRecovery(copy, vault, ByteArray(32)) }
    }

    /** From the Argon2 reference implementation's test.c: version 0x13, t=2, m=2^16, p=1. */
    @Test fun `argon2id matches the reference implementation`() {
        val hash = KeySlots.argon2id("password".toCharArray(), "somesalt".toByteArray(), Argon2Cost(65536, 2, 1))
        assertEquals("09316115d5cf24ed5a15a31a3ba326e5cf32edc24702987c02b6566f61913cf7", hash.toHex())
    }

    @Test fun `throttle grows and is capped`() {
        assertEquals(0, UnlockThrottle.delayMillis(4))
        assertEquals(30_000, UnlockThrottle.delayMillis(5))
        assertEquals(3_600_000, UnlockThrottle.delayMillis(9))
        assertEquals(3_600_000, UnlockThrottle.delayMillis(Int.MAX_VALUE))
    }
}
