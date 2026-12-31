package club.vandersluis.filesec.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import club.vandersluis.filesec.FileSecApp
import club.vandersluis.filesec.R

const val MIN_PIN_LENGTH = 6

private val dark = darkColorScheme(
    primary = Color(0xFF8FCDF0), onPrimary = Color(0xFF00344A), primaryContainer = Color(0xFF1F4C62),
    onPrimaryContainer = Color(0xFFC6E8FF), secondary = Color(0xFFB6C9D6), background = Color(0xFF0F1417),
    surface = Color(0xFF0F1417), surfaceVariant = Color(0xFF263238),
)
private val light = lightColorScheme(
    primary = Color(0xFF22627F), primaryContainer = Color(0xFFC6E8FF), onPrimaryContainer = Color(0xFF001E2D),
    secondary = Color(0xFF4E616D), background = Color(0xFFF6FAFD), surface = Color(0xFFF6FAFD),
)

@Composable
fun FileSecTheme(content: @Composable () -> Unit) =
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) dark else light, content = content)

val app: FileSecApp @Composable get() = LocalContext.current.applicationContext as FileSecApp

val activity: FragmentActivity @Composable get() {
    var context = LocalContext.current
    while (context !is FragmentActivity) context = (context as android.content.ContextWrapper).baseContext
    return context
}

@Composable
fun IconAction(@DrawableRes icon: Int, label: String, enabled: Boolean = true, onClick: () -> Unit) =
    IconButton(onClick, enabled = enabled) { Icon(painterResource(icon), label) }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Page(
    title: String,
    onBack: (() -> Unit)?,
    actions: @Composable RowScope.() -> Unit = {},
    floating: @Composable () -> Unit = {},
    content: @Composable (PaddingValues) -> Unit,
) = Scaffold(
    topBar = {
        TopAppBar(
            title = { Text(title, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
            navigationIcon = { if (onBack != null) IconAction(R.drawable.ic_back, "Back", onClick = onBack) },
            actions = actions,
        )
    },
    floatingActionButton = floating,
    content = content,
)

@Composable
fun PinField(value: String, onChange: (String) -> Unit, label: String, letters: Boolean, onDone: () -> Unit = {}) =
    OutlinedTextField(
        value, onChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(
            keyboardType = if (letters) KeyboardType.Password else KeyboardType.NumberPassword,
            autoCorrectEnabled = false,
            imeAction = ImeAction.Done,
        ),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        modifier = Modifier.fillMaxWidth().testTag(label),
    )

/** Asks for a new PIN twice. */
@Composable
fun NewPinForm(button: String, busy: Boolean, onPin: (CharArray) -> Unit) {
    var letters by remember { mutableStateOf(false) }
    var pin by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    val problem = when {
        pin.isEmpty() -> null
        pin.length < MIN_PIN_LENGTH -> "Use at least $MIN_PIN_LENGTH characters."
        pin.toSet().size < 3 -> "Too easy to guess. Use at least 3 different characters."
        again.isNotEmpty() && again != pin -> "The two entries do not match."
        else -> null
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        PinField(pin, { pin = it }, "New PIN", letters)
        PinField(again, { again = it }, "Repeat PIN", letters)
        Text(problem ?: "Longer is safer. 8 or more digits, or a password, is a good choice.", style = MaterialTheme.typography.bodySmall)
        TextButton({ letters = !letters; pin = ""; again = "" }) { Text(if (letters) "Use numbers only" else "Use letters too") }
        BusyButton(button, busy, enabled = pin.isNotEmpty() && problem == null && pin == again) { onPin(pin.toCharArray()) }
    }
}

@Composable
fun BusyButton(text: String, busy: Boolean, enabled: Boolean = true, onClick: () -> Unit) =
    Button(onClick, enabled = enabled && !busy, modifier = Modifier.fillMaxWidth()) {
        if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) else Text(text)
    }

@Composable
fun Ask(
    title: String,
    text: String?,
    confirm: String,
    onDismiss: () -> Unit,
    dismiss: String = "Cancel",
    enabled: Boolean = true,
    content: @Composable ColumnScope.() -> Unit = {},
    onConfirm: () -> Unit,
) = AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(title) },
    text = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (text != null) Text(text)
            content()
        }
    },
    confirmButton = { TextButton(onConfirm, enabled = enabled) { Text(confirm) } },
    dismissButton = { TextButton(onDismiss) { Text(dismiss) } },
)

@Composable
fun Choice(text: String, checked: Boolean, onChange: (Boolean) -> Unit) = Row(verticalAlignment = Alignment.CenterVertically) {
    Checkbox(checked, onChange)
    Text(text, Modifier.weight(1f))
}

fun plural(count: Int, one: String, many: String = one + "s") = if (count == 1) "1 $one" else "$count $many"

fun formatDuration(ms: Long): String {
    val seconds = ms / 1000
    return if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
    else "%d:%02d".format(seconds / 60, seconds % 60)
}

fun formatWait(ms: Long): String {
    val seconds = (ms + 999) / 1000
    return if (seconds < 60) plural(seconds.toInt(), "second") else plural(((seconds + 59) / 60).toInt(), "minute")
}
