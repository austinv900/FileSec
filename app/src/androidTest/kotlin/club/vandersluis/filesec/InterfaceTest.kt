package club.vandersluis.filesec

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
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
