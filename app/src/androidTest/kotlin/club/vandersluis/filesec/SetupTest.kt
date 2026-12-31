package club.vandersluis.filesec

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import club.vandersluis.filesec.core.RecoveryPhrase
import club.vandersluis.filesec.ui.FileSecTheme
import club.vandersluis.filesec.ui.NewPinForm
import club.vandersluis.filesec.ui.PhraseSetup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SetupTest {
    @get:Rule val ui = createComposeRule()

    @Test fun newPinMustBeLongVariedAndRepeated() {
        var result = ""
        ui.setContent { FileSecTheme { Column { NewPinForm("Continue", false) { result = String(it) } } } }
        fun enter(pin: String, again: String) {
            ui.onNodeWithTag("New PIN").performTextReplacement(pin)
            ui.onNodeWithTag("Repeat PIN").performTextReplacement(again)
        }
        for ((pin, again) in listOf("1234" to "1234", "111111" to "111111", "482091" to "482092")) {
            enter(pin, again)
            ui.onNodeWithText("Continue").assertIsNotEnabled()
        }
        enter("482091", "482091")
        ui.onNodeWithText("Continue").performClick()
        assertEquals("482091", result)
    }

    @Test fun phraseMustBeWrittenDown() {
        val secret = RecoveryPhrase.newSecret()
        val words = RecoveryPhrase.encode(secret)
        var confirmed = false
        ui.setContent { FileSecTheme { PhraseSetup(secret, false) { confirmed = true } } }
        ui.onNodeWithTag("word23").assertTextContains(words[23], substring = true)
        ui.onNodeWithText("I wrote them down").performScrollTo().performClick()
        ui.onNodeWithText("Finish").assertIsNotEnabled()
        for (index in words.indices) ui.onAllNodesWithTag("answer$index").let {
            if (it.fetchSemanticsNodes().isNotEmpty()) it[0].performTextInput(words[index])
        }
        ui.onNodeWithText("Finish").performScrollTo().performClick()
        assertTrue(confirmed)
    }
}
