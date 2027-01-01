package dev.isachivka.agtermremote.agterm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/** agterm's top-level sessions have no heading on the Mac, so they have none here, and nothing to fold them by. */
class TopLevelSessionsTest {

    private val listing = BridgeConnection.ofStreams(
        ByteArrayInputStream(
            (
                """{"ok":true,"sessions":[{"id":"t1","workspace_id":"ROOT","name":"one"},{"id":"t2","workspace_id":"ROOT","name":"two"},""" +
                    """{"id":"s1","workspace_id":"W1","workspace":"work","name":"three"}],""" +
                    """"workspaces":[{"id":"ROOT","name":"","root":true},{"id":"W1","name":"work"}]}""" + "\n"
                ).toByteArray(),
        ),
        ByteArrayOutputStream(),
    ).sessions()
    private val groups = groupByWorkspace(listing.sessions, listing.workspaces)
    private val everything = setOf("ROOT", "W1")

    @Test
    fun `the bridge's word for them reaches the group`() {
        assertEquals(listOf(true, false), groups.map { it.root })
        assertEquals(listOf("t1", "t2"), groups.first().sessions.map { it.id })
    }

    @Test
    fun `they have no heading`() {
        assertEquals(listOf("t1", "t2", "workspace-W1", "s1"), ListPosition.listKeys(groups, emptySet()))
    }

    @Test
    fun `they stay in sight when everything is folded, even by an id kept from before`() {
        assertEquals(listOf("t1", "t2", "workspace-W1"), ListPosition.listKeys(groups, everything))
        assertFalse(groups.first().shut(everything))
        assertTrue(groups.last().shut(everything))
    }

    @Test
    fun `folding everything leaves them out`() {
        assertEquals(listOf("W1"), groups.foldable())
        assertTrue(CollapsedWorkspaces.allClosed(setOf("W1"), groups.foldable()))
    }

    @Test
    fun `the list returns to their row, and never to a heading that is not there`() {
        val on = ListPosition.Anchor("t2", 7)
        assertEquals(ListPosition.Target(1, 7), ListPosition.restore(on, groups, everything))
        assertNull(ListPosition.afterDelete(on, RenameTarget.Session("t2"), groups))
    }
}
