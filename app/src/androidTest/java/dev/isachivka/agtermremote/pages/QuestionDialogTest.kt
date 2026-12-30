package dev.isachivka.agtermremote.pages

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import dev.isachivka.agtermremote.ui.theme.AppTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** A question is answered by its buttons, and only with what agterm accepts. */
class QuestionDialogTest {

    @get:Rule val compose = createComposeRule()

    private val question = Question(
        id = "Q", offer = 1, title = "Which database?", message = "For the new service.",
        buttons = listOf(Question.Button("no", "Cancel"), Question.Button("ok", "Create")),
        defaultId = "ok", cancelId = "no", destructiveId = null, remaining = 90.0, input = null,
        choices = Question.Choices(
            listOf(Question.Choice("0", "Postgres", "The usual one"), Question.Choice("1", "SQLite", null)),
            multiple = false, checked = emptyList(), other = "Another one",
        ),
    )

    @Test
    fun aChoiceAndThenFreeText() {
        val answers = mutableListOf<Answer>()
        val asked = mutableStateOf(Asked(question))
        compose.setContent { AppTheme { QuestionDialog(asked.value) { _, a -> answers += a } } }

        compose.onNodeWithTag("question-choice:1").performClick()
        compose.onNodeWithTag("question:ok").assertIsEnabled().performClick()
        compose.onNodeWithTag(TAG_QUESTION_INPUT).performTextInput("MySQL")
        compose.onNodeWithTag("question:ok").performClick()
        compose.onNodeWithTag("question:no").performClick()

        compose.runOnIdle {
            assertEquals(
                listOf(Answer("ok", selected = listOf("1")), Answer("ok", "MySQL", emptyList()), Answer(null)),
                answers,
            )
            asked.value = Asked(question, sent = true)
        }
        compose.onNodeWithTag(TAG_QUESTION_SENT).assertExists()
        compose.onNodeWithTag("question:ok").assertDoesNotExist()
    }

    @Test
    fun whatWasTypedSurvivesTheScreenAndTheQuestionCanBeLeftToTheMac() {
        var kept: Draft? = null
        var returned = 0
        val shown = mutableStateOf(true)
        compose.setContent {
            AppTheme {
                if (shown.value) QuestionDialog(Asked(question), kept, onDraft = { kept = it }, onReturn = { returned++ }) { _, _ -> }
            }
        }
        compose.onNodeWithTag(TAG_QUESTION_INPUT).performTextInput("MySQL")
        compose.runOnIdle { shown.value = false }
        compose.runOnIdle { shown.value = true }
        compose.onNodeWithTag(TAG_QUESTION_INPUT).assertTextContains("MySQL")
        compose.onNodeWithTag(TAG_QUESTION_RETURN).performClick()
        compose.runOnIdle { assertEquals(1, returned) }
    }

    @Test
    fun aButtonAgtermWouldRefuseIsDisabled() {
        // No choice at all: a single choice with nothing to pick has no answer agterm takes.
        val empty = question.copy(choices = question.choices!!.copy(items = emptyList()))
        compose.setContent { AppTheme { QuestionDialog(Asked(empty)) { _, _ -> } } }
        compose.onNodeWithTag("question:ok").assertIsNotEnabled()
        compose.onNodeWithTag("question:no").assertIsEnabled()
    }
}
