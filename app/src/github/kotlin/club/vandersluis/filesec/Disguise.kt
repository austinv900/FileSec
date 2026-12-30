package club.vandersluis.filesec

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED
import android.content.pm.PackageManager.DONT_KILL_APP

/** Changes the name and icon in the launcher. Android's own settings still show FileSec. */
object Disguise {
    private const val PACKAGE = "club.vandersluis.filesec"
    private const val PLAIN = "FileSec"
    val names: List<String> = listOf("Calculator", "Notes", "Weather")

    private fun launcher(context: Context, name: String) = ComponentName(context, "$PACKAGE.launcher.$name")

    /** Null when the app appears as FileSec. */
    fun current(context: Context): String? = names.firstOrNull {
        context.packageManager.getComponentEnabledSetting(launcher(context, it)) == COMPONENT_ENABLED_STATE_ENABLED
    }

    fun set(context: Context, name: String?) {
        fun enable(component: ComponentName, enabled: Boolean) = context.packageManager.setComponentEnabledSetting(
            component, if (enabled) COMPONENT_ENABLED_STATE_ENABLED else COMPONENT_ENABLED_STATE_DISABLED, DONT_KILL_APP,
        )
        val chosen = name ?: PLAIN
        require(chosen == PLAIN || chosen in names)
        // The new entry is enabled first, so the app always has a way to be opened.
        enable(launcher(context, chosen), true)
        (names + PLAIN).filter { it != chosen }.forEach { enable(launcher(context, it), false) }
        // The share menu would otherwise still list FileSec by name.
        enable(ComponentName(context, "$PACKAGE.ShareTarget"), name == null)
    }
}
