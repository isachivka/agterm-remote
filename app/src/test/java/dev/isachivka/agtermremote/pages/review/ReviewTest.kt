// Adapted from agdroid (MIT, Copyright (c) 2026 Viktor Usachev). See THIRD_PARTY.md, entry "agdroid: the review core".
package dev.isachivka.agtermremote.pages.review

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The draft and the places of a review (agterm `Review.swift`, `ReviewAnchors.swift`). */
class ReviewTest {
    private val one = ReviewCard("A1", ReviewCard.Kind.QUESTION, "Which?", options = listOf(ReviewCard.Option("a"), ReviewCard.Option("b")))
    private val many = ReviewCard("A2", ReviewCard.Kind.QUESTION, "Which ones?", options = listOf(ReviewCard.Option("a", checked = true), ReviewCard.Option("b")), multi = true)
    private val review = Review("R", "plan", "/tmp/plan.md", ReviewKind.DOCUMENT, listOf(one, many))
    private val content = ReviewContent.of("# Plan\r\n\r\nstep\n", review)
    private fun lines(first: Int, last: Int = first) = ReviewAnchor(lines = ReviewLines(first, last))

    @Test fun editsReplaceTheirPlaceAndABlankOneRemovesIt() {
        val a = ReviewDraft().applying(ReviewEdit.Note(lines(1), "first \n")).applying(ReviewEdit.Note(ReviewAnchor(), "all"))
        assertEquals("first", a.note(lines(1)))
        assertEquals(2, a.revision)
        assertEquals(a, a.applying(ReviewEdit.Note(lines(1), "first")))
        val b = a.applying(ReviewEdit.Note(lines(1), "second")).applying(ReviewEdit.Note(ReviewAnchor(), " "))
        assertEquals(listOf(ReviewNote(lines(1), "second")), b.notes)
    }

    @Test fun whatTheAgentCheckedIsNotTheUsersInput() {
        val draft = ReviewDraft(replies = mapOf("A2" to ReviewReply(listOf("a"), seeded = true)))
        assertFalse(draft.applying(ReviewEdit.Reply("A2", ReviewReply(listOf("a")))).holdsInput)
        assertTrue(draft.applying(ReviewEdit.Reply("A2", ReviewReply(listOf("a", "b")))).holdsInput)
    }

    @Test fun aNoteOnTheWholeDocumentLetsUnansweredQuestionsGo() {
        assertEquals(listOf(one, many), ReviewDraft().blocking(review))
        assertEquals(emptyList<ReviewCard>(), ReviewDraft().applying(ReviewEdit.Note(ReviewAnchor(), "later")).blocking(review))
        assertEquals(listOf(many), ReviewDraft().applying(ReviewEdit.Reply("A1", ReviewReply(listOf("a")))).blocking(review))
    }

    @Test fun aCardTakesOnlyItsOwnAnswers() {
        assertNull(one.normalized(ReviewReply(listOf("a", "b"))))
        assertNull(one.normalized(ReviewReply(listOf("a"), text = "mine")))
        assertNull(one.normalized(ReviewReply(listOf("c"))))
        assertNull(one.normalized(ReviewReply(none = true)))
        assertEquals(listOf("a", "b"), many.normalized(ReviewReply(listOf("b", "a")))!!.picks)
        assertNotNull(many.normalized(ReviewReply(none = true)))
        assertNull(many.normalized(ReviewReply(listOf("a"), none = true)))
    }

    @Test fun notesSitOnlyOnRealLines() {
        assertTrue(content.holds(lines(1, 3)))
        assertFalse(content.holds(lines(2))) // an empty line of markdown draws nothing
        assertFalse(content.holds(lines(4)))
        assertFalse(content.holds(lines(0, 1)))
        assertFalse(content.holds(ReviewAnchor("a", ReviewSide.NEW, ReviewLines(1, 1))))
        assertNull(content.check(ReviewEdit.Note(lines(1), "\u044f".repeat(40_000)), review))
    }

    // the removed line "-- a/x" looks like the header "--- a/x" in a patch: the hunk header counts the lines
    @Test fun aPatchIsReadByItsHunkCounts() {
        val patch = ReviewPatch(
            """
            diff --git a/one.sql b/one.sql
            index 1..2 100644
            --- a/one.sql
            +++ b/one.sql
            @@ -4,3 +4,3 @@ head
             keep
            --- a/x
            +++ b/x
             tail
            @@ -20,1 +20,2 @@
             far
            +new
            \ No newline at end of file
            diff --git "a/\321\217.txt" "b/\321\217.txt"
            deleted file mode 100644
            --- "a/\321\217.txt"
            +++ /dev/null
            @@ -1 +0,0 @@
            -gone
            diff --git a/i.png b/i.png
            Binary files a/i.png and b/i.png differ
            """.trimIndent()
        )
        assertEquals(listOf("one.sql", "\u044f.txt", "i.png"), patch.files.map { it.path })
        val diff = ReviewContent.Diff(patch)
        fun holds(path: String, side: ReviewSide?, first: Int, last: Int = first) = diff.holds(ReviewAnchor(path, side, ReviewLines(first, last)))
        assertTrue(holds("one.sql", ReviewSide.OLD, 5))
        assertTrue(holds("one.sql", ReviewSide.NEW, 4, 6))
        assertTrue(holds("one.sql", ReviewSide.NEW, 21))
        assertFalse(holds("one.sql", ReviewSide.OLD, 21))
        assertFalse(holds("one.sql", ReviewSide.NEW, 6, 20)) // there are no lines between hunks
        assertTrue(holds("\u044f.txt", ReviewSide.OLD, 1))
        assertFalse(holds("\u044f.txt", null, 1))
        assertTrue(diff.holds(ReviewAnchor("i.png")))
        assertFalse(diff.holds(ReviewAnchor("other")))
    }

    // the state is the answer of a real agterm-server from master 4e59afc0, with the path replaced; it accepted requests like these
    @Test fun theOriginsStateIsReadAndItsRequestsAreWrittenItsWay() {
        val state = ReviewJson.state(
            """{"readable":true,"unsaved":false,"review":{"kind":"document","id":"FBC57322-6851-4B5A-802B-141DFA512D07","title":"plan.md","path":"\/tmp\/plan.md","cards":[{"text":"Which?","options":[{"recommended":true,"label":"a","checked":false,"description":"one"},{"checked":false,"recommended":false,"label":"b","description":""}],"multi":false,"anchor":{"lines":{"first":3,"last":3}},"kind":"question","id":"A1"},{"multi":true,"kind":"question","anchor":{"lines":{"first":3,"last":3}},"id":"A2","text":"Which ones?","options":[{"description":"","checked":true,"label":"x","recommended":false},{"recommended":false,"label":"y","description":"","checked":false}]},{"multi":false,"id":"A3","kind":"remark","text":"Note","options":[],"anchor":{}}]},"wholeFits":false,"draft":{"notes":[],"replies":{"A2":{"text":"","none":false,"picks":["x"],"seeded":true}},"revision":0},"lossy":false,"fit":false}""".toByteArray()
        )
        assertEquals(listOf("A1"), state.draft.blocking(state.review).map { it.id })
        assertFalse(state.draft.holdsInput)
        assertEquals(ReviewAnchor(), state.review.card("A3")!!.anchor)
        assertEquals(
            """{"edit":{"_0":{"reply":{"card":"A1","_1":{"picks":["b"],"text":"","none":false,"seeded":false}}},"revision":2}}""",
            ReviewJson.request(ReviewRequest.Edit(ReviewEdit.Reply("A1", ReviewReply(listOf("b"))), 2)),
        )
        assertEquals(
            """{"edit":{"_0":{"note":{"_0":{"path":"a.txt","side":"new","lines":{"first":2,"last":3}},"_1":"hm"}},"revision":0}}""",
            ReviewJson.request(ReviewRequest.Edit(ReviewEdit.Note(ReviewAnchor("a.txt", ReviewSide.NEW, ReviewLines(2, 3)), "hm"), 0)),
        )
    }
}
