package club.vandersluis.filesec.security

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import club.vandersluis.filesec.core.*
import club.vandersluis.filesec.data.OpenVault
import club.vandersluis.filesec.data.VaultDb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import javax.crypto.Cipher

sealed interface UnlockResult {
    data object Opened : UnlockResult
    data class Wrong(val waitMs: Long) : UnlockResult
    data class Wait(val waitMs: Long) : UnlockResult
    data object DeviceKeyLost : UnlockResult
}

/** Owns the vault's configuration and decides when it is open. */
class VaultManager(private val context: Context) {
    private val configFile = ConfigFile(File(context.noBackupFilesDir, "vault.json"))
    private val dir = File(context.noBackupFilesDir, "vault")
    private val mutex = Mutex()

    private val _config = MutableStateFlow<VaultConfig?>(null)
    val config: StateFlow<VaultConfig?> = _config.asStateFlow()

    private val _open = MutableStateFlow<OpenVault?>(null)
    val open: StateFlow<OpenVault?> = _open.asStateFlow()

    /** Set when the configuration exists but is unreadable. The vault is then left untouched. */
    val configError: Throwable? = runCatching { _config.value = configFile.read() }.exceptionOrNull()

    /** The last vault opened. It may still be held by a transfer after locking. */
    private var latest: OpenVault? = null

    suspend fun create(pin: CharArray, recoverySecret: ByteArray) = onWorker {
        val masterKey = KeySlots.newMasterKey()
        val vaultId = VaultCipher.newId()
        prepareEmpty()
        val config = VaultConfig(
            vaultId,
            pin = KeySlots.createPin(masterKey, vaultId, pin, DeviceKeys),
            recovery = KeySlots.createRecovery(masterKey, vaultId, recoverySecret),
        )
        val vault = openVault(masterKey, vaultId)
        save(config)
        publish(vault)
    }

    /**
     * Fills a new vault from a backup. [fill] writes the files; the vault starts to exist only
     * when it returns, so an interrupted restore leaves nothing half-made.
     */
    suspend fun restore(backup: BackupFormat.Opened, pin: CharArray, fill: suspend (OpenVault) -> Unit) = onWorker {
        prepareEmpty()
        val pinSlot = KeySlots.createPin(backup.masterKey, backup.vaultId, pin, DeviceKeys)
        val vault = openVault(backup.masterKey.clone(), backup.vaultId)
        try {
            fill(vault)
            save(VaultConfig(backup.vaultId, pinSlot, backup.recovery))
        } catch (e: Throwable) {
            vault.release()
            dir.deleteRecursively()
            throw e
        }
        publish(vault)
    }

    suspend fun unlock(pin: CharArray): UnlockResult = onWorker {
        val config = requireConfig()
        remainingWait(config).let { if (it > 0) return@onWorker UnlockResult.Wait(it) }
        // Counted before checking, so killing the app mid-check does not earn a free guess.
        val failures = VaultConfig.Failures(config.failures.count + 1, SystemClock.elapsedRealtime(), bootCount())
        save(config.copy(failures = failures))
        val masterKey = try {
            KeySlots.openPin(config.pin, config.vaultId, pin, DeviceKeys)
        } catch (_: WrongKeyException) {
            return@onWorker UnlockResult.Wrong(UnlockThrottle.delayMillis(failures.count))
        } catch (_: DeviceKeyLostException) {
            save(config)
            return@onWorker UnlockResult.DeviceKeyLost
        }
        save(requireConfig().copy(failures = VaultConfig.Failures()))
        publish(openVault(masterKey, config.vaultId))
        UnlockResult.Opened
    }

    fun remainingWait(config: VaultConfig? = _config.value): Long {
        val failures = config?.failures ?: return 0
        val delay = UnlockThrottle.delayMillis(failures.count)
        val now = SystemClock.elapsedRealtime()
        // After a reboot the time that passed is unknown, so the wait starts over from boot.
        val since = if (failures.bootCount == bootCount() && now >= failures.atElapsedMs) now - failures.atElapsedMs else now
        return (delay - since).coerceAtLeast(0)
    }

    /** Checks a PIN while the vault is already open, before a sensitive change. */
    suspend fun confirmPin(pin: CharArray): UnlockResult = unlock(pin)

    suspend fun unlockBiometric(cipher: Cipher) = onWorker {
        val config = requireConfig()
        val masterKey = cipher.doFinal(requireNotNull(config.biometric).wrappedKey)
        publish(openVault(masterKey, config.vaultId))
    }

    suspend fun unlockPasskey(prfOutput: ByteArray) = onWorker {
        val config = requireConfig()
        val masterKey = KeySlots.openPasskey(requireNotNull(config.passkey).slot, config.vaultId, prfOutput, DeviceKeys)
        publish(openVault(masterKey, config.vaultId))
    }

    /** Throws WrongKeyException when the phrase belongs to another vault. */
    suspend fun recover(recoverySecret: ByteArray, newPin: CharArray) = onWorker {
        val config = requireConfig()
        val masterKey = KeySlots.openRecovery(config.recovery, config.vaultId, recoverySecret)
        DeviceKeys.ensureBinder()
        val pin = KeySlots.createPin(masterKey, config.vaultId, newPin, DeviceKeys)
        save(config.copy(pin = pin, failures = VaultConfig.Failures()))
        publish(openVault(masterKey, config.vaultId))
    }

    suspend fun changePin(newPin: CharArray) = change { config, key ->
        config.copy(pin = KeySlots.createPin(key, config.vaultId, newPin, DeviceKeys))
    }

    suspend fun changeRecovery(secret: ByteArray) = change { config, key ->
        config.copy(recovery = KeySlots.createRecovery(key, config.vaultId, secret))
    }

    suspend fun enableBiometric(cipher: Cipher) = change { config, key ->
        config.copy(biometric = VaultConfig.Biometric(cipher.iv, cipher.doFinal(key)))
    }

    suspend fun disableBiometric() = onWorker {
        save(requireConfig().copy(biometric = null))
        DeviceKeys.deleteBiometric()
    }

    suspend fun enablePasskey(credentialId: String, prfSalt: ByteArray, prfOutput: ByteArray) = change { config, key ->
        config.copy(
            passkey = VaultConfig.Passkey(
                credentialId, prfSalt, KeySlots.createPasskey(key, config.vaultId, prfOutput, DeviceKeys),
            ),
        )
    }

    suspend fun disablePasskey() = onWorker { save(requireConfig().copy(passkey = null)) }

    suspend fun setLockDelay(seconds: Int) = onWorker { save(requireConfig().copy(lockDelaySeconds = seconds)) }

    fun lock() {
        val vault = _open.value ?: return
        if (_open.compareAndSet(vault, null)) vault.release()
    }

    private suspend fun change(update: (VaultConfig, ByteArray) -> VaultConfig) = onWorker {
        val vault = checkNotNull(_open.value) { "Vault is locked" }
        save(vault.withMasterKey { update(requireConfig(), it) })
    }

    private fun publish(vault: OpenVault) {
        val previous = _open.value
        if (previous === vault) {
            vault.release() // openVault() took a second hold on the vault that was already open
        } else {
            _open.value = vault
            previous?.release()
        }
    }

    /**
     * Returns a vault held once for the caller. Reuses one that a transfer still holds, because
     * two connections to the same database would not see each other's changes.
     */
    private fun openVault(masterKey: ByteArray, vaultId: String): OpenVault {
        latest?.let { existing ->
            if (existing.vaultId == vaultId && existing.retain()) {
                if (existing.hasMasterKey(masterKey)) {
                    masterKey.wipe()
                    return existing
                }
                existing.release()
            }
        }
        dir.mkdirs()
        val databaseKey = KeySlots.databaseKey(masterKey, vaultId)
        val db = VaultDb.open(context, File(dir, "vault.db"), databaseKey)
        databaseKey.wipe()
        return OpenVault(masterKey, vaultId, dir, db).also { latest = it }
    }

    private fun prepareEmpty() {
        check(_config.value == null && configError == null) { "A vault already exists" }
        dir.deleteRecursively()
        dir.mkdirs()
        DeviceKeys.ensureBinder()
    }

    private fun save(config: VaultConfig) {
        configFile.write(config)
        _config.value = config
    }

    private fun requireConfig() = checkNotNull(_config.value) { "No vault" }

    private fun bootCount() = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)

    private suspend fun <T> onWorker(block: suspend () -> T): T =
        withContext(Dispatchers.Default) { mutex.withLock { block() } }
}
