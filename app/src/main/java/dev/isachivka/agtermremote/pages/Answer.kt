// Adapted from agdroid (MIT, Copyright (c) 2026 Viktor Usachev). See THIRD_PARTY.md, entry "agdroid: Answer.kt".
package dev.isachivka.agtermremote.pages

import java.text.BreakIterator
import java.util.Locale

/** The most text one answer may carry, in UTF-8 bytes. agterm refuses more. */
const val MAX_ANSWER_BYTES = 65_536

/** A question `agtermctl ask` put to whoever is looking at the pane. */
data class Question(
    val id: String,
    /** Numbers this hand-over. A later one with the same [id] is a new question to this phone. */
    val offer: Int?,
    val title: String,
    val message: String,
    val buttons: List<Button>,
    val defaultId: String?,
    /** The button that means "no answer". It is sent as a dismissal, whatever was typed. */
    val cancelId: String?,
    val destructiveId: String?,
    /** Seconds the question had left when it was handed over, or null when it waits. */
    val remaining: Double?,
    val input: Input?,
    val choices: Choices?,
) {
    data class Button(val id: String, val label: String)
    data class Input(val multiline: Boolean, val value: String, val placeholder: String?)
    data class Choice(val id: String, val label: String, val subtitle: String?)

    /** [other] is the hint of the row that takes free text, or null when there is no such row. */
    data class Choices(val items: List<Choice>, val multiple: Boolean, val checked: List<String>, val other: String?)

    /**
     * The answer [button] would send with [draft], or null when agterm would refuse it.
     *
     * agterm drops an answer it does not accept and says nothing, so the question would stay open on the
     * Mac while the phone reads "sent". The same rules are applied here first, to disable the button.
     */
    fun answer(button: String, draft: Draft): Answer? {
        if (buttons.none { it.id == button }) return null
        if (button == cancelId) return Answer(null)
        if (input != null) {
            return if (fits(draft.text, input.multiline)) Answer(button, text = draft.text) else null
        }
        if (choices != null) {
            val other = draft.otherText
            if (other != null && !fits(other, multiline = false)) return null
            val picks = draft.selected.size + if (other == null) 0 else 1
            if (!choices.multiple && picks != 1) return null
            return Answer(button, text = other, selected = draft.selected)
        }
        return Answer(button)
    }

    private fun fits(text: String, multiline: Boolean): Boolean =
        text.toByteArray().size <= MAX_ANSWER_BYTES && text.none { c ->
            (c.code < 0x20 || c.code == 0x7f) && !(multiline && (c == '\n' || c == '\t'))
        }
}

/** What goes back for a question. A null [button] is a dismissal. */
data class Answer(val button: String?, val text: String? = null, val selected: List<String>? = null)

/**
 * What the owner has entered so far. Every action returns a new one.
 *
 * Text in the free row picks that row, and clearing it gives a single choice back what was picked before.
 */
data class Draft(
    val text: String,
    private val checked: Set<String>,
    val otherSelected: Boolean,
    private val ids: List<String>,
    private val multiple: Boolean,
    private val hasOther: Boolean,
    private val previous: String? = null,
) {
    /** The picked ids in agterm's order, not in the order they were tapped. */
    val selected: List<String> get() = ids.filter { it in checked }
    val otherEnabled: Boolean get() = hasOther && text.isNotBlank()
    val otherText: String? get() = if (otherSelected && otherEnabled) text else null

    fun isChecked(id: String): Boolean = id in checked

    fun withText(value: String): Draft {
        val next = copy(text = clamp(value))
        return when {
            !hasOther -> next
            next.text.isBlank() -> next.dropOther()
            else -> next.pickOther()
        }
    }

    fun toggle(id: String): Draft = when {
        id !in ids -> this
        !multiple -> copy(checked = setOf(id), otherSelected = false, previous = null)
        id in checked -> copy(checked = checked - id)
        else -> copy(checked = checked + id)
    }

    fun toggleOther(): Draft = when {
        !otherEnabled -> this
        multiple && otherSelected -> copy(otherSelected = false)
        else -> pickOther()
    }

    private fun pickOther(): Draft = when {
        otherSelected -> this
        multiple -> copy(otherSelected = true)
        else -> copy(otherSelected = true, previous = checked.firstOrNull(), checked = emptySet())
    }

    private fun dropOther(): Draft = when {
        !otherSelected -> this
        multiple -> copy(otherSelected = false)
        else -> copy(
            otherSelected = false,
            checked = setOfNotNull(previous ?: ids.firstOrNull()),
            previous = null,
        )
    }

    companion object {
        fun of(question: Question): Draft {
            val choices = question.choices
            if (question.input != null || choices == null) {
                return Draft(clamp(question.input?.value.orEmpty()), emptySet(), false, emptyList(), false, false)
            }
            val ids = choices.items.map { it.id }
            val checked = if (choices.multiple) choices.checked.toSet()
            else setOfNotNull(choices.checked.firstOrNull() ?: ids.firstOrNull())
            return Draft("", checked, false, ids, choices.multiple, choices.other != null)
        }

        /** Cuts at a character the reader sees, never inside one. */
        private fun clamp(text: String): String {
            if (text.toByteArray().size <= MAX_ANSWER_BYTES) return text
            val breaks = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(text) }
            var bytes = 0
            var start = breaks.first()
            var end = breaks.next()
            while (end != BreakIterator.DONE) {
                bytes += text.substring(start, end).toByteArray().size
                if (bytes > MAX_ANSWER_BYTES) break
                start = end
                end = breaks.next()
            }
            return text.substring(0, start)
        }
    }
}
