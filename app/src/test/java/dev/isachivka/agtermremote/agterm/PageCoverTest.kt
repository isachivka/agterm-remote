package dev.isachivka.agtermremote.agterm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PageCoverTest {
    private fun session(vararg pages: SessionPage) =
        BridgeSession(id = "S", workspaceId = "WI", workspace = "W", name = "N", title = "", active = true, splitPane = true, pages = pages.toList())

    private val onLeft = SessionPage("l", review = true, pane = Pane.Left, title = "")
    private val onRight = SessionPage("r", review = false, pane = Pane.Right, title = "")
    private val overAll = SessionPage("w", review = true, pane = Pane.Left, title = "", wide = true)

    @Test
    fun `a page of one pane leaves the other free`() {
        val s = session(onLeft)
        assertEquals(Pane.Left, s.coverOf(Pane.Left))
        assertNull(s.coverOf(Pane.Right))
        assertTrue(s.waitsBeside(Pane.Right))
        assertFalse(s.waitsBeside(Pane.Left))
    }

    @Test
    fun `a page over the whole session covers both, and is taken with the left pane`() {
        val s = session(overAll)
        assertEquals(Pane.Left, s.coverOf(Pane.Left))
        assertEquals(Pane.Left, s.coverOf(Pane.Right))
        assertFalse("the same page is not waiting elsewhere", s.waitsBeside(Pane.Left) || s.waitsBeside(Pane.Right))
    }

    @Test
    fun `a pane's own page lies above one over the whole session`() {
        val s = session(overAll, onRight)
        assertEquals(Pane.Right, s.coverOf(Pane.Right))
        assertEquals(Pane.Left, s.coverOf(Pane.Left))
        assertTrue(s.waitsBeside(Pane.Left) && s.waitsBeside(Pane.Right))
    }

    @Test
    fun `a hidden page and one gone past cover nothing`() {
        assertNull(session(onLeft.copy(hidden = true)).coverOf(Pane.Left))
        assertNull(session(onLeft).coverOf(Pane.Left, passed = setOf("l")))
        assertFalse("the toggle leads to a terminal", session(onLeft).waitsBeside(Pane.Right, passed = setOf("l")))
        assertEquals("the next page covers again", Pane.Left, session(onLeft, overAll).coverOf(Pane.Left, passed = setOf("l")))
    }

    /** Both come with the left pane, and only one of them is over the right one. */
    @Test
    fun `a page over the session and one over the left pane are told apart`() {
        val both = session(
            SessionPage("w", review = true, pane = Pane.Left, title = "", wide = true),
            SessionPage("l", review = true, pane = Pane.Left, title = ""),
        )
        assertEquals("w", both.pageOver(Pane.Right)?.id)
        assertEquals("l", both.pageOver(Pane.Left)?.id)
        assertEquals(setOf("l"), both.pagesBeside(Pane.Right))
        assertTrue("the left pane has another page", both.waitsBeside(Pane.Right))
    }
}
