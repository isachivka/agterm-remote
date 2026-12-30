// Adapted from agdroid (MIT, Copyright (c) 2026 Viktor Usachev). See THIRD_PARTY.md, entry "agdroid: the review core".
package dev.isachivka.agtermremote.pages.review

import dev.isachivka.agtermremote.pages.review.ReviewModel.Target
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The rules of the review screen: typed text and outside edits do not wipe each other out (iOS `ReviewChannelTests`, `ReviewModel`). */
class ReviewModelTest {
    private val multi = ReviewCard("A1", ReviewCard.Kind.QUESTION, "Which?", options = listOf(ReviewCard.Option("a", checked = true), ReviewCard.Option("b")), multi = true)
    private val one = ReviewCard("A2", ReviewCard.Kind.QUESTION, "Why?", ReviewAnchor(lines = ReviewLines(1, 1)), listOf(ReviewCard.Option("x"), ReviewCard.Option("y")))
    private val review = Review("R", "plan", "/tmp/plan.txt", ReviewKind.DOCUMENT, listOf(multi, one))
    private val content = ReviewContent.of("one\ntwo\nthree\n", review)
    private val second = ReviewAnchor(lines = ReviewLines(2, 2))
    private val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
    private var ended: ReviewExit? = null

    private val holder = object : ReviewHolder {
        override val view = MutableStateFlow<ReviewView?>(ReviewView(ReviewDraft(replies = mapOf("A1" to ReviewReply(listOf("a"), seeded = true)))))
        override var typing = false
        var given = 0
        override fun apply(edit: ReviewEdit): ReviewFailure? {
            val checked = content.check(edit, review) ?: return ReviewFailure.Local(ReviewFailure.Why.TOO_LONG)
            view.value = view.value!!.let { it.copy(draft = it.draft.applying(checked)) }
            return null
        }
        override fun refusedTextIsGone() { given++ }
    }
    private val model = ReviewModel(review, holder, scope).also { it.onEnd = { exit -> ended = exit; null } }
    private val page = ReviewPage(model)

    @After fun tearDown() { model.close(); scope.cancel() }

    /** An edit by a script or another screen. */
    private fun script(edit: ReviewEdit) { assertNull(holder.apply(edit)) }
    private fun note(text: String) = ReviewEdit.Note(second, text)
    private fun state() = Json.parseToJsonElement(page.state(0) { it.toString() }).jsonObject
    private fun item(key: String): JsonObject = state().getValue("items").jsonArray.first { it.jsonObject.getValue("key").jsonPrimitive.content == key }.jsonObject
    private fun say(json: String) = page.take(ReviewPage.message(json)!!)

    @Test fun onlyTheUsersOwnSaveGoesOverAChangeFromElsewhere() {
        assertTrue(model.open(Target.Note(second)))
        model.typed("typed")
        assertTrue(model.store())
        script(note("a script's"))
        assertTrue(model.save())
        assertEquals("typed", model.draft.note(second))

        // the person did not press anything to leave the page: the outside edit stays
        assertTrue(model.open(Target.Note(second)))
        model.typed("typed again\n")
        assertTrue(model.store())
        script(note("a script's"))
        assertNull(model.handOver())
        assertEquals("a script's", model.draft.note(second))
    }

    @Test fun cancellingTheEditorPutsBackWhatWasThere() {
        model.open(Target.Card("A1"))
        model.typed("no")
        assertTrue(model.store())
        model.cancelEditor()
        assertFalse(model.draft.holdsInput) // the agent's own check is not the person's answer again

        script(note("before"))
        model.open(Target.Note(second))
        model.typed("mine")
        assertTrue(model.store())
        script(note("a script's"))
        model.typed("mine again")
        assertTrue(model.store())
        model.cancelEditor()
        assertEquals("a script's", model.draft.note(second))
    }

    @Test fun textTheDraftRefusedStaysInTheEditor() {
        model.open(Target.Note(second))
        model.typed("x".repeat(70_000))
        assertFalse(model.save())
        assertNotNull(model.editor)
        assertTrue(holder.typing) // the Mac learns that there is unsaved text here
        assertNotNull(model.problem)
        assertNotNull(model.handOver())
        model.cancelEditor()
        assertNull(model.problem)
        assertFalse(holder.typing)
        assertEquals(1, holder.given)
    }

    @Test fun aTypedAnswerAndASinglePickReplaceEachOther() {
        model.open(Target.Card("A2"))
        assertTrue(model.choose(0, one))
        assertEquals(listOf("x"), model.draft.replies["A2"]!!.picks)
        model.open(Target.Card("A2"))
        model.typed("neither")
        assertEquals(emptyList<String>(), model.shown(Target.Card("A2")).picks)
        assertTrue(model.save())
        assertEquals(ReviewReply(text = "neither"), model.draft.replies["A2"])
        model.choose(1, one)
        assertEquals(ReviewReply(listOf("y")), model.draft.replies["A2"])
        model.choose(1, one)
        assertNull(model.draft.replies["A2"])
    }

    @Test fun anUnansweredQuestionHoldsTheSubmitBack() {
        val step = say("""{"do":"submit"}""")
        assertEquals(ReviewPage.Step.Unanswered(listOf("card A2")), step)
        assertNull(ended)
        assertEquals("true", item("card A2").getValue("missing").jsonPrimitive.content)
        say("""{"do":"choose","card":"A2","index":0}""")
        assertEquals("false", item("card A2").getValue("missing").jsonPrimitive.content)
        assertEquals(ReviewPage.Step.None, say("""{"do":"submit"}"""))
        assertEquals(ReviewExit.SUBMIT, ended)
    }

    @Test fun cancellingAsksOnceThereIsAnythingToLose() {
        model.open(Target.Note(second))
        model.typed("half")
        model.cancel()
        assertNull(ended)
        model.typed("half a word") // typing takes the question off
        model.cancel()
        assertNull(ended)
        model.cancel()
        assertEquals(ReviewExit.CANCEL, ended)
    }

    @Test fun cancellingAPersonAlreadyAskedDoesNotAskAgain() {
        model.open(Target.Note(second))
        model.typed("half")
        model.cancel(sure = true)
        assertEquals(ReviewExit.CANCEL, ended)
    }

    @Test fun nothingTypedIsCancelledAtOnce() {
        model.cancel()
        assertEquals(ReviewExit.CANCEL, ended)
    }

    // a second editor closed the first, and a late message of the first wrote its text in the wrong place
    @Test fun aLateMessageOfAClosedEditorChangesNothing() {
        say("""{"do":"write","lines":[2,2]}""")
        val first = model.editor!!.id
        say("""{"do":"save","editor":$first,"text":"note"}""")
        assertEquals("note", model.draft.note(second))
        state() // the page knows cards only from it
        say("""{"do":"write","key":"card A2"}""")
        say("""{"do":"typed","editor":$first,"text":"late"}""")
        say("""{"do":"delete","editor":$first}""")
        assertEquals("", model.editor!!.text)
        assertEquals("note", model.draft.note(second))
    }

    @Test fun aNewNoteIsDrawnWhereItIsWritten() {
        script(ReviewEdit.Note(ReviewAnchor(lines = ReviewLines(3, 3)), "third"))
        script(ReviewEdit.Note(ReviewAnchor(), "all"))
        say("""{"do":"write","lines":[2,2]}""")
        val keys = state().getValue("items").jsonArray.map { it.jsonObject.getValue("key").jsonPrimitive.content }
        assertEquals(listOf("card A1", "note   ", "card A2", "note  2 ", "note  3 "), keys)
        assertEquals("true", item("note  2 ").getValue("editing").jsonObject.getValue("isNew").jsonPrimitive.content)
    }

    @Test fun onlyWebLinksLeaveThePage() {
        assertEquals(ReviewPage.Step.Open("https://example.com/a"), say("""{"do":"open","url":"https://example.com/a"}"""))
        for (url in listOf("file:///etc/hosts", "intent://x#Intent;end", "javascript:alert(1)", "https:nohost", "relative"))
            assertEquals(ReviewPage.Step.None, say("""{"do":"open","url":"$url"}"""))
    }
}
