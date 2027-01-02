package dev.isachivka.agtermremote.agterm

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** A session asked for by a link: opened once the laptop's list has it, once, and never another in its place. */
class ShowSessionTest {

    /** A laptop that answers each request by what it is, so a test does not count polls. */
    private class Mac(@Volatile var rows: List<String>) {
        val asked = CopyOnWriteArrayList<JSONObject>()
        @Volatile var reachable = true

        /** Runs while a list is on its way: what it returns is what the list says. */
        @Volatile var listing: () -> List<String> = { rows }

        fun connect(): BridgeConnection {
            if (!reachable) throw IOException("the laptop is away")
            val replies = LinkedBlockingQueue<Byte>()
            val line = StringBuilder()
            val output = object : OutputStream() {
                override fun write(b: Int) {
                    if (!reachable) throw IOException("the laptop is away")
                    if (b.toChar() != '\n') { line.append(b.toChar()); return }
                    val request = JSONObject(line.toString()).also { line.clear() }
                    asked += request
                    (answer(request) + "\n").toByteArray().forEach(replies::put)
                }
            }
            val input = object : InputStream() {
                override fun read(): Int = replies.take().toInt()
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    b[off] = replies.take()
                    var n = 1
                    while (n < len) b[off + n++] = replies.poll() ?: return n - 1
                    return n
                }
            }
            return BridgeConnection.ofStreams(input, output)
        }

        private fun answer(request: JSONObject): String = when (request.getString("verb")) {
            "sessions" -> """{"ok":true,"sessions":[${listing().joinToString(",")}]}"""
            "screen" -> if (request.optString("pane") == "right" && rightGone) """{"ok":false,"error":"that pane is gone","detail":"session has no split pane"}"""
                else """{"ok":true,"text":"output","digest":"d1"}"""
            else -> """{"ok":true}"""
        }

        @Volatile var rightGone = false
        fun lists() = asked.count { it.getString("verb") == "sessions" }
        fun screens() = asked.filter { it.getString("verb") == "screen" }
    }

    private val mac = Mac(listOf(row("A"), row("B", split = true), row("F", page = true)))
    private var made: AgtermSessions? = null

    private fun row(id: String, split: Boolean = false, page: Boolean = false) =
        """{"id":"$id","workspace":"main","name":"$id","active":true,"split":$split${if (page) ""","pages":[{"id":"p","kind":"html","pane":"left"}]""" else ""}}"""

    /** [io] is the test's own thread, unless the test holds a reply back. */
    private fun holder(io: CoroutineDispatcher = Dispatchers.Unconfined) = AgtermSessions(
        connect = mac::connect,
        scope = CoroutineScope(Dispatchers.Unconfined),
        io = io,
        pollIntervalMs = 600_000,
        quietRetriesMs = emptyList(),
        healIntervalMs = 20,
    ).also { made = it }

    @After fun tearDown() { made?.release() }

    private val AgtermSessions.listed get() = state.value as AgtermUiState.Sessions
    private val AgtermSessions.open get() = (state.value as? AgtermUiState.Sessions)?.watching?.id

    private suspend fun AgtermSessions.shows(id: String, pane: Pane, from: String? = null) = withTimeout(5_000) { show(id, pane, from).join() }

    private suspend fun AgtermSessions.recovers() = withTimeout(5_000) {
        assertTrue("${state.value}", state.value is AgtermUiState.Failed)
        mac.reachable = true
        state.first { (it as? AgtermUiState.Sessions)?.watching != null }
    }

    @Test
    fun `a link opens its session on a fresh start, on the pane it names`() = runBlocking {
        val sessions = holder()
        sessions.shows("B", Pane.Right)
        assertEquals("B", sessions.open)
        assertEquals(Pane.Right, sessions.paneShown.value)
    }

    @Test
    fun `the pane is the link's, whatever was read there last`() = runBlocking {
        val sessions = holder()
        sessions.shows("B", Pane.Right)
        sessions.shows("B", Pane.Left)
        assertEquals(Pane.Left, sessions.paneShown.value)
    }

    @Test
    fun `a link leads out of another open session`() = runBlocking {
        val sessions = holder()
        sessions.refresh().join()
        sessions.open(sessions.listed.sessions.first { it.id == "A" })
        sessions.shows("B", Pane.Left)
        assertEquals("B", sessions.open)
    }

    @Test
    fun `an id is the same in either case`() = runBlocking {
        val sessions = holder()
        sessions.shows("b", Pane.Left)
        assertEquals("B", sessions.open)
    }

    @Test
    fun `a link fires once`() = runBlocking {
        val sessions = holder()
        sessions.shows("B", Pane.Left)
        sessions.stopWatching()
        sessions.refresh().join()
        assertEquals(null, sessions.open)
    }

    @Test
    fun `a session that is gone leaves the list, not the one that was open`() = runBlocking {
        val sessions = holder()
        sessions.refresh().join()
        sessions.open(sessions.listed.sessions.first { it.id == "A" })
        sessions.shows("GONE", Pane.Left)
        assertEquals(null, sessions.open)
        mac.rows += row("GONE")
        sessions.refresh().join()
        assertEquals("the link was over", null, sessions.open)
    }

    /** A page over the old session would else stay on the screen with no session under it. */
    @Test
    fun `the screen is told to let go once, whether the session is there or gone`() = runBlocking {
        val sessions = holder()
        for (id in listOf("B", "GONE")) {
            var left = 0
            withTimeout(5_000) { sessions.show(id, Pane.Left) { left++ }.join() }
            assertEquals(id, 1, left)
        }
    }

    /** The left pane is another agent's. */
    @Test
    fun `a right pane that is gone does not open the left one`() = runBlocking {
        val sessions = holder()
        sessions.shows("A", Pane.Right)
        assertEquals(null, sessions.open)
        assertTrue("the left pane was read", mac.screens().isEmpty())
    }

    @Test
    fun `a right pane that goes after the list is a refusal and not the left pane`() = runBlocking {
        mac.rightGone = true
        val sessions = holder()
        sessions.shows("B", Pane.Right)
        assertTrue("${sessions.state.value}", sessions.state.value is AgtermUiState.Refused)
        assertEquals(listOf("right"), mac.screens().map { it.optString("pane") })
    }

    /** The list on its way was asked for before the session was made, so its silence says nothing. */
    @Test
    fun `a list asked for before the link does not decide`() = runBlocking {
        val asked = CountDownLatch(1)
        val answer = CountDownLatch(1)
        mac.listing = {
            if (mac.lists() == 1) {
                asked.countDown()
                answer.await(5, TimeUnit.SECONDS)
                listOf(row("A"))
            } else listOf(row("A"), row("NEW"))
        }
        val sessions = holder(Dispatchers.IO)
        val first = sessions.refresh()
        assertTrue(asked.await(5, TimeUnit.SECONDS))
        sessions.show("NEW", Pane.Left)
        answer.countDown()
        withTimeout(5_000) { first.join() }
        assertEquals("NEW", sessions.open)
        assertEquals(2, mac.lists())
        assertEquals("opened more than once", 1, sessions.opened.value)
    }

    @Test
    fun `a link waits for a laptop that is away`() = runBlocking {
        mac.reachable = false
        val sessions = holder()
        sessions.shows("B", Pane.Right)
        sessions.recovers()
        assertEquals("B", sessions.open)
        assertEquals(Pane.Right, sessions.paneShown.value)
    }

    @Test
    fun `a session opened by hand ends the link`() = runBlocking {
        val sessions = holder()
        sessions.refresh().join()
        val rows = sessions.listed.sessions
        mac.listing = { sessions.open(rows.first { it.id == "A" }); mac.rows }
        sessions.shows("B", Pane.Left)
        assertEquals("A", sessions.open)
    }

    // ---- back

    @Test
    fun `back leads to the session whose page had the link, then to the list`() = runBlocking {
        val sessions = holder()
        sessions.shows("B", Pane.Right, from = "F")
        sessions.leave()?.join()
        assertEquals("F", sessions.open)
        sessions.leave()?.join()
        assertEquals(null, sessions.open)
    }

    @Test
    fun `back after a link from outside leads to the list`() = runBlocking {
        val sessions = holder()
        sessions.shows("B", Pane.Right, from = "F")
        sessions.shows("A", Pane.Left)
        sessions.leave()?.join()
        assertEquals(null, sessions.open)
    }

    @Test
    fun `back after a session opened by hand leads to the list`() = runBlocking {
        val sessions = holder()
        sessions.shows("B", Pane.Right, from = "F")
        sessions.open(sessions.listed.sessions.first { it.id == "A" })
        sessions.leave()?.join()
        assertEquals(null, sessions.open)
    }

    @Test
    fun `back to a session that is gone is the list`() = runBlocking {
        val sessions = holder()
        sessions.shows("B", Pane.Right, from = "F")
        mac.rows = listOf(row("B", split = true))
        sessions.leave()?.join()
        assertEquals(null, sessions.open)
    }

    @Test
    fun `an outage does not lose the way back`() = runBlocking {
        val sessions = holder()
        sessions.shows("B", Pane.Left, from = "F")
        mac.reachable = false
        sessions.refresh().join()
        sessions.recovers()
        assertEquals("B", sessions.open)
        sessions.leave()?.join()
        assertEquals("F", sessions.open)
    }
}
