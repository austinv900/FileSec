package club.vandersluis.filesec.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import club.vandersluis.filesec.BuildConfig
import club.vandersluis.filesec.Disguise
import club.vandersluis.filesec.core.RecoveryPhrase
import club.vandersluis.filesec.passkey.PasskeyManager
import club.vandersluis.filesec.security.BiometricGate
import club.vandersluis.filesec.security.UnlockResult
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class Sensitive { PIN, PHRASE, BIOMETRIC, PASSKEY }

private val lockDelays = listOf(0 to "Immediately", 30 to "After 30 seconds", 60 to "After 1 minute", 300 to "After 5 minutes")

@Composable
fun SettingsScreen(model: AppModel) {
    val vaults = model.app.vaults
    val config by vaults.config.collectAsStateWithLifecycle()
    val host = activity
    var asking by remember { mutableStateOf<Sensitive?>(null) }
    var allowed by remember { mutableStateOf<Sensitive?>(null) }
    var delays by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var disguise by remember { mutableStateOf(Disguise.current(host)) }
    var disguising by remember { mutableStateOf(false) }
    val backup = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val vault = vaults.open.value
        if (uri != null && vault != null && !model.app.backups.create(vault, uri)) model.message = AppModel.BUSY
    }

    if (allowed == Sensitive.PHRASE) {
        val secret = remember { RecoveryPhrase.newSecret() }
        return PhraseSetup(secret, busy) {
            busy = true
            model.attempt {
                try { vaults.changeRecovery(secret); model.message = "The new phrase is active. Backups you already made still open only with the old one." }
                finally { busy = false; allowed = null }
            }
        }
    }

    Page("Settings", onBack = model::back) { padding ->
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding)) {
            Section("Unlocking")
            SettingRow("Change PIN", null) { asking = Sensitive.PIN }
            val biometrics = config?.biometric != null
            Toggle(
                "Fingerprint or face unlock",
                if (biometrics || BiometricGate.isAvailable(host)) "Turns off by itself if the phone's biometrics change"
                else "Set up a fingerprint or secure face unlock in Android settings first",
                biometrics, enabled = biometrics || BiometricGate.isAvailable(host),
            ) { on -> if (on) asking = Sensitive.BIOMETRIC else model.attempt { vaults.disableBiometric() } }
            val passkey = config?.passkey != null
            Toggle(
                "Passkey",
                if (passkey) "Turning this off does not delete the passkey from your passkey app" else "Unlock with a passkey from Google Password Manager or another app",
                passkey, enabled = true,
            ) { on -> if (on) asking = Sensitive.PASSKEY else model.attempt { vaults.disablePasskey() } }
            SettingRow("Lock when leaving the app", lockDelays.firstOrNull { it.first == config?.lockDelaySeconds }?.second) { delays = true }
            SettingRow("New recovery phrase", "Replaces the current 24 words") { asking = Sensitive.PHRASE }

            Section("Backup")
            SettingRow("Back up the vault", "One encrypted file that opens with your recovery phrase") {
                model.app.autoLock.allowBriefExit()
                backup.launch("FileSec-${SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date())}.fsvault")
            }

            if (Disguise.names.isNotEmpty()) {
                Section("Disguise")
                SettingRow("App name and icon", disguise ?: "FileSec") { disguising = true }
            }

            Section("Good to know")
            Note("Uninstalling FileSec or clearing its data deletes the vault.")
            Note("Copies already in Google Photos or another cloud are not affected by moving a file into the vault.")
            Note("FileSec ${BuildConfig.VERSION_NAME} has no internet permission.")
        }
    }

    asking?.let { what ->
        ConfirmPinDialog(model, { asking = null }) {
            asking = null
            when (what) {
                Sensitive.PIN, Sensitive.PHRASE -> allowed = what
                Sensitive.BIOMETRIC -> model.attempt { BiometricGate.enable(host, vaults) }
                Sensitive.PASSKEY -> model.attempt { if (PasskeyManager.enable(host, vaults)) model.message = "Passkey unlock is on." }
            }
        }
    }
    if (allowed == Sensitive.PIN) AlertDialog(
        onDismissRequest = { allowed = null },
        title = { Text("Change PIN") },
        text = {
            NewPinForm("Save", busy) { pin ->
                busy = true
                model.attempt { try { vaults.changePin(pin); model.message = "PIN changed." } finally { busy = false; allowed = null } }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton({ allowed = null }) { Text("Cancel") } },
    )
    if (disguising) AlertDialog(
        onDismissRequest = { disguising = false },
        title = { Text("App name and icon") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("This changes how the app looks in your launcher. Android's settings and notifications still say FileSec. While disguised, FileSec is not offered in other apps' share menus. Your launcher may take a few seconds to update and may remove the old icon from the home screen.")
                for (name in listOf(null) + Disguise.names) Text(
                    name ?: "FileSec",
                    Modifier.fillMaxWidth().clickable { disguising = false; Disguise.set(host, name); disguise = name }.padding(vertical = 14.dp),
                    color = if (name == disguise) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                )
            }
        },
        confirmButton = { TextButton({ disguising = false }) { Text("Cancel") } },
    )
    if (delays) AlertDialog(
        onDismissRequest = { delays = false },
        title = { Text("Lock when leaving the app") },
        text = {
            Column {
                for ((seconds, label) in lockDelays) Text(
                    label,
                    Modifier.fillMaxWidth().clickable { delays = false; model.attempt { vaults.setLockDelay(seconds) } }.padding(vertical = 14.dp),
                )
            }
        },
        confirmButton = { TextButton({ delays = false }) { Text("Cancel") } },
    )
}

/** An unlocked phone left on a table should not be enough to change how the vault opens. */
@Composable
fun ConfirmPinDialog(model: AppModel, onDismiss: () -> Unit, onConfirmed: () -> Unit) {
    var pin by remember { mutableStateOf("") }
    var letters by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    Ask("Enter your current PIN", null, "Continue", onDismiss, enabled = pin.isNotEmpty() && !busy, content = {
        PinField(pin, { pin = it }, "Current PIN", letters)
        TextButton({ letters = !letters; pin = "" }) { Text(if (letters) "Number keyboard" else "Letter keyboard") }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }) {
        busy = true
        model.attempt {
            try {
                error = when (val result = model.app.vaults.unlock(pin.toCharArray())) {
                    UnlockResult.Opened -> null.also { onConfirmed() }
                    is UnlockResult.Wait -> "Try again in ${formatWait(result.waitMs)}."
                    is UnlockResult.Wrong -> "Wrong PIN."
                    UnlockResult.DeviceKeyLost -> "This phone's secure key is gone. Lock the vault and use your recovery phrase."
                }
            } finally {
                pin = ""
                busy = false
            }
        }
    }
}

@Composable
fun Section(title: String) = Text(
    title, Modifier.padding(16.dp, 20.dp, 16.dp, 4.dp), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
)

@Composable
fun Note(text: String) = Text(text, Modifier.padding(16.dp, 6.dp), style = MaterialTheme.typography.bodyMedium)

@Composable
fun SettingRow(title: String, detail: String?, onClick: () -> Unit) = ListItem(
    headlineContent = { Text(title) },
    supportingContent = detail?.let { { Text(it) } },
    modifier = Modifier.clickable(onClick = onClick),
)

@Composable
fun Toggle(title: String, detail: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) = ListItem(
    headlineContent = { Text(title) },
    supportingContent = { Text(detail) },
    trailingContent = { Switch(checked, onChange, enabled = enabled) },
)
