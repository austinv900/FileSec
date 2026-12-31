package club.vandersluis.filesec.security

import android.util.AtomicFile
import club.vandersluis.filesec.core.KeySlot
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** Everything needed to unlock. Holds no secrets: the master key appears only in wrapped form. */
@Serializable
class VaultConfig(
    val vaultId: String,
    val pin: KeySlot,
    val recovery: KeySlot,
    val biometric: Biometric? = null,
    val passkey: Passkey? = null,
    val failures: Failures = Failures(),
    val lockDelaySeconds: Int = 0,
) {
    @Serializable
    class Biometric(val iv: ByteArray, val wrappedKey: ByteArray)

    @Serializable
    class Passkey(val credentialId: String, val prfSalt: ByteArray, val slot: KeySlot)

    /** Uses time since boot, so changing the phone's clock does not shorten a wait. */
    @Serializable
    data class Failures(val count: Int = 0, val atElapsedMs: Long = 0, val bootCount: Int = 0)

    fun copy(
        pin: KeySlot = this.pin,
        recovery: KeySlot = this.recovery,
        biometric: Biometric? = this.biometric,
        passkey: Passkey? = this.passkey,
        failures: Failures = this.failures,
        lockDelaySeconds: Int = this.lockDelaySeconds,
    ) = VaultConfig(vaultId, pin, recovery, biometric, passkey, failures, lockDelaySeconds)
}

class ConfigFile(path: File) {
    private val file = AtomicFile(path)
    private val json = Json { ignoreUnknownKeys = true }

    /** Null means no vault. A file that exists but cannot be read throws, so it is never replaced. */
    fun read(): VaultConfig? {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return null
        return json.decodeFromString<VaultConfig>(file.readFully().decodeToString())
    }

    fun write(config: VaultConfig) {
        val out = file.startWrite()
        try {
            out.write(json.encodeToString(config).toByteArray())
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
    }
}
