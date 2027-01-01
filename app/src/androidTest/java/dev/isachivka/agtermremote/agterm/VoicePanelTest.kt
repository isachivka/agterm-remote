package dev.isachivka.agtermremote.agterm

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.isachivka.agtermremote.debug.EmulatorHeadset
import dev.isachivka.agtermremote.ui.theme.AppTheme
import java.io.ByteArrayOutputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The voice panel under an open terminal, talking to a Mac made of canned replies. */
@RunWith(AndroidJUnit4::class)
class VoicePanelTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val wire = ByteArrayOutputStream()
    private var panel by mutableStateOf(false)
    private var typing by mutableStateOf<TypingState>(TypingState.Closed)
    private var left = 0
    private val scroll = ScrollState(0)

    @Before fun prepare() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.grantRuntimePermission(
            instrumentation.targetContext.packageName, Manifest.permission.RECORD_AUDIO)
        instrumentation.targetContext.getSharedPreferences("voice", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun sent(verb: String) = wire.toString().lines().filter { it.isNotBlank() }.map { JSONObject(it) }
        .filter { it.getString("verb") == verb }

    private fun show(vararg targets: String) {
        val listed = targets.joinToString(",") { """{"id":"$it","peer":"peer-$it","group":"shop","title":"$it"}""" }
        val replies = """{"ok":true,"targets":[$listed]}""" + "\n" + "{\"ok\":true}\n".repeat(200)
        val one = BridgeSession(id = "checkout", workspaceId = "w", workspace = "shop", name = "checkout",
            title = "", active = true, splitPane = false)
        compose.setContent {
            val headset by HeadsetService.state.collectAsState()
            AppTheme {
                AgtermScreen(
                    state = AgtermUiState.Sessions(listOf(one), watching = one,
                        screen = (1..60).joinToString("\n") { "line $it" }),
                    onRefresh = {}, onOpen = {}, onCloseSession = { left++ },
                    onFitToPhone = { _, _, _ -> }, onRestoreWindow = {},
                    fit = FitState(enabled = true, columns = 45),
                    typing = typing,
                    onOpenTyping = { typing = TypingState.Composing() }, onCloseTyping = { typing = TypingState.Closed },
                    onDraftChange = {}, onSendText = {}, onSendKey = {},
                    onPickFile = {}, onPair = {}, onOpenSettings = {},
                    voice = when {
                        headset.active -> VoiceChrome.Headset
                        panel -> VoiceChrome.Talk
                        else -> VoiceChrome.Closed
                    },
                    onVoicePanel = { panel = it },
                    terminalVertical = scroll,
                    voicePanel = { session ->
                        VoicePanel(session, { BridgeConnection.ofStreams(replies.byteInputStream(), wire) }, { panel = false })
                    },
                )
            }
        }
    }

    private fun awaitText(text: String) = compose.waitUntil(10_000) {
        compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }

    private fun openPanel() = compose.onNodeWithTag(TAG_VOICE_TOGGLE).performClick()

    @Test fun it_talks_to_the_session_on_the_screen_without_a_choice() {
        show("search", "checkout")
        openPanel()
        awaitText("Ready")
        compose.onNodeWithTag(TAG_BOX).assertIsDisplayed()
        compose.onNodeWithText("Selected").assertDoesNotExist()

        compose.onNodeWithTag(TAG_VOICE_TALK).performTouchInput { down(center) }
        awaitText("Recording · release to send")
        compose.onNodeWithText("Release").assertIsDisplayed()
        compose.onNodeWithText("Headset · screen off").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Microphone: Phone mic").assertIsNotEnabled()
        Thread.sleep(1200)
        compose.onNodeWithTag(TAG_VOICE_TALK).performTouchInput { up() }
        awaitText("Sent · waiting for reply")

        val turn = sent("voice-send").single()
        assertEquals("checkout", turn.getString("session"))
        assertEquals("peer-checkout", turn.getString("peer"))
    }

    @Test fun a_session_voice_cannot_reach_says_so_and_is_looked_for_again() {
        show("search")
        openPanel()
        awaitText("Session unavailable · check left pane")
        compose.waitUntil(10_000) { sent("voice-list").size > 1 }
        compose.onNodeWithTag(TAG_VOICE_TALK).performTouchInput { down(center); advanceEventTime(600); up() }
        compose.waitForIdle()
        assertEquals(0, sent("voice-send").size)
    }

    @Test fun a_released_turn_is_sent_even_if_the_panel_closes_at_once() {
        show("checkout")
        openPanel()
        awaitText("Ready")
        compose.onNodeWithTag(TAG_VOICE_TALK).performTouchInput { down(center) }
        awaitText("Recording · release to send")
        Thread.sleep(1200)
        compose.onNodeWithTag(TAG_VOICE_TALK).performTouchInput { up() }
        awaitText("Hold to talk")
        compose.runOnIdle { panel = false }
        compose.waitUntil(10_000) { sent("voice-send").size == 1 }
    }

    @Test fun back_puts_the_panel_away_before_it_leaves_the_session() {
        show("checkout")
        openPanel()
        awaitText("Ready")
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag(TAG_VOICE_PANEL).assertDoesNotExist()
        assertEquals(0, left)
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.runOnIdle { assertEquals(1, left) }
    }

    @Test fun typing_and_voice_take_turns() {
        show("checkout")
        openPanel()
        compose.onNodeWithTag(TAG_VOICE_PANEL).assertIsDisplayed()
        compose.onNodeWithTag(TAG_TYPING_OPEN).performClick()
        compose.onNodeWithTag(TAG_VOICE_PANEL).assertDoesNotExist()
        openPanel()
        compose.onNodeWithTag(TAG_VOICE_PANEL).assertIsDisplayed()
        compose.runOnIdle { assertEquals(TypingState.Closed, typing) }
    }

    @Test fun the_newest_line_stays_in_view_when_the_panel_takes_its_place() {
        show("checkout")
        compose.waitUntil(5_000) { scroll.maxValue > 0 && scroll.value == scroll.maxValue }
        val before = scroll.maxValue
        openPanel()
        awaitText("Ready")
        compose.waitUntil(5_000) { scroll.maxValue > before }
        compose.waitUntil(5_000) { scroll.value == scroll.maxValue }
    }

    @Test fun the_chosen_microphone_is_kept() {
        show("checkout")
        openPanel()
        awaitText("Ready")
        compose.onNodeWithContentDescription("Microphone: Phone mic").performClick()
        compose.onNodeWithText("Headset mic").performClick()
        compose.onNodeWithContentDescription("Close voice").performClick()
        compose.onNodeWithTag(TAG_VOICE_PANEL).assertDoesNotExist()
        openPanel()
        compose.onNodeWithContentDescription("Microphone: Headset mic").assertIsDisplayed()
    }

    @Test fun a_headset_session_is_shown_and_ends_here() {
        assumeTrue(Build.MODEL.contains("sdk_gphone") &&
            InstrumentationRegistry.getArguments().getString("headsetLab") == "yes")
        show("checkout")
        val intent = Intent(compose.activity, EmulatorHeadset::class.java)
            .putExtra("mic", MicSource.HEADSET.name)
            .putExtra("session", "tab").putExtra("peer", "lab").putExtra("title", "Test")
        EmulatorHeadset.wire.reset()
        try {
            compose.runOnIdle { compose.activity.startForegroundService(intent) }
            awaitText("Ready · press to record")
            compose.onNodeWithText("Test").assertIsDisplayed()
            compose.onNodeWithTag(TAG_VOICE_TOGGLE).assertIsNotEnabled()
            compose.onNodeWithContentDescription("Microphone: Headset mic").assertIsDisplayed()
        } finally {
            compose.activity.stopService(intent)
        }
        compose.waitUntil(10_000) { !HeadsetService.state.value.active }
        compose.waitForIdle()
        compose.onNodeWithTag(TAG_VOICE_PANEL).assertDoesNotExist()
    }
}
