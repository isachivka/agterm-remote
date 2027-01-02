package dev.isachivka.agtermremote.agterm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionLinkTest {

    private val id = "D219209D-BA82-453D-AF2E-58BAFBA05AA7"

    @Test
    fun `a link names a session and its pane`() {
        assertEquals(SessionLink(id, Pane.Left), SessionLink.of("agterm-remote://session/$id?pane=left"))
        assertEquals(SessionLink(id, Pane.Right), SessionLink.of("agterm-remote://session/$id?pane=right"))
    }

    /** Chrome unwraps this form before the app sees it; the app's own web view does not. */
    @Test
    fun `a page may write it as an intent`() {
        val link = "intent://session/$id?pane=right#Intent;scheme=agterm-remote;package=dev.isachivka.agtermremote;end"
        assertEquals(SessionLink(id, Pane.Right), SessionLink.of(link))
    }

    @Test
    fun `anything else is no link`() {
        listOf(
            null,
            "",
            "https://session/$id?pane=left",
            "agterm-remote://pair/$id?pane=left",
            "agterm-remote://session/flows?pane=left",
            "agterm-remote://session/$id",
            "agterm-remote://session/$id?pane=up",
            "agterm-remote://session/$id?pane=left&text=ls",
            "agterm-remote://session/$id/type?pane=left",
            "intent://session/$id?pane=left",
            "intent://session/$id?pane=left#Intent;scheme=tg;end",
            "intent://session/$id?pane=left#Intent;scheme=agterm-remote;package=org.example.other;end",
            "intent://session/$id?pane=left#Intent;scheme=agterm-remote;package=dev.isachivka.agtermremote.other;end",
            "intent://session/$id?pane=left#Intent;scheme=agterm-remote;S.text=ls;end",
        ).forEach { assertNull("$it", SessionLink.of(it)) }
    }
}
