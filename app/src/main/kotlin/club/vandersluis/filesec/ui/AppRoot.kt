package club.vandersluis.filesec.ui

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import android.provider.MediaStore
import club.vandersluis.filesec.data.OpenVault
import club.vandersluis.filesec.data.Original
import club.vandersluis.filesec.transfer.Originals

@Composable
fun AppRoot(model: AppModel) = FileSecTheme {
    val vaults = model.app.vaults
    val config by vaults.config.collectAsStateWithLifecycle()
    val vault by vaults.open.collectAsStateWithLifecycle()
    val open = vault
    when {
        vaults.configError != null -> BrokenScreen()
        open != null -> key(open) { Unlocked(model, open) }
        config == null -> Box(Modifier.fillMaxSize()) {
            SetupScreen(model)
            TransferBar(model, Modifier.align(Alignment.BottomCenter))
            val report by model.app.transfers.report.collectAsStateWithLifecycle()
            report?.let { ReportDialog(model, it) }
        }
        else -> UnlockScreen(model)
    }
    model.message?.let { text ->
        AlertDialog({ model.message = null }, { TextButton({ model.message = null }) { Text("OK") } }, text = { Text(text) })
    }
}

@Composable
private fun Unlocked(model: AppModel, vault: OpenVault) {
    BackHandler(model.stack.size > 1) { model.back() }
    Box(Modifier.fillMaxSize()) {
        when (val screen = model.stack.last()) {
            Screen.Home -> HomeScreen(model, vault)
            is Screen.Items -> ItemsScreen(model, vault, screen.albumId)
            is Screen.Viewer -> ViewerScreen(model, vault, screen.albumId, screen.itemId)
            is Screen.Picker -> PickerScreen(model, vault, screen.albumId)
            is Screen.Camera -> CameraScreen(model, vault, screen.albumId)
            Screen.Settings -> SettingsScreen(model)
        }
        TransferBar(model, Modifier.align(Alignment.BottomCenter))
    }

    val progress by model.app.transfers.progress.collectAsStateWithLifecycle()
    val report by model.app.transfers.report.collectAsStateWithLifecycle()
    val incoming = model.incoming
    val finished = report
    when {
        progress != null -> Unit
        incoming.isNotEmpty() -> Ask(
            "Add ${plural(incoming.size, "file")} to the vault?", "They were shared from another app.", "Add", { model.incoming = emptyList() },
        ) {
            model.incoming = emptyList()
            model.import(vault, incoming, null)
        }
        finished != null -> ReportDialog(model, finished)
        else -> OriginalsPrompt(model, vault)
    }
}

@Composable
fun TransferBar(model: AppModel, modifier: Modifier) {
    val progress by model.app.transfers.progress.collectAsStateWithLifecycle()
    val current = progress ?: return
    Surface(modifier.fillMaxWidth(), tonalElevation = 6.dp, shadowElevation = 6.dp) {
        Column(Modifier.navigationBarsPadding().padding(16.dp, 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    current.title + if (current.total > 1) ", ${current.done + 1} of ${current.total}" else "",
                    Modifier.weight(1f),
                )
                if (current.stoppable) TextButton(model.app.transfers::cancel) { Text("Stop") }
            }
            LinearProgressIndicator({ (current.done + current.fraction) / current.total }, Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun ReportDialog(model: AppModel, report: club.vandersluis.filesec.transfer.Report) {
    val context = activity
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { model.app.transfers.dismissReport() }
    AlertDialog(
        onDismissRequest = model.app.transfers::dismissReport,
        title = { Text(report.title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                report.lines.take(50).forEach { Text(it) }
                if (report.lines.size > 50) Text("And ${report.lines.size - 50} more.")
            }
        },
        confirmButton = { TextButton(model.app.transfers::dismissReport) { Text("OK") } },
        dismissButton = if (report.favorites.isEmpty()) null else {
            {
                TextButton({
                    model.app.autoLock.allowBriefExit()
                    val request = MediaStore.createFavoriteRequest(context.contentResolver, report.favorites, true)
                    consent.launch(IntentSenderRequest.Builder(request).build())
                }) { Text("Restore ${plural(report.favorites.size, "favorite")}") }
            }
        },
    )
}

/** Shown until the originals of imported files are deleted or the user decides to keep them. */
@Composable
private fun OriginalsPrompt(model: AppModel, vault: OpenVault) {
    val context = activity
    val originals by remember(vault) { vault.dao.originals() }.collectSafely(emptyList())
    var later by remember { mutableStateOf(false) }
    var asked by remember { mutableStateOf<List<Original>>(emptyList()) }
    val deleter = remember { Originals(context.applicationContext) }
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val open = model.app.vaults.open.value
        if (result.resultCode == Activity.RESULT_OK && open != null) model.attempt { deleter.confirmDeleted(open, asked) } else later = true
    }
    if (originals.isEmpty() || later) return
    Ask(
        "Delete the originals?",
        "${plural(originals.size, "file")} ${if (originals.size == 1) "is" else "are"} encrypted and checked in the vault, but still in main storage where other apps can see " +
            "${if (originals.size == 1) "it" else "them"}. Android will ask you to confirm.",
        "Delete originals", { later = true; model.attempt { vault.dao.forgetOriginals() } }, dismiss = "Keep them",
    ) {
        model.attempt {
            val plan = deleter.prepare(vault, originals)
            if (plan.kept > 0) model.message = "${plural(plan.kept, "original")} changed since it was copied or could not be deleted, so it was kept."
            asked = plan.media
            plan.consent?.let {
                model.app.autoLock.allowBriefExit()
                consent.launch(IntentSenderRequest.Builder(it).build())
            }
        }
    }
}
