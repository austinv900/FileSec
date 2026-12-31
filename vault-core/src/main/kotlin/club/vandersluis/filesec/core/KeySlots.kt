package club.vandersluis.filesec.core

import kotlinx.serialization.Serializable
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import java.nio.CharBuffer

/**
 * Mixes in a secret that cannot leave this device. On Android this is an HMAC with a
 * non-exportable Keystore key, so a copied vault cannot be attacked on another machine.
 */
fun interface DeviceBinder {
    fun bind(input: ByteArray): ByteArray
}

@Serializable
data class Argon2Cost(val memoryKib: Int = 64 * 1024, val iterations: Int = 3, val parallelism: Int = 1) {
    init {
        require(memoryKib in 8 * 1024..512 * 1024 && iterations in 1..20 && parallelism in 1..4) {
            "Unsupported Argon2 cost"
        }
    }
}

/** The master key, wrapped for one unlock method. Safe to store. */
@Serializable
data class KeySlot(
    val method: Method,
    val salt: ByteArray,
    val wrappedKey: ByteArray,
    val cost: Argon2Cost? = null,
) {
    enum class Method { PIN, PASSKEY, RECOVERY }

    // Generated equality would compare arrays by reference, so rule it out.
    override fun equals(other: Any?) = this === other
    override fun hashCode() = System.identityHashCode(this)
}

/**
 * Wraps one random master key separately for each unlock method, so changing a PIN or adding a
 * passkey never re-encrypts files. The biometric slot is wrapped by Android Keystore itself and
 * lives in the app module.
 */
object KeySlots {
    fun newMasterKey(): ByteArray = randomBytes(KEY_BYTES)

    /** Key for the database that holds names, albums and wrapped file keys. */
    fun databaseKey(masterKey: ByteArray, vaultId: String): ByteArray =
        hkdf(masterKey, vaultId.toByteArray(), "filesec/database/v1")

    fun createPin(
        masterKey: ByteArray,
        vaultId: String,
        pin: CharArray,
        binder: DeviceBinder,
        cost: Argon2Cost = Argon2Cost(),
    ): KeySlot = create(KeySlot.Method.PIN, masterKey, vaultId, cost) { salt -> pinKey(pin, salt, cost, binder) }

    fun openPin(slot: KeySlot, vaultId: String, pin: CharArray, binder: DeviceBinder): ByteArray =
        open(slot, KeySlot.Method.PIN, vaultId) {
            pinKey(pin, slot.salt, requireNotNull(slot.cost) { "PIN slot has no cost" }, binder)
        }

    /** [prfOutput] is the secret that the passkey's WebAuthn PRF extension returns for the slot's salt. */
    fun createPasskey(masterKey: ByteArray, vaultId: String, prfOutput: ByteArray, binder: DeviceBinder): KeySlot =
        create(KeySlot.Method.PASSKEY, masterKey, vaultId, null) { salt -> passkeyKey(prfOutput, salt, binder) }

    fun openPasskey(slot: KeySlot, vaultId: String, prfOutput: ByteArray, binder: DeviceBinder): ByteArray =
        open(slot, KeySlot.Method.PASSKEY, vaultId) { passkeyKey(prfOutput, slot.salt, binder) }

    /** Not bound to the device: the phrase has to work on a replacement phone. */
    fun createRecovery(masterKey: ByteArray, vaultId: String, secret: ByteArray): KeySlot =
        create(KeySlot.Method.RECOVERY, masterKey, vaultId, null) { salt -> recoveryKey(secret, salt) }

    fun openRecovery(slot: KeySlot, vaultId: String, secret: ByteArray): ByteArray =
        open(slot, KeySlot.Method.RECOVERY, vaultId) { recoveryKey(secret, slot.salt) }

    private inline fun create(
        method: KeySlot.Method,
        masterKey: ByteArray,
        vaultId: String,
        cost: Argon2Cost?,
        deriveKey: (ByteArray) -> ByteArray,
    ): KeySlot {
        require(masterKey.size == KEY_BYTES)
        val salt = randomBytes(SALT_BYTES)
        val key = deriveKey(salt)
        try {
            return KeySlot(method, salt, KeyWrap.wrap(key, masterKey, context(method, vaultId, cost)), cost)
        } finally {
            key.wipe()
        }
    }

    private inline fun open(
        slot: KeySlot,
        method: KeySlot.Method,
        vaultId: String,
        deriveKey: () -> ByteArray,
    ): ByteArray {
        require(slot.method == method) { "Expected a $method slot" }
        val key = deriveKey()
        try {
            return KeyWrap.unwrap(key, slot.wrappedKey, context(method, vaultId, slot.cost))
        } finally {
            key.wipe()
        }
    }

    private fun pinKey(pin: CharArray, salt: ByteArray, cost: Argon2Cost, binder: DeviceBinder): ByteArray {
        val stretched = argon2id(pin, salt, cost)
        try {
            return deviceKey(stretched, salt, binder, "filesec/pin/v1")
        } finally {
            stretched.wipe()
        }
    }

    private fun passkeyKey(prfOutput: ByteArray, salt: ByteArray, binder: DeviceBinder): ByteArray {
        require(prfOutput.size == KEY_BYTES) { "Unexpected PRF output size" }
        return deviceKey(prfOutput, salt, binder, "filesec/passkey/v1")
    }

    private fun deviceKey(secret: ByteArray, salt: ByteArray, binder: DeviceBinder, info: String): ByteArray {
        val bound = binder.bind(secret)
        val combined = secret + bound
        try {
            return hkdf(combined, salt, info)
        } finally {
            bound.wipe()
            combined.wipe()
        }
    }

    private fun recoveryKey(secret: ByteArray, salt: ByteArray): ByteArray {
        require(secret.size == KEY_BYTES)
        return hkdf(secret, salt, "filesec/recovery/v1")
    }

    internal fun argon2id(pin: CharArray, salt: ByteArray, cost: Argon2Cost): ByteArray {
        val encoded = Charsets.UTF_8.encode(CharBuffer.wrap(pin))
        val password = ByteArray(encoded.remaining()).also(encoded::get)
        encoded.array().wipe()
        try {
            val generator = Argon2BytesGenerator()
            generator.init(
                Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                    .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                    .withSalt(salt)
                    .withMemoryAsKB(cost.memoryKib)
                    .withIterations(cost.iterations)
                    .withParallelism(cost.parallelism)
                    .build(),
            )
            return ByteArray(KEY_BYTES).also { generator.generateBytes(password, it) }
        } finally {
            password.wipe()
        }
    }

    private fun context(method: KeySlot.Method, vaultId: String, cost: Argon2Cost?) =
        "filesec/slot/v1/$vaultId/$method/" +
            (cost?.run { "$memoryKib,$iterations,$parallelism" } ?: "none")

    private const val SALT_BYTES = 32
}
