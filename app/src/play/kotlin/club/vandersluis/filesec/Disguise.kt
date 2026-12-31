package club.vandersluis.filesec

import android.content.Context

/** Google Play requires an app's name and icon to show what it does, so this build has no disguises. */
object Disguise {
    val names: List<String> = emptyList()
    fun current(context: Context): String? = null
    fun set(context: Context, name: String?) = Unit
}
