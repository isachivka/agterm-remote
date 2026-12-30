// Adapted from agdroid (MIT, Copyright (c) 2026 Viktor Usachev). See THIRD_PARTY.md, entry "agdroid: QuestionDialog.kt".
package dev.isachivka.agtermremote.pages

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.isachivka.agtermremote.R
import kotlinx.coroutines.delay

const val TAG_QUESTION = "question"
const val TAG_QUESTION_INPUT = "question-input"
const val TAG_QUESTION_SENT = "question-sent"
const val TAG_QUESTION_RETURN = "question-return"

/**
 * One question from `agtermctl ask`, answered by its own buttons and by nothing else.
 *
 * Back and a tap outside do not close it: a command on the Mac is waiting, and a stray tap would answer
 * it. A button is disabled while agterm would refuse what it sends.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun QuestionDialog(
    asked: Asked,
    /** What was typed into it before, by a screen that is gone. */
    kept: Draft? = null,
    onDraft: (Draft) -> Unit = {},
    /** Leave the question to the Mac. */
    onReturn: (() -> Unit)? = null,
    onAnswer: (Question, Answer) -> Unit,
) {
    val question = asked.question
    var draft by remember(question) { mutableStateOf(kept ?: Draft.of(question)) }
    val change = { d: Draft -> draft = d; onDraft(d) }

    Dialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
    ) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.testTag(TAG_QUESTION),
        ) {
            Column(Modifier.padding(24.dp)) {
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    Text(question.title, style = MaterialTheme.typography.headlineSmall)
                    if (question.message.isNotBlank()) {
                        Text(
                            question.message,
                            Modifier.padding(top = 12.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    question.input?.let { InputField(it, draft, !asked.sent, change) }
                    question.choices?.let { ChoiceRows(it, draft, !asked.sent, change) }
                }
                if (asked.sent) {
                    Text(
                        stringResource(R.string.question_sent),
                        Modifier.padding(top = 20.dp).testTag(TAG_QUESTION_SENT),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    TimeLeft(question)
                    FlowRow(
                        Modifier.fillMaxWidth().padding(top = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    ) {
                        question.buttons.forEach { button ->
                            AnswerButton(question, button, question.answer(button.id, draft)) { onAnswer(question, it) }
                        }
                    }
                }
                if (onReturn != null) {
                    TextButton(onReturn, Modifier.padding(top = 4.dp).testTag(TAG_QUESTION_RETURN)) { Text(stringResource(R.string.pane_return)) }
                }
            }
        }
    }
}

@Composable
private fun AnswerButton(question: Question, button: Question.Button, answer: Answer?, onAnswer: (Answer) -> Unit) {
    val destructive = button.id == question.destructiveId
    val modifier = Modifier.testTag("question:${button.id}")
    val onClick = { if (answer != null) onAnswer(answer) }
    val scheme = MaterialTheme.colorScheme
    if (button.id == question.defaultId) {
        Button(
            onClick, modifier, enabled = answer != null,
            colors = if (destructive) ButtonDefaults.buttonColors(scheme.error, scheme.onError) else ButtonDefaults.buttonColors(),
        ) { Text(button.label) }
    } else {
        TextButton(
            onClick, modifier, enabled = answer != null,
            colors = if (destructive) ButtonDefaults.textButtonColors(contentColor = scheme.error) else ButtonDefaults.textButtonColors(),
        ) { Text(button.label) }
    }
}

/** How long the question has left. agterm ends it itself and says so; this only shows the time. */
@Composable
private fun TimeLeft(question: Question) {
    val remaining = question.remaining ?: return
    var left by remember(question) { mutableLongStateOf(remaining.toLong()) }
    LaunchedEffect(question) {
        while (left > 0) {
            delay(1_000)
            left--
        }
    }
    Text(
        stringResource(R.string.question_closes_in, left / 60, left % 60),
        Modifier.padding(top = 16.dp),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun InputField(input: Question.Input, draft: Draft, enabled: Boolean, onChange: (Draft) -> Unit) {
    OutlinedTextField(
        value = draft.text,
        onValueChange = { onChange(draft.withText(it)) },
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp).testTag(TAG_QUESTION_INPUT),
        enabled = enabled,
        singleLine = !input.multiline,
        minLines = if (input.multiline) 3 else 1,
        placeholder = input.placeholder?.let { { Text(it) } },
        // Branch names and paths, not prose.
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
    )
}

@Composable
private fun ChoiceRows(choices: Question.Choices, draft: Draft, enabled: Boolean, onChange: (Draft) -> Unit) {
    val role = if (choices.multiple) Role.Checkbox else Role.RadioButton
    Column(Modifier.padding(top = 8.dp)) {
        choices.items.forEach { choice ->
            val checked = draft.isChecked(choice.id)
            Row(
                Modifier
                    .fillMaxWidth()
                    .toggleable(checked, enabled = enabled, role = role) { onChange(draft.toggle(choice.id)) }
                    .padding(vertical = 8.dp)
                    .testTag("question-choice:${choice.id}"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Mark(checked, choices.multiple, enabled, onClick = null)
                Column(Modifier.padding(start = 12.dp)) {
                    Text(choice.label, style = MaterialTheme.typography.bodyLarge)
                    if (!choice.subtitle.isNullOrBlank()) {
                        Text(
                            choice.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        choices.other?.let { hint ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                // Only the mark picks the row: a tap in the field places the cursor.
                Mark(draft.otherSelected, choices.multiple, enabled && draft.otherEnabled) { onChange(draft.toggleOther()) }
                OutlinedTextField(
                    value = draft.text,
                    onValueChange = { onChange(draft.withText(it)) },
                    modifier = Modifier.fillMaxWidth().testTag(TAG_QUESTION_INPUT),
                    enabled = enabled,
                    singleLine = true,
                    placeholder = { Text(hint) },
                )
            }
        }
    }
}

@Composable
private fun Mark(checked: Boolean, multiple: Boolean, enabled: Boolean, onClick: (() -> Unit)?) =
    if (multiple) Checkbox(checked, onClick?.let { { _: Boolean -> it() } }, enabled = enabled)
    else RadioButton(checked, onClick, enabled = enabled)
