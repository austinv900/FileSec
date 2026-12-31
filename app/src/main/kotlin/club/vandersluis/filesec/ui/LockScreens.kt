package club.vandersluis.filesec.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import club.vandersluis.filesec.Disguise
import club.vandersluis.filesec.R
import club.vandersluis.filesec.core.InvalidPhraseException
import club.vandersluis.filesec.core.RecoveryPhrase
import club.vandersluis.filesec.core.WrongKeyException
import club.vandersluis.filesec.passkey.PasskeyManager
import club.vandersluis.filesec.security.BiometricGate
import club.vandersluis.filesec.security.DeviceKeyLostException
import club.vandersluis.filesec.security.UnlockResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
private fun CenteredPage(title: String, content: @Composable ColumnScope.() -> Unit) = Surface(Modifier.fillMaxSize()) {
    Box(Modifier.fillMaxSize().safeDrawingPadding(), Alignment.Center) {
        Column(
            Modifier.widthIn(max = 420.dp).verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Icon(painterResource(R.drawable.ic_lock), null, Modifier.size(48.dp).align(Alignment.CenterHorizontally), MaterialTheme.colorScheme.primary)
            Text(title, Modifier.fillMaxWidth(), style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
            content()
        }
    }
}

@Composable
fun BrokenScreen() = CenteredPage("The vault settings could not be read") {
    Text("Your encrypted files have not been changed. Restarting the phone may help. Do not clear the app's data or uninstall it: that would delete the vault.")
}

@Composable
fun SetupScreen(model: AppModel) {
    var restoring by remember { mutableStateOf(false) }
    if (restoring) return RestoreScreen(model) { restoring = false }
    var pin by remember { mutableStateOf<CharArray?>(null) }
    var busy by remember { mutableStateOf(false) }
    val secret = remember { RecoveryPhrase.newSecret() }

    val chosen = pin
    if (chosen == null) {
        CenteredPage("Set up your vault") {
            Text("Choose a PIN to open FileSec. Files you move in are encrypted on this phone. There is no account, and nobody can reset the PIN for you.")
            NewPinForm("Continue", busy = false) { pin = it }
            TextButton({ restoring = true }) { Text("Restore a backup instead") }
        }
    } else {
        PhraseSetup(secret, busy) {
            busy = true
            model.attempt { try { model.app.vaults.create(chosen, secret) } finally { busy = false } }
        }
    }
}

/** Shows the phrase, then checks that it was written down. */
@Composable
fun PhraseSetup(secret: ByteArray, busy: Boolean, onConfirmed: () -> Unit) {
    val words = remember { RecoveryPhrase.encode(secret) }
    var checking by remember { mutableStateOf(false) }
    if (!checking) {
        CenteredPage("Write down your recovery phrase") {
            Text("These 24 words are the only way back in if you forget your PIN, and the only way to open a backup on another phone. They will not be shown again. Write them on paper and keep it somewhere safe.")
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly) {
                for (column in 0..1) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (index in column * 12 until column * 12 + 12) Text(
                        "%2d  %s".format(index + 1, words[index]),
                        Modifier.testTag("word$index"), fontFamily = FontFamily.Monospace,
                    )
                }
            }
            BusyButton("I wrote them down", busy = false) { checking = true }
        }
    } else {
        val asked = remember { (0 until RecoveryPhrase.WORD_COUNT).shuffled().take(3).sorted() }
        val answers = remember { mutableStateMapOf<Int, String>() }
        CenteredPage("Check your phrase") {
            for (index in asked) OutlinedTextField(
                answers[index].orEmpty(), { answers[index] = it },
                label = { Text("Word ${index + 1}") }, singleLine = true,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth().testTag("answer$index"),
            )
            BusyButton("Finish", busy, enabled = asked.all { answers[it].orEmpty().trim().equals(words[it], ignoreCase = true) }, onClick = onConfirmed)
            TextButton({ checking = false }, enabled = !busy) { Text("Show the words again") }
        }
    }
}

@Composable
fun UnlockScreen(model: AppModel) {
    var recovering by remember { mutableStateOf(false) }
    if (recovering) return RecoverScreen(model) { recovering = false }

    val vaults = model.app.vaults
    val config by vaults.config.collectAsStateWithLifecycle()
    val host = activity
    var pin by remember { mutableStateOf("") }
    var letters by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var wait by remember { mutableLongStateOf(vaults.remainingWait()) }

    LaunchedEffect(config?.failures) {
        while (true) {
            wait = vaults.remainingWait()
            if (wait <= 0) break
            delay(500)
        }
    }

    fun biometric() = model.attempt { BiometricGate.unlock(host, vaults)?.let { error = it } }
    fun submit() {
        if (pin.isEmpty() || busy || wait > 0) return
        busy = true
        error = null
        model.attempt {
            try {
                when (val result = vaults.unlock(pin.toCharArray())) {
                    UnlockResult.Opened -> Unit
                    is UnlockResult.Wrong -> error = "Wrong PIN."
                    is UnlockResult.Wait -> wait = result.waitMs
                    UnlockResult.DeviceKeyLost -> error = "This phone's secure key for the vault is gone. Use your recovery phrase."
                }
            } finally {
                pin = ""
                busy = false
            }
        }
    }

    // Prompt once each time the app is opened.
    var prompted by remember { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (!prompted && config?.biometric != null) { prompted = true; biometric() }
    }

    CenteredPage(if (Disguise.current(host) == null) "FileSec is locked" else "Enter your PIN") {
        PinField(pin, { pin = it }, "PIN", letters, ::submit)
        val status = if (wait > 0) "Too many wrong attempts. Try again in ${formatWait(wait)}." else error
        if (status != null) Text(status, color = MaterialTheme.colorScheme.error)
        BusyButton("Unlock", busy, enabled = pin.isNotEmpty() && wait <= 0, onClick = ::submit)
        if (config?.biometric != null) OutlinedButton(::biometric, Modifier.fillMaxWidth()) { Text("Use fingerprint or face") }
        if (config?.passkey != null) OutlinedButton(
            {
                model.attempt {
                    try {
                        PasskeyManager.unlock(host, vaults)
                    } catch (_: WrongKeyException) {
                        error = "That passkey does not open this vault. Use your PIN."
                    } catch (_: DeviceKeyLostException) {
                        error = "This phone's secure key for the vault is gone. Use your recovery phrase."
                    }
                }
            },
            Modifier.fillMaxWidth(),
        ) { Text("Use passkey") }
        TextButton({ letters = !letters; pin = "" }) { Text(if (letters) "Number keyboard" else "Letter keyboard") }
        TextButton({ recovering = true }) { Text("Forgot PIN") }
    }
}

@Composable
fun PhraseField(value: String, onChange: (String) -> Unit) = OutlinedTextField(
    value, onChange, label = { Text("24-word recovery phrase") }, minLines = 4,
    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
    modifier = Modifier.fillMaxWidth().testTag("phrase"),
)

@Composable
private fun RecoverScreen(model: AppModel, onBack: () -> Unit) {
    var phrase by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf<ByteArray?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    CenteredPage("Reset your PIN") {
        val checked = secret
        if (checked == null) {
            Text("Enter the 24 words in order, with spaces between them.")
            PhraseField(phrase) { phrase = it; error = null }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            BusyButton("Continue", busy = false, enabled = phrase.isNotBlank()) {
                try { secret = RecoveryPhrase.decode(phrase) } catch (e: InvalidPhraseException) { error = e.message }
            }
        } else {
            NewPinForm("Set new PIN", busy) { pin ->
                busy = true
                model.attempt {
                    try {
                        model.app.vaults.recover(checked, pin)
                    } catch (_: WrongKeyException) {
                        error = "This phrase is valid but belongs to a different vault."
                        secret = null
                    } finally {
                        busy = false
                    }
                }
            }
        }
        TextButton(onBack, enabled = !busy) { Text("Back") }
    }
}

@Composable
private fun RestoreScreen(model: AppModel, onBack: () -> Unit) {
    var file by remember { mutableStateOf<Uri?>(null) }
    var phrase by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf<ByteArray?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }
    val progress by model.app.transfers.progress.collectAsStateWithLifecycle()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) file = uri }

    CenteredPage("Restore a backup") {
        val chosen = file
        val checked = secret
        when {
            progress != null -> Text("Restoring. You can leave the app; it will be locked when you come back.")
            chosen == null -> {
                Text("Choose a FileSec backup, a file ending in .fsvault.")
                BusyButton("Choose file", busy = false) { picker.launch(arrayOf("*/*")) }
            }
            checked == null -> {
                Text("Enter the recovery phrase that was active when the backup was made.")
                PhraseField(phrase) { phrase = it; error = null }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                BusyButton("Continue", checking, enabled = phrase.isNotBlank()) {
                    checking = true
                    model.attempt {
                        try {
                            val entered = RecoveryPhrase.decode(phrase)
                            withContext(Dispatchers.IO) { model.app.backups.check(chosen, entered) }
                            secret = entered
                        } catch (_: WrongKeyException) {
                            error = "This phrase is valid but does not open this backup. Backups open only with the phrase that was active when they were made."
                        } catch (e: InvalidPhraseException) {
                            error = e.message
                        } finally {
                            checking = false
                        }
                    }
                }
            }
            else -> {
                Text("The phrase is correct. Choose a PIN for this phone.")
                NewPinForm("Restore", busy = false) { model.app.backups.restore(chosen, checked, it) }
            }
        }
        if (progress == null) TextButton(onBack) { Text("Back") }
    }
}
