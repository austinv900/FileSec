package club.vandersluis.filesec.security

import android.content.Context
import android.security.keystore.KeyPermanentlyInvalidatedException
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import club.vandersluis.filesec.Disguise
import kotlinx.coroutines.suspendCancellableCoroutine
import javax.crypto.Cipher
import kotlin.coroutines.resume

object BiometricGate {
    fun isAvailable(context: Context) =
        BiometricManager.from(context).canAuthenticate(BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS

    suspend fun enable(activity: FragmentActivity, vaults: VaultManager) {
        val cipher = authenticate(activity, "Turn on fingerprint or face unlock", "Cancel", DeviceKeys.newBiometricEncryptCipher()) ?: return
        vaults.enableBiometric(cipher)
    }

    /** Returns a message when biometrics can no longer be used, otherwise null. */
    suspend fun unlock(activity: FragmentActivity, vaults: VaultManager): String? {
        val saved = vaults.config.value?.biometric ?: return null
        val cipher = try {
            DeviceKeys.biometricDecryptCipher(saved.iv)
        } catch (e: Exception) {
            if (e !is KeyPermanentlyInvalidatedException && e !is DeviceKeyLostException) return "Biometric unlock is not available right now."
            vaults.disableBiometric()
            return "Your fingerprints or face settings changed, so biometric unlock was turned off. Use your PIN, then turn it on again in Settings."
        }
        authenticate(activity, if (Disguise.current(activity) == null) "Unlock FileSec" else "Unlock", "Use PIN", cipher)?.let { vaults.unlockBiometric(it) }
        return null
    }

    private suspend fun authenticate(activity: FragmentActivity, title: String, cancel: String, cipher: Cipher): Cipher? =
        suspendCancellableCoroutine { result ->
            val prompt = BiometricPrompt(
                activity, ContextCompat.getMainExecutor(activity),
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(success: BiometricPrompt.AuthenticationResult) {
                        if (result.isActive) result.resume(success.cryptoObject?.cipher)
                    }
                    override fun onAuthenticationError(code: Int, message: CharSequence) {
                        if (result.isActive) result.resume(null)
                    }
                },
            )
            val info = BiometricPrompt.PromptInfo.Builder()
                .setTitle(title).setNegativeButtonText(cancel).setAllowedAuthenticators(BIOMETRIC_STRONG).build()
            prompt.authenticate(info, BiometricPrompt.CryptoObject(cipher))
            result.invokeOnCancellation { prompt.cancelAuthentication() }
        }
}
