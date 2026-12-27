package dev.isachivka.agtermremote.agterm

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.isachivka.agtermremote.ui.theme.AppTheme
import java.io.ByteArrayOutputStream
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VoiceShortcutTest {
    @get:Rule val compose = createComposeRule()

    private fun open(requested: String) {
        val targets = (1..25).joinToString(",") {
            """{"id":"id$it","peer":"peer$it","group":"Lab","title":"Session $it"}"""
        }
        val responses = """{"ok":true,"targets":[$targets]}""" + "\n" + "{\"ok\":true}\n".repeat(100)
        compose.setContent {
            AppTheme {
                VoiceScreen(
                    open = { BridgeConnection.ofStreams(responses.byteInputStream(), ByteArrayOutputStream()) },
                    initialSession = requested,
                    back = {},
                )
            }
        }
    }

    @Test fun scrollsToRequestedSessionAndShowsItsTitle() {
        open("id24")
        compose.waitUntil(10000) {
            compose.onAllNodesWithText("Session 24").fetchSemanticsNodes().size == 2
        }
        compose.onNodeWithText("Selected").assertIsDisplayed()
    }

    @Test fun unavailableSessionDoesNotSelectAnotherAgent() {
        open("absent")
        val notice = "Session unavailable · check left pane"
        compose.waitUntil(10000) { compose.onAllNodesWithText(notice).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(notice).assertIsDisplayed()
        compose.onNodeWithText("Selected").assertDoesNotExist()
    }
}
