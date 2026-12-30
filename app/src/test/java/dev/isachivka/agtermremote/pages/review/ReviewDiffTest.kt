// Adapted from agdroid (MIT, Copyright (c) 2026 Viktor Usachev). See THIRD_PARTY.md, entry "agdroid: the review core".
package dev.isachivka.agtermremote.pages.review

import dev.isachivka.agtermremote.pages.review.ReviewSide.NEW
import dev.isachivka.agtermremote.pages.review.ReviewSide.OLD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A row on the page and a place in the file: a mistake here puts a person's note on the wrong line (iOS `ReviewAnchorsTests`). */
class ReviewDiffTest {
    private val patch = ReviewPatch("""
        diff --git a/a.go b/a.go
        --- a/a.go
        +++ b/a.go
        @@ -1,4 +1,4 @@
         one
        -two
        +TWO
         three
         four
        @@ -20,2 +20,3 @@
         twenty
        +added
         last
        diff --git a/b.sql b/b.sql
        --- a/b.sql
        +++ b/b.sql
        @@ -1,2 +1,1 @@
        --- a comment
         select 1

        """.trimIndent())
    private fun at(path: String, side: ReviewSide, first: Int, last: Int = first) = ReviewAnchor(path, side, ReviewLines(first, last))
    private fun long() =
        ReviewPatch("diff --git a/a b/a\n--- a/a\n+++ b/a\n@@ -1,40 +1,41 @@\n+new\n" + (1..40).joinToString("") { " line $it\n" })

    @Test fun aLineOfThePageNamesTheLineOfItsFile() {
        val diff = ReviewDiff(patch)
        val shown = diff.text.split('\n')
        for ((text, place) in listOf("two" to at("a.go", OLD, 2), "TWO" to at("a.go", NEW, 2), "last" to at("a.go", NEW, 22),
            "-- a comment" to at("b.sql", OLD, 1), "select 1" to at("b.sql", NEW, 1))) {
            val row = shown.indexOf(text)
            assertEquals(place, diff.anchor(row))
            assertEquals(row, diff.row(place))
        }
        assertNull(diff.anchor(shown.size - 1))
        assertEquals(1, diff.file(at("b.sql", OLD, 1)))
        assertEquals(listOf(4 to 15), diff.gaps(diff.files[0]))
    }

    @Test fun theMarkOfAChangeTakesAllItsLines() {
        val diff = ReviewDiff(ReviewPatch("diff --git a/a b/a\n--- a/a\n+++ b/a\n@@ -5,3 +5,2 @@\n-x\n-y\n-z\n+X\n+Y\n@@ -20,0 +20 @@\n+far\n"))
        assertEquals(at("a", OLD, 5, 7), diff.changeAnchor(1))
        assertEquals(at("a", NEW, 5, 6), diff.changeAnchor(4)) // the next hunk is another change
    }

    @Test fun aLineANoteIsOnIsNeverLeftOut() {
        val note = at("a", NEW, 30)
        assertNull(ReviewDiff(long().view(emptySet())).row(note))
        val diff = ReviewDiff(long().view(setOf(note)))
        assertEquals(note, diff.anchor(diff.row(note)!!))
        assertEquals(33, diff.files[0].lines.last().new)
        assertEquals(33, diff.files[0].lines.size + diff.gaps(diff.files[0]).sumOf { it.second })
    }

    @Test fun aFileThatBecameALinkTakesNotesOnBothSides() {
        val diff = ReviewDiff(ReviewPatch("diff --git a/conf b/conf\ndeleted file mode 100644\n--- a/conf\n+++ /dev/null\n@@ -1,2 +0,0 @@\n-one\n-two\n" +
            "diff --git a/conf b/conf\nnew file mode 120000\n--- /dev/null\n+++ b/conf\n@@ -0,0 +1 @@\n+shared/conf\n\\ No newline at end of file\n"))
        assertEquals(1, diff.row(at("conf", OLD, 2)))
        assertEquals(2, diff.row(at("conf", NEW, 1)))
        assertEquals(listOf(ReviewDiff.Status.DELETED, ReviewDiff.Status.ADDED), diff.files.map { it.status })
    }

    @Test fun aConflictedFileIsListedWithoutItsChanges() {
        val other = "diff --git a/c b/c\n--- a/c\n+++ b/c\n@@ -1 +1 @@\n-x\n+y\n"
        for (conflict in listOf("diff --cc a b\nindex 1,2..0\n--- a/a b\n+++ b/a b\n@@@ -1,1 -1,1 +1,4 @@@\n++<<<<<<< HEAD\n +Y\n", "* Unmerged path a b\n"))
            for (text in listOf(conflict + other, other + conflict)) {
                val file = ReviewDiff(ReviewPatch(text)).files.associateBy { it.path }.also { assertEquals(setOf("a b", "c"), it.keys) }.getValue("a b")
                assertTrue(file.lines.isEmpty() && file.facts.isNotEmpty())
            }
    }

    @Test fun onlyTheWordsThatChangedAreMarked() {
        fun words(old: String, new: String) = ReviewDiff.wordDiff(old, new)?.let { (a, b) -> a.map(old::substring) to b.map(new::substring) }
        assertEquals(listOf("two") to listOf("three"), words("val x = two + 1", "val x = three + 1"))
        assertEquals(emptyList<String>() to listOf("🙂"), words("\u0451\u043b\u043a\u0430 \u0442\u0443\u0442", "\u0451\u043b\u043a\u0430 \u0442\u0443\u0442🙂"))
        assertNull(words("alpha", "beta gamma"))
    }

    // a note from the Mac on a line the phone does not show: otherwise it would hang over the file without a line
    @Test fun aNoteOnAHiddenLineAsksForAWiderDiff() {
        val review = Review("R", "git diff", "git diff", ReviewKind.DIFF)
        val holder = object : ReviewHolder {
            override val view = MutableStateFlow<ReviewView?>(ReviewView(ReviewDraft()))
            override var typing = false
            override fun apply(edit: ReviewEdit): ReviewFailure? { view.value = ReviewView(view.value!!.draft.applying(edit)); return null }
            override fun refusedTextIsGone() {}
        }
        val model = ReviewModel(review, holder, CoroutineScope(Job() + Dispatchers.Unconfined))
        val page = ReviewPage(model, wholeFits = true)
        fun lay() = page.anchors.let { page.show(ReviewDiff(long().view(it)), it) }
        lay()
        fun say(json: String) = page.take(ReviewPage.message(json)!!)
        say("""{"do":"write","row":0}""")
        say("""{"do":"save","editor":${model.editor!!.id},"text":"mine"}""")
        assertEquals("mine", model.draft.note(at("a", NEW, 1)))
        assertFalse(page.isNarrow)
        holder.apply(ReviewEdit.Note(at("a", NEW, 30), "the Mac's"))
        assertTrue(page.isNarrow)
        lay()
        assertFalse(page.isNarrow)
        assertEquals(ReviewPage.Step.Whole, say("""{"do":"whole"}"""))
        assertTrue(page.whole)
        model.close()
    }
}
