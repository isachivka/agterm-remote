// Adapted from agdroid's FormDraftTest.kt (MIT, Copyright (c) 2026 Viktor Usachev). See THIRD_PARTY.md, entry "agdroid: Answer.kt".
package dev.isachivka.agtermremote.pages

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The answers agterm accepts, and no others: it drops the rest without a word. */
class AnswerTest {

    private val radio = Question.Choices(
        listOf(Question.Choice("0", "Postgres", null), Question.Choice("1", "SQLite", null)),
        multiple = false, checked = emptyList(), other = "Other",
    )
    private val boxes = radio.copy(multiple = true, checked = listOf("1"))

    private fun ask(input: Question.Input? = null, choices: Question.Choices? = null) = Question(
        id = "A", offer = 5, title = "Q?", message = "",
        buttons = listOf(Question.Button("next", "Next"), Question.Button("no", "Cancel")),
        defaultId = "next", cancelId = "no", destructiveId = null, remaining = null, input = input, choices = choices,
    )

    @Test
    fun `text picks the free row of a single choice, and clearing it gives the old pick back`() {
        val q = ask(choices = radio)
        var d = Draft.of(q)
        assertEquals(listOf("0"), d.selected)
        d = d.toggle("1").withText("MySQL")
        assertTrue(d.otherSelected)
        assertEquals(Answer("next", text = "MySQL", selected = emptyList()), q.answer("next", d))
        d = d.withText("   ")
        assertFalse(d.otherSelected)
        assertEquals(Answer("next", selected = listOf("1")), q.answer("next", d))
    }

    @Test
    fun `the free row cannot be picked while it is empty`() {
        val d = Draft.of(ask(choices = radio))
        assertEquals(d, d.toggleOther())
    }

    @Test
    fun `boxes answer in agterm's order, with the free row beside them`() {
        val q = ask(choices = boxes)
        var d = Draft.of(q).toggle("0").withText("Mongo")
        assertEquals(Answer("next", text = "Mongo", selected = listOf("0", "1")), q.answer("next", d))
        d = d.toggleOther()
        assertNull(q.answer("next", d)!!.text)
        d = d.toggle("0").toggle("1")
        assertEquals(Answer("next", selected = emptyList()), q.answer("next", d))
    }

    @Test
    fun `a line takes no line break and a text area no other control character`() {
        val line = ask(input = Question.Input(false, "", null))
        assertEquals(Answer("next", text = ""), line.answer("next", Draft.of(line)))
        assertNull(line.answer("next", Draft.of(line).withText("a\nb")))
        val area = ask(input = Question.Input(true, "x", null))
        assertEquals("x", Draft.of(area).text)
        assertEquals("a\nb\tc", area.answer("next", Draft.of(area).withText("a\nb\tc"))!!.text)
        assertNull(area.answer("next", Draft.of(area).withText("a\u0007")))
    }

    @Test
    fun `cancel is a dismissal whatever was typed, and an unknown button is nothing`() {
        val q = ask(input = Question.Input(false, "", null))
        assertEquals(Answer(null), q.answer("no", Draft.of(q).withText("a\nb")))
        assertNull(q.answer("never offered", Draft.of(q)))
    }

    @Test
    fun `text is cut to the limit between characters`() {
        val q = ask(input = Question.Input(true, "", null))
        assertEquals(MAX_ANSWER_BYTES / 2, Draft.of(q).withText("\u00e9".repeat(40_000)).text.length)
        val combining = Draft.of(q).withText("a".repeat(MAX_ANSWER_BYTES - 1) + "e\u0301")
        assertEquals("a".repeat(MAX_ANSWER_BYTES - 1), combining.text)
    }
}
