package club.vandersluis.filesec.core

import java.security.MessageDigest

class InvalidPhraseException(message: String) : IllegalArgumentException(message)

/** A 256-bit secret written as 24 BIP39 English words, with the standard 8-bit checksum. */
object RecoveryPhrase {
    const val WORD_COUNT = 24
    private const val BITS_PER_WORD = 11

    val words: List<String> by lazy {
        checkNotNull(javaClass.getResourceAsStream("/club/vandersluis/filesec/core/bip39-english.txt"))
            .bufferedReader().useLines { lines -> lines.filter(String::isNotBlank).toList() }
            .also { check(it.size == 2048) }
    }
    private val indexes by lazy { words.withIndex().associate { (index, word) -> word to index } }

    fun newSecret(): ByteArray = randomBytes(KEY_BYTES)

    fun encode(secret: ByteArray): List<String> {
        require(secret.size == KEY_BYTES)
        val data = secret + checksum(secret)
        return List(WORD_COUNT) { word ->
            var index = 0
            for (bit in word * BITS_PER_WORD until (word + 1) * BITS_PER_WORD) {
                index = (index shl 1) or ((data[bit / 8].toInt() shr (7 - bit % 8)) and 1)
            }
            words[index]
        }
    }

    /** Accepts any letter case and any whitespace between words. */
    fun decode(phrase: String): ByteArray {
        val entered = phrase.trim().lowercase(java.util.Locale.ROOT).split(Regex("\\s+")).filter(String::isNotEmpty)
        if (entered.size != WORD_COUNT) throw InvalidPhraseException("Expected $WORD_COUNT words, got ${entered.size}")
        val data = ByteArray(KEY_BYTES + 1)
        entered.forEachIndexed { position, word ->
            val index = indexes[word] ?: throw InvalidPhraseException("Word ${position + 1} is not in the word list")
            for (offset in 0 until BITS_PER_WORD) {
                if ((index shr (BITS_PER_WORD - 1 - offset)) and 1 == 1) {
                    val bit = position * BITS_PER_WORD + offset
                    data[bit / 8] = (data[bit / 8].toInt() or (1 shl (7 - bit % 8))).toByte()
                }
            }
        }
        val secret = data.copyOf(KEY_BYTES)
        if (data[KEY_BYTES] != checksum(secret)) throw InvalidPhraseException("A word is wrong or out of order")
        return secret
    }

    private fun checksum(secret: ByteArray): Byte = MessageDigest.getInstance("SHA-256").digest(secret)[0]
}
