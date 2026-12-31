package club.vandersluis.filesec.core

import com.google.crypto.tink.subtle.Hkdf
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

const val KEY_BYTES = 32

/** Wrong secret, or the data was modified. The two cannot be told apart. */
class WrongKeyException(cause: Throwable? = null) : GeneralSecurityException("Wrong key or modified data", cause)

internal val random = SecureRandom()

fun randomBytes(size: Int): ByteArray = ByteArray(size).also(random::nextBytes)

fun ByteArray.wipe() = fill(0)

internal fun hkdf(secret: ByteArray, salt: ByteArray, info: String): ByteArray =
    Hkdf.computeHkdf("HmacSha256", secret, salt, info.toByteArray(), KEY_BYTES)

/** AES-256-GCM for small secrets. Output is a random 12-byte nonce followed by the ciphertext. */
internal object KeyWrap {
    private const val NONCE_BYTES = 12
    private const val TAG_BITS = 128

    fun wrap(key: ByteArray, plaintext: ByteArray, context: String): ByteArray {
        val nonce = randomBytes(NONCE_BYTES)
        return nonce + cipher(Cipher.ENCRYPT_MODE, key, nonce, 0, context).doFinal(plaintext)
    }

    fun unwrap(key: ByteArray, wrapped: ByteArray, context: String): ByteArray {
        if (wrapped.size < NONCE_BYTES + TAG_BITS / 8) throw WrongKeyException()
        try {
            return cipher(Cipher.DECRYPT_MODE, key, wrapped, 0, context)
                .doFinal(wrapped, NONCE_BYTES, wrapped.size - NONCE_BYTES)
        } catch (e: javax.crypto.BadPaddingException) { // includes AEADBadTagException
            throw WrongKeyException(e)
        }
    }

    private fun cipher(mode: Int, key: ByteArray, nonce: ByteArray, offset: Int, context: String) =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce, offset, NONCE_BYTES))
            updateAAD(context.toByteArray())
        }
}
