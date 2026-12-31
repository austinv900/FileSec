package club.vandersluis.filesec.passkey

import android.app.Activity
import android.util.Base64
import androidx.credentials.CreatePublicKeyCredentialRequest
import androidx.credentials.CreatePublicKeyCredentialResponse
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetPublicKeyCredentialOption
import androidx.credentials.PublicKeyCredential
import androidx.credentials.exceptions.CreateCredentialCancellationException
import androidx.credentials.exceptions.CreateCredentialException
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import club.vandersluis.filesec.FileSecApp
import club.vandersluis.filesec.core.randomBytes
import club.vandersluis.filesec.core.wipe
import club.vandersluis.filesec.security.VaultManager
import org.json.JSONArray
import org.json.JSONObject

class PasskeyException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Unlocks with a passkey, without a server. The passkey's PRF extension returns a secret that is
 * always the same for the same input, and that secret helps unwrap the master key. The signature
 * is not checked: a forged reply would not contain the right secret.
 */
object PasskeyManager {
    /** Permanent. Passkeys belong to this domain, so changing it would strand every existing one. */
    const val DOMAIN = "filesec.vandersluis.club"

    /** True when done, false when the user backed out. */
    suspend fun enable(activity: Activity, vaults: VaultManager): Boolean {
        val salt = randomBytes(32)
        allowBriefExit(activity)
        val created = try {
            CredentialManager.create(activity).createCredential(activity, CreatePublicKeyCredentialRequest(creationJson(salt)))
        } catch (_: CreateCredentialCancellationException) {
            return false
        } catch (e: CreateCredentialException) {
            throw PasskeyException("The passkey could not be created. ${e.errorMessage ?: e.type}", e)
        }
        val response = JSONObject((created as CreatePublicKeyCredentialResponse).registrationResponseJson)
        val id = response.getString("id")
        // Most providers give the secret only when signing in, so ask once straight away.
        val secret = prfOutput(response) ?: signIn(activity, id, salt) ?: return false
        vaults.enablePasskey(id, salt, secret)
        secret.wipe()
        return true
    }

    /** True when unlocked, false when the user backed out. */
    suspend fun unlock(activity: Activity, vaults: VaultManager): Boolean {
        val passkey = vaults.config.value?.passkey ?: return false
        val secret = signIn(activity, passkey.credentialId, passkey.prfSalt) ?: return false
        vaults.unlockPasskey(secret)
        secret.wipe()
        return true
    }

    private suspend fun signIn(activity: Activity, credentialId: String, salt: ByteArray): ByteArray? {
        val option = GetPublicKeyCredentialOption(requestJson(credentialId, salt))
        allowBriefExit(activity)
        val result = try {
            CredentialManager.create(activity).getCredential(activity, GetCredentialRequest(listOf(option)))
        } catch (_: GetCredentialCancellationException) {
            return null
        } catch (e: GetCredentialException) {
            throw PasskeyException("The passkey could not be used. ${e.errorMessage ?: e.type}", e)
        }
        val credential = result.credential as? PublicKeyCredential ?: throw PasskeyException("The passkey could not be used.")
        return prfOutput(JSONObject(credential.authenticationResponseJson)) ?: throw PasskeyException(
            "Your passkey app does not support unlocking encrypted data (the PRF extension), so FileSec cannot use it. " +
                "Your other ways to unlock are unchanged. You can delete the FileSec passkey from that app.",
        )
    }

    /** Some passkey apps cover the whole screen, which would otherwise lock the vault. */
    private fun allowBriefExit(activity: Activity) = (activity.application as FileSecApp).autoLock.allowBriefExit()

    internal fun creationJson(salt: ByteArray): String = JSONObject()
        .put("challenge", randomBytes(32).base64Url())
        .put("rp", JSONObject().put("id", DOMAIN).put("name", "FileSec"))
        .put("user", JSONObject().put("id", randomBytes(16).base64Url()).put("name", "FileSec vault").put("displayName", "FileSec vault"))
        .put(
            "pubKeyCredParams",
            JSONArray().put(JSONObject().put("type", "public-key").put("alg", -7)).put(JSONObject().put("type", "public-key").put("alg", -257)),
        )
        .put(
            "authenticatorSelection",
            JSONObject().put("residentKey", "required").put("requireResidentKey", true).put("userVerification", "required"),
        )
        .put("attestation", "none")
        .put("timeout", TIMEOUT_MS)
        .put("extensions", prfInput(salt))
        .toString()

    internal fun requestJson(credentialId: String, salt: ByteArray): String = JSONObject()
        .put("challenge", randomBytes(32).base64Url())
        .put("rpId", DOMAIN)
        .put("allowCredentials", JSONArray().put(JSONObject().put("type", "public-key").put("id", credentialId)))
        .put("userVerification", "required")
        .put("timeout", TIMEOUT_MS)
        .put("extensions", prfInput(salt))
        .toString()

    private fun prfInput(salt: ByteArray) = JSONObject().put("prf", JSONObject().put("eval", JSONObject().put("first", salt.base64Url())))

    internal fun prfOutput(response: JSONObject): ByteArray? {
        val first = response.optJSONObject("clientExtensionResults")?.optJSONObject("prf")?.optJSONObject("results")
            ?.optString("first")?.takeIf { it.isNotEmpty() } ?: return null
        return Base64.decode(first, Base64.URL_SAFE).takeIf { it.size == 32 }
    }

    private fun ByteArray.base64Url() = Base64.encodeToString(this, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

    private const val TIMEOUT_MS = 120_000
}
