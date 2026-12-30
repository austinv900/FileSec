package club.vandersluis.filesec.core

/** How long to wait after consecutive wrong PINs. The app persists the failure count. */
object UnlockThrottle {
    private const val FREE_ATTEMPTS = 5
    private val delaysSeconds = longArrayOf(30, 60, 300, 900, 3600)

    fun delayMillis(failures: Int): Long =
        if (failures < FREE_ATTEMPTS) 0
        else delaysSeconds[(failures - FREE_ATTEMPTS).coerceAtMost(delaysSeconds.lastIndex)] * 1000
}
