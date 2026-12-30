package dev.isachivka.agtermremote.pages

import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.isachivka.agtermremote.MainActivity
import dev.isachivka.agtermremote.pages.review.TAG_REVIEW_WEB
import dev.isachivka.agtermremote.pages.web.TAG_PAGE_WEB
import dev.isachivka.agtermremote.ui.nav.pairWith
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

/**
 * **A review open in agterm is answered from the phone, and the command waiting on the Mac gets the answer.**
 *
 * Run it through `scripts/review-end-to-end.sh`, which opens the review in a session of its own, starts a bridge
 * from this tree and reads what the waiting command printed. Without its arguments the test is skipped.
 */
@RunWith(AndroidJUnit4::class)
class ReviewEndToEndTest {

    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun reviewsAreNotedReturnedCancelledAndSubmitted() {
        val arguments = InstrumentationRegistry.getArguments()
        val code = arguments.getString("pairingCode")
        val title = arguments.getString("review")
        val diff = arguments.getString("diff")
        val html = arguments.getString("html")
        assumeTrue("no pairing code or reviews; see scripts/review-end-to-end.sh", listOf(code, title, diff, html).none { it == null })
        val page = arguments.getString("page")
        val notes = arguments.getString("notes")
        assumeTrue("no pages; see scripts/review-end-to-end.sh", page != null && notes != null)
        compose.pairWith(code!!)

        // A page's own button answers the command that opened it, and the page is over on both sides.
        open(page!!, TAG_PAGE_WEB)
        onPage("(() => { const b = document.querySelector('form button'); if (!b) return false; document.querySelector('form input').value = 'from the phone'; b.click(); return true })()")
        compose.waitUntil(WAIT) { there("agterm_list") }

        // Left in the middle of a word: nothing but leaving hands it over.
        open(diff!!)
        onPage("document.querySelectorAll('.row.added').length > 0")
        noteTheFile("typed on the phone")
        compose.onNodeWithTag(TAG_PANE_RETURN).performClick()

        // Markdown whose links work is a kind of page of its own to agterm. Ended here, it is closed on the Mac.
        open(notes!!, TAG_PAGE_WEB)
        onPage("document.querySelector('#agterm-page h1')?.textContent === 'Rendered notes'")
        compose.onNodeWithTag(TAG_PANE_CLOSE).performClick()
        compose.onNodeWithTag(TAG_PANE_END).performClick()
        compose.waitUntil(WAIT) { there("agterm_list") }

        // Ending asks first, and the question itself offers to close the review and keep it: it is on its row again.
        open(html!!)
        onPage("!!document.querySelector('iframe')?.contentDocument?.body?.textContent.includes('Rendered heading')")
        noteTheFile("lost with the review")
        compose.onNodeWithTag(TAG_PANE_CANCEL).performClick()
        compose.onNodeWithTag(TAG_PANE_KEEP).performClick()
        open(html)
        onPage("(() => { const b = document.querySelector('.bar button.file'); return !!b && !b.disabled })()")
        compose.onNodeWithTag(TAG_PANE_CANCEL).performClick()
        compose.onNodeWithTag(TAG_PANE_END).performClick()
        compose.waitUntil(WAIT) { there("agterm_list") }

        open(title!!)
        onPage("(() => { const c = document.querySelectorAll('.choice.one'); if (c.length < 2) return false; c[1].click(); return true })()")
        onPage(SECOND_IS_CHOSEN)

        // Turned over, the phone draws the page again from the same draft.
        compose.activityRule.scenario.recreate()
        onPage(SECOND_IS_CHOSEN)

        // Returning ends nothing: the review is still on its row, with the answer in it.
        compose.onNodeWithTag(TAG_PANE_RETURN).performClick()
        open(title)
        onPage(SECOND_IS_CHOSEN)

        onPage("(() => { const b = document.querySelector('button.submit, .submit'); if (!b || b.classList.contains('held')) return false; b.click(); return true })()")
        compose.waitUntil(WAIT) { !there(TAG_REVIEW_WEB) && !there(TAG_PANE_WAITING) }
        check(!there(TAG_PANE_OVER)) { "the review ended with a message instead of closing" }
    }

    private fun noteTheFile(text: String) {
        onPage("(() => { const b = document.querySelector('.bar button.file'); if (!b || b.disabled) return false; b.click(); return true })()")
        onPage("(() => { const a = document.querySelector('.editor textarea'); if (!a) return false; a.value = '$text'; a.dispatchEvent(new Event('input')); return true })()")
    }

    private fun there(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun open(title: String, web: String = TAG_REVIEW_WEB) {
        val label = hasText(title, substring = true)
        compose.waitUntil(WAIT) {
            runCatching { compose.onNodeWithTag("agterm_list").performScrollToNode(label) }.isSuccess
        }
        compose.onNode(label).performClick()
        compose.waitUntil(WAIT) { there(web) }
    }

    /** Repeats [js] on the page until it says true. Through [compose], because the page is not drawn without it. */
    private fun onPage(js: String) {
        val answer = AtomicReference<String?>()
        compose.waitUntil(WAIT) {
            compose.waitForIdle()
            if (answer.get() == "true") return@waitUntil true
            compose.activityRule.scenario.onActivity { activity ->
                webViews(activity.window.decorView).lastOrNull()
                    ?.evaluateJavascript(js) { got -> answer.compareAndSet(null, got.takeIf { it == "true" }) }
            }
            Thread.sleep(200)
            false
        }
    }

    private fun webViews(view: View): List<WebView> = when (view) {
        is WebView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { webViews(view.getChildAt(it)) }
        else -> emptyList()
    }

    private companion object {
        const val WAIT = 30_000L
        const val SECOND_IS_CHOSEN = "(() => { const c = document.querySelectorAll('.choice.one'); return c.length > 1 && c[1].classList.contains('on') })()"
    }
}
