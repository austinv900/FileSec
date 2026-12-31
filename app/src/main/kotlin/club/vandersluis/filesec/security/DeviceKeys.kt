package club.vandersluis.filesec.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties.*
import android.security.keystore.StrongBoxUnavailableException
import club.vandersluis.filesec.core.DeviceBinder
import java.security.KeyStore
import java.security.KeyStoreException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The phone no longer has this vault's key, so only the recovery phrase can open it. */
class DeviceKeyLostException : Exception("This phone's secure key for the vault is missing")

/** Keys that live in the phone's secure hardware and can be used but never read. */
object DeviceKeys : DeviceBinder {
    private const val PROVIDER = "AndroidKeyStore"
    private const val BINDER = "filesec-device-v1"
    private const val BIOMETRIC = "filesec-biometric-v1"
    private const val AES = "AES/GCM/NoPadding"

    private fun store() = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun key(alias: String): SecretKey = try {
        store().getKey(alias, null) as? SecretKey
    } catch (e: KeyStoreException) {
        null
    } ?: throw DeviceKeyLostException()

    fun ensureBinder() {
        if (!store().containsAlias(BINDER)) generate(KEY_ALGORITHM_HMAC_SHA256, BINDER, PURPOSE_SIGN) {}
    }

    override fun bind(input: ByteArray): ByteArray =
        Mac.getInstance(KEY_ALGORITHM_HMAC_SHA256).apply { init(key(BINDER)) }.doFinal(input)

    /** A cipher that works once, after the user passes a strong biometric check. */
    fun newBiometricEncryptCipher(): Cipher {
        store().deleteEntry(BIOMETRIC)
        generate(KEY_ALGORITHM_AES, BIOMETRIC, PURPOSE_ENCRYPT or PURPOSE_DECRYPT) {
            setBlockModes(BLOCK_MODE_GCM)
            setEncryptionPaddings(ENCRYPTION_PADDING_NONE)
            setUserAuthenticationRequired(true)
            setUserAuthenticationParameters(0, AUTH_BIOMETRIC_STRONG)
            setInvalidatedByBiometricEnrollment(true)
        }
        return Cipher.getInstance(AES).apply { init(Cipher.ENCRYPT_MODE, key(BIOMETRIC)) }
    }

    /** Throws KeyPermanentlyInvalidatedException after a fingerprint or face is added. */
    fun biometricDecryptCipher(iv: ByteArray): Cipher =
        Cipher.getInstance(AES).apply { init(Cipher.DECRYPT_MODE, key(BIOMETRIC), GCMParameterSpec(128, iv)) }

    fun deleteBiometric() = store().deleteEntry(BIOMETRIC)

    private fun generate(algorithm: String, alias: String, purposes: Int, configure: KeyGenParameterSpec.Builder.() -> Unit) {
        fun attempt(strongBox: Boolean) = KeyGenerator.getInstance(algorithm, PROVIDER).run {
            init(KeyGenParameterSpec.Builder(alias, purposes).apply(configure).setIsStrongBoxBacked(strongBox).build())
            generateKey()
        }
        try {
            attempt(strongBox = true)
        } catch (_: StrongBoxUnavailableException) {
            attempt(strongBox = false)
        }
    }
}
