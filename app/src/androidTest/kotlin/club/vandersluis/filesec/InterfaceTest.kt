package club.vandersluis.filesec

import android.Manifest.permission.CAMERA
import android.Manifest.permission.RECORD_AUDIO
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import club.vandersluis.filesec.data.Album
import club.vandersluis.filesec.data.Incoming
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class InterfaceTest {
    @get:Rule val ui = createEmptyComposeRule()
    @get:Rule val permissions: GrantPermissionRule = GrantPermissionRule.grant(CAMERA, RECORD_AUDIO)

    private fun waitFor(text: String) = ui.waitUntilAtLeastOneExists(hasText(text), 60_000)

    @Test fun unlockBrowseViewAndLock() {
        val vault = Fixtures.vault()
        runBlocking {
            vault.dao.itemsNow().forEach { vault.delete(it) }
            vault.dao.insertAlbum(Album(club.vandersluis.filesec.core.VaultCipher.newId(), "Trip", 1))
            vault.add(Incoming("beach.jpg", "image/jpeg", 1, open = { Fixtures.jpegWithGps().inputStream() }), null)
        }
        Fixtures.app.vaults.lock()
        ActivityScenario.launch(MainActivity::class.java).use {
            waitFor("FileSec is locked")
            ui.onNodeWithTag("PIN").performTextInput("999999")
            ui.onNodeWithText("Unlock").performClick()
            waitFor("Wrong PIN.")
            ui.onNodeWithTag("PIN").performTextInput(Fixtures.PIN)
            ui.onNodeWithText("Unlock").performClick()
            waitFor("Trip")
            ui.onNodeWithText("All items").performClick()
            ui.waitUntilAtLeastOneExists(hasContentDescription("beach.jpg"), 10_000)
            ui.onNodeWithContentDescription("beach.jpg").performClick()
            ui.waitUntilAtLeastOneExists(hasContentDescription("Details"), 10_000)
            ui.onNodeWithContentDescription("Details").performClick()
            waitFor("Type: image/jpeg")
            ui.onNodeWithText("Close").performClick()
            ui.onNodeWithContentDescription("Back").performClick()
            ui.onNodeWithContentDescription("Back").performClick()
            ui.onNodeWithContentDescription("Lock").performClick()
            waitFor("FileSec is locked")
        }
    }

    @Test fun unlockingAfterLeavingDoesNotLeaveTheVaultOpen() {
        Fixtures.vault()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor("All items")
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            Thread.sleep(3000)
            Fixtures.app.autoLock.lockWhenHidden = true
            runBlocking { Fixtures.app.vaults.unlock(Fixtures.PIN.toCharArray()) }
            Thread.sleep(1000)
            check(Fixtures.app.vaults.open.value == null) { "Vault was left open in the background" }
        }
    }

    /** Uses the emulator's simulated camera. */
    @Test fun cameraSavesPhotoAndVideoWithoutPlaintext() {
        val vault = Fixtures.vault()
        fun items() = runBlocking { vault.dao.itemsNow() }
        runBlocking { items().forEach { vault.delete(it) } }
        var saved = emptyList<club.vandersluis.filesec.data.Item>()
        fun waitForItem(type: String) {
            val deadline = System.currentTimeMillis() + 60_000
            while (items().none { it.mimeType == type }) {
                check(System.currentTimeMillis() < deadline) { "No $type was saved. ${Fixtures.app.transfers.report.value?.lines}" }
                Thread.sleep(200)
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            waitFor("All items")
            ui.onNodeWithContentDescription("Add").performClick()
            ui.onNodeWithText("Camera").performClick()
            ui.waitUntilAtLeastOneExists(hasContentDescription("Take photo") and isEnabled(), 60_000)
            Thread.sleep(3000)
            ui.onNodeWithContentDescription("Take photo").performClick()
            waitForItem("image/jpeg")
            ui.onNodeWithText("Video").performClick()
            Thread.sleep(3000)
            ui.onNodeWithContentDescription("Start recording").performClick()
            ui.waitUntilAtLeastOneExists(hasContentDescription("Stop recording"), 10_000)
            Thread.sleep(4000)
            check(Fixtures.filesContaining("ftypmp4").isEmpty() && Fixtures.filesContaining("ftypisom").isEmpty()) { "Readable video on storage" }
            ui.onNodeWithContentDescription("Stop recording").performClick()
            waitForItem("video/mp4")
            saved = items() // leaving the app locks the vault
        }
        val video = saved.single { it.isVideo }
        check((video.durationMs ?: 0) > 1000) { "Video is ${video.durationMs} ms long" }
        check(video.hasThumbnail) { "Video has no readable frame" }
        check(saved.single { it.isImage }.hasThumbnail) { "Photo cannot be decoded" }
    }

    @Test fun disguiseSwitchesLauncherEntry() {
        val app = Fixtures.app
        fun launcherNames() = app.packageManager.queryIntentActivities(
            android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_LAUNCHER).setPackage(app.packageName), 0,
        ).map { it.loadLabel(app.packageManager).toString() }
        try {
            Disguise.set(app, "Calculator")
            org.junit.Assert.assertEquals(listOf("Calculator"), launcherNames())
        } finally {
            Disguise.set(app, null)
        }
        org.junit.Assert.assertEquals(listOf("FileSec"), launcherNames())
    }

    /** A permission or share dialog only pauses the app. Leaving afterwards must still lock at once. */
    @Test fun leavingAfterASystemDialogLocks() {
        Fixtures.vault()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor("All items")
            Fixtures.app.autoLock.allowBriefExit()
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.STARTED)
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            Thread.sleep(3000)
            check(Fixtures.app.vaults.open.value == null) { "Vault stayed open in the background" }
        }
    }

    @Test fun addingAWayToUnlockNeedsThePin() {
        Fixtures.vault()
        ActivityScenario.launch(MainActivity::class.java).use {
            waitFor("All items")
            ui.onNodeWithContentDescription("Settings").performClick()
            waitFor("Immediately")
            ui.onNode(isToggleable() and isEnabled()).performClick() // the emulator has no biometrics, so this is the passkey
            waitFor("Enter your current PIN")
        }
    }

    @Test fun sharingCannotPointAtFileSecItself() {
        val own = "${Fixtures.app.packageName}.share/x"
        val photo = Fixtures.publish(Fixtures.png(), "filesec-shared-in.png", "image/png", "Pictures/FileSecTest/")
        val uris = listOf("content://$own", "content://0@$own", "file:///data/x").mapTo(ArrayList()) { android.net.Uri.parse(it) }.apply { add(photo) }
        val intent = android.content.Intent(Fixtures.app, MainActivity::class.java).setAction(android.content.Intent.ACTION_SEND_MULTIPLE)
            .putParcelableArrayListExtra(android.content.Intent.EXTRA_STREAM, uris)
        Fixtures.vault()
        try {
            ActivityScenario.launch<MainActivity>(intent).use { waitFor("Add 1 file to the vault?") }
        } finally {
            Fixtures.app.contentResolver.delete(photo, null, null)
        }
    }

    @Test fun leavingTheAppLocksIt() {
        Fixtures.vault()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor("All items")
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            Thread.sleep(3000)
            check(Fixtures.app.vaults.open.value == null) { "Vault stayed open in the background" }
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            waitFor("FileSec is locked")
        }
    }
}
