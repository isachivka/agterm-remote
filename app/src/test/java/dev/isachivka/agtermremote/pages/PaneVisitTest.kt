package dev.isachivka.agtermremote.pages

import dev.isachivka.agtermremote.agterm.BridgeConnection
import dev.isachivka.agtermremote.agterm.Pane
import dev.isachivka.agtermremote.pages.review.ReviewAnchor
import dev.isachivka.agtermremote.pages.review.ReviewEdit
import dev.isachivka.agtermremote.pages.review.ReviewExit
import dev.isachivka.agtermremote.pages.review.ReviewFailure
import dev.isachivka.agtermremote.pages.review.ReviewLines
import dev.isachivka.agtermremote.pages.review.ReviewView
import dev.isachivka.agtermremote.pages.web.PageSource
import dev.isachivka.agtermremote.wire.WireFailure
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

/** A visit from the tap to the pane being back, with the test in the place of the bridge and of agterm behind it. */
class PaneVisitTest {

    private val executor = Executors.newSingleThreadExecutor()

    /** Runs at once what is launched from its own thread, as the app's own `Dispatchers.Main.immediate` does. */
    private val main = object : CoroutineDispatcher() {
        private val mine = executor.submit<Thread> { Thread.currentThread() }.get()
        override fun isDispatchNeeded(context: CoroutineContext) = Thread.currentThread() != mine
        override fun dispatch(context: CoroutineContext, block: Runnable) = executor.execute(block)
    }
    private val scope = CoroutineScope(SupervisorJob() + main)
    private val bridge = FakeBridge()
    private val second = ReviewAnchor(lines = ReviewLines(2, 2))

    @After fun tearDown() {
        bridge.close()
        scope.cancel()
        executor.shutdown()
    }

    private fun visit(connect: () -> BridgeConnection? = bridge::connect) =
        runBlocking(main) { PaneVisit("SESSION-1", Pane.Left, connect, scope) }

    private fun PaneVisit.until(what: (VisitState) -> Boolean) = runBlocking { withTimeout(WAIT) { state.first(what) } }

    /** The review on the screen, read as its screen would read it. */
    private fun PaneVisit.review(offer: Int = 1) = until { s -> s.pages.any { it.offered.offer == offer } }.pages.single().review!!
        .also { runBlocking(main) { it.load() } }

    private fun until(what: () -> Boolean) {
        val end = System.nanoTime() + WAIT * 1_000_000
        while (!what()) {
            check(System.nanoTime() < end) { "not in time" }
            Thread.sleep(5)
        }
    }

    @Test
    fun `a review is submitted once, and its close comes before its answer`() {
        val visit = visit()
        val review = visit.review()
        runBlocking(main) { assertNull(review.apply(ReviewEdit.Note(second, "a/note"))) }
        bridge.onReview = { request, answer ->
            if ("submit" in request) bridge.say("""{"type":"present","kind":"page.close","body":{"page":"P"}}""")
            answer()
        }
        runBlocking(main) { assertNull(review.exit(ReviewExit.SUBMIT)) }
        assertEquals(VisitEnd.Done(ReviewExit.SUBMIT), visit.until { it.over != null }.over)
        assertEquals(1, bridge.requests.count { "submit" in it })
        assertTrue("agterm has the note before the submit", "a/note" in bridge.requests.first { "edit" in it })
        assertEquals("the pane does not wait for the bridge to find it empty", "return", bridge.heard.last().getString("type"))
    }

    @Test
    fun `what was typed last arrives before the pane goes back`() {
        val visit = visit()
        val review = visit.review()
        review.saveScreen = { review.apply(ReviewEdit.Note(second, "last words")) }
        runBlocking(main) { visit.leave() }
        assertEquals(VisitEnd.Ended(ViewEnd.Returned), visit.until { it.over != null }.over)
        val types = bridge.heard.map { it.getString("type") }
        assertTrue("last words" in bridge.requests.single { "edit" in it })
        assertTrue("agterm is told nothing more will come", bridge.requests.any { it.startsWith("""{"flushed":""") })
        assertEquals("return", types.last())
    }

    @Test
    fun `a broken channel is reported, and the page offered again is a new one`() {
        val visit = visit()
        val first = visit.review()
        bridge.say("""{"type":"lost","page":"P","offer":1}""")
        until { bridge.heard.any { it.optString("kind") == "page.closed" } }
        assertEquals("channel-lost", bridge.heard.single { it.optString("kind") == "page.closed" }.getJSONObject("body").getString("reason"))
        bridge.offer(2)
        val again = visit.review(offer = 2)
        assertTrue(again !== first)
        runBlocking(main) { assertNull(again.apply(ReviewEdit.Note(second, "over the new channel"))) }
        until { bridge.requests.any { "over the new channel" in it } }
    }

    @Test
    fun `a submit nobody confirmed is neither called done nor sent again`() {
        val visit = visit()
        val review = visit.review()
        bridge.onReview = { request, answer -> if ("submit" in request) bridge.drop() else answer() }
        runBlocking(main) { review.exit(ReviewExit.SUBMIT) }
        assertEquals(VisitEnd.Unconfirmed, visit.until { it.over != null }.over)
        assertEquals(1, bridge.requests.count { "submit" in it })
    }

    @Test
    fun `one review submitted does not hide the connection lost under another`() {
        val visit = visit()
        val first = visit.review()
        bridge.offer(1, page = "Q")
        visit.until { it.pages.size == 2 }
        bridge.onReview = { request, answer ->
            if ("submit" in request) bridge.say("""{"type":"present","kind":"page.close","body":{"page":"P"}}""")
            answer()
        }
        runBlocking(main) { assertNull(first.exit(ReviewExit.SUBMIT)) }
        visit.until { s -> s.pages.map { it.offered.id } == listOf("Q") }
        bridge.drop()
        assertEquals(VisitEnd.Unreachable(WireFailure.CannotReach), visit.until { it.over != null }.over)
    }

    @Test
    fun `text that did not arrive is told, and a submit that waited for it was never sent`() {
        val visit = visit()
        val review = visit.review()
        bridge.onReview = { request, answer -> if ("edit" in request) bridge.drop() else answer() }
        runBlocking(main) {
            assertNull(review.apply(ReviewEdit.Note(second, "into the void")))
            assertEquals(ReviewFailure.Why.GONE, (review.exit(ReviewExit.SUBMIT) as ReviewFailure.Local).why)
        }
        val end = visit.until { it.over != null }
        assertTrue("nothing was sent that could have ended it", end.over is VisitEnd.Unreachable)
        assertTrue(end.textMissing)
        assertTrue(bridge.requests.none { "submit" in it })
    }

    @Test
    fun `a submit refused after the owner left is told`() {
        val visit = visit()
        val review = visit.review()
        val left = CountDownLatch(1)
        bridge.onReview = { request, answer -> if ("submit" in request) { left.await(WAIT, TimeUnit.MILLISECONDS); bridge.refuse("not now") } else answer() }
        scope.launch { review.exit(ReviewExit.SUBMIT) }
        until { bridge.requests.any { "submit" in it } }
        runBlocking(main) { visit.leave() }
        left.countDown()
        val end = visit.until { it.over != null }
        assertEquals(VisitEnd.Ended(ViewEnd.Returned), end.over)
        assertTrue(end.stillOpen)
        assertFalse(end.textMissing)
    }

    @Test
    fun `a refusal the owner has read is not told again`() {
        val visit = visit()
        val review = visit.review()
        bridge.onReview = { request, answer -> if ("submit" in request) bridge.refuse("not now") else answer() }
        runBlocking(main) { assertEquals(ReviewFailure.Refused("not now"), review.exit(ReviewExit.SUBMIT)) }
        assertEquals(ReviewView.Problem.Refused(ReviewFailure.Refused("not now")), review.view.value!!.problem)
        runBlocking(main) { visit.leave() }
        assertFalse(visit.until { it.over != null }.stillOpen)
    }

    @Test
    fun `agterm hears of a page at once and of what it asked for`() {
        val visit = visit()
        visit.review()
        fun states() = bridge.heard.filter { it.optString("kind") == "page.state" }.map { it.getJSONObject("body") }
        until { states().isNotEmpty() }
        assertEquals("loading", states().first().getString("load"))
        bridge.say("""{"type":"present","kind":"page.command","body":{"page":"P","seq":7,"action":"hide"}}""")
        assertTrue(visit.until { it.pages.single().hidden }.pages.single().hidden)
        until { states().last().getInt("appliedSeq") == 7 }
        assertTrue(states().last().getBoolean("hidden"))
    }

    @Test
    fun `a page this build cannot draw stays open and is named`() {
        bridge.source = """{"hologram":{"path":"/tmp/a.holo"}}"""
        val page = visit().until { it.pages.isNotEmpty() }.pages.single()
        assertNull(page.review)
        assertEquals(PageSource.Other("hologram"), page.spec!!.source)
        assertEquals("a.html", page.title)
        assertTrue(bridge.heard.none { it.optString("kind") in setOf("page.rejected", "page.closed") })
    }

    private val submit = """{"cmd":"session.overlay.submit","args":{"value":"yes"}}"""

    private fun PaneVisit.html(): VisitPage = until { it.pages.isNotEmpty() }.pages.single()

    @Test
    fun `a page that sent its answer ends the visit as answered, though its close comes first`() {
        bridge.source = """{"file":{"path":"/tmp/a.html"}}"""
        val visit = visit()
        val page = visit.html()
        bridge.onReview = { _, _ ->
            bridge.say("""{"type":"present","kind":"page.close","body":{"page":"P"}}""")
            bridge.reply("""{"ok":true}""")
        }
        runCatching { visit.request(page, submit) }
        assertEquals(VisitEnd.Closed(answered = true), visit.until { it.over != null }.over)
        assertEquals(listOf(submit), bridge.requests.toList())
        assertEquals("return", bridge.heard.last().getString("type"))
    }

    @Test
    fun `an answer agterm refused leaves the page open, and closing it on the Mac later is not an answer`() {
        bridge.source = """{"file":{"path":"/tmp/a.html"}}"""
        val visit = visit()
        val page = visit.html()
        bridge.onReview = { _, _ -> bridge.reply("""{"ok":false,"error":"no"}""") }
        assertTrue("no" in visit.request(page, submit))
        runBlocking(main) { assertEquals(1, visit.state.value.pages.size) }
        bridge.say("""{"type":"present","kind":"page.close","body":{"page":"P"}}""")
        bridge.say("""{"type":"end","reason":"empty"}""")
        assertEquals(VisitEnd.Ended(ViewEnd.Empty), visit.until { it.over != null }.over)
    }

    @Test
    fun `an answer in flight when the connection goes is not known to have arrived`() {
        bridge.source = """{"file":{"path":"/tmp/a.html"}}"""
        val visit = visit()
        val page = visit.html()
        bridge.onReview = { _, _ -> bridge.drop() }
        assertTrue(runCatching { visit.request(page, submit) }.isFailure)
        assertEquals(VisitEnd.Unconfirmed, visit.until { it.over != null }.over)
    }

    @Test
    fun `an answer given to another session does not end this page`() {
        bridge.source = """{"file":{"path":"/tmp/a.html"}}"""
        val visit = visit()
        val page = visit.html()
        bridge.onReview = { _, _ -> bridge.reply("""{"ok":true}""") }
        visit.request(page, """{"cmd":"session.overlay.submit","target":"OTHER","args":{"value":"yes"}}""")
        bridge.say("""{"type":"present","kind":"page.close","body":{"page":"P"}}""")
        bridge.say("""{"type":"end","reason":"empty"}""")
        assertEquals(VisitEnd.Ended(ViewEnd.Empty), visit.until { it.over != null }.over)
    }

    @Test
    fun `one page answered does not hide that another one was given back`() {
        bridge.source = """{"file":{"path":"/tmp/a.html"}}"""
        val visit = visit()
        val page = visit.html()
        bridge.offer(1, page = "Q")
        visit.until { it.pages.size == 2 }
        bridge.onReview = { _, _ -> bridge.reply("""{"ok":true}"""); bridge.say("""{"type":"present","kind":"page.close","body":{"page":"P"}}""") }
        visit.request(page, submit)
        visit.until { it.pages.size == 1 }
        runBlocking(main) { visit.leave() }
        assertEquals(VisitEnd.Ended(ViewEnd.Returned), visit.until { it.over != null }.over)
    }

    @Test
    fun `a page closed here is closed on the Mac before the pane goes back`() {
        bridge.source = """{"url":{"_0":"https://example.com/"}}"""
        val visit = visit()
        val page = visit.html()
        assertNull("a link has no channel", page.client)
        runBlocking(main) { visit.dismiss(page.offered) }
        assertEquals(VisitEnd.Closed(answered = false), visit.until { it.over != null }.over)
        assertEquals(listOf("page.closed", "return"), bridge.heard.takeLast(2).map { it.optString("kind").ifEmpty { it.getString("type") } })
    }

    @Test
    fun `the Mac's reload and history reach the page, and are told as done`() {
        bridge.source = """{"file":{"path":"/tmp/a.html"}}"""
        val visit = visit()
        val asked = CopyOnWriteArrayList<String>()
        visit.onCommand = { _, action -> asked += action }
        visit.html()
        bridge.say("""{"type":"present","kind":"page.command","body":{"page":"P","seq":1,"action":"reloadCurrent"}}""")
        bridge.say("""{"type":"present","kind":"page.command","body":{"page":"P","seq":2,"action":"back"}}""")
        until { bridge.heard.any { it.optString("kind") == "page.state" && it.getJSONObject("body").getInt("appliedSeq") == 2 } }
        assertEquals(listOf("reloadCurrent", "back"), asked.toList())
    }

    @Test
    fun `leaving while it still connects gives the pane back`() {
        val held = CountDownLatch(1)
        val visit = visit { held.await(WAIT, TimeUnit.MILLISECONDS); bridge.connect() }
        runBlocking(main) { visit.leave() }
        held.countDown()
        visit.until { it.over != null }
        until { bridge.heard.any { it.optString("type") == "return" } }
    }

    @Test
    fun `a refusal is shown in the bridge's words, and no pairing is its own reason`() {
        bridge.refusal = "Pages are off on your Mac."
        assertEquals(VisitEnd.Refused("Pages are off on your Mac."), visit().until { it.over != null }.over)
        assertEquals(VisitEnd.Unreachable(WireFailure.NotPaired), visit { null }.until { it.over != null }.over)
    }

    /** The bridge with one review on the pane. It answers what the review's channel is asked. */
    private class FakeBridge : AutoCloseable {
        private val door = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        private var far: Socket? = null
        val heard = CopyOnWriteArrayList<JSONObject>()
        val requests = CopyOnWriteArrayList<String>()
        @Volatile var refusal: String? = null
        @Volatile var source = """{"review":{"id":"R","title":"plan","format":"document"}}"""
        @Volatile var onReview: (String, () -> Unit) -> Unit = { _, answer -> answer() }
        private var revision = 0
        private var refusing: (String) -> Unit = {}
        /** Answers the request [onReview] is looking at with agterm's own reply. */
        @Volatile var reply: (String) -> Unit = {}
            private set
        /** The answer to the request [onReview] is looking at: no, in agterm's words. */
        fun refuse(why: String) = refusing(why)

        fun connect(): BridgeConnection {
            val near = Socket(door.inetAddress, door.localPort)
            val mine = door.accept().also { far = it }
            Thread { runCatching { serve(mine) } }.start()
            return BridgeConnection.ofStreams(near.getInputStream(), near.getOutputStream())
        }

        fun say(line: String) = synchronized(this) {
            far!!.getOutputStream().run { write((line + "\n").toByteArray()); flush() }
        }

        fun offer(offer: Int, page: String = "P") = say("""{"type":"present","kind":"page.request","body":{"page":"$page","offer":$offer,"identity":"a.html","source":$source}}""")

        fun drop() { far?.close() }

        override fun close() { drop(); door.close() }

        private fun serve(socket: Socket) {
            val lines = socket.getInputStream().bufferedReader()
            lines.readLine()
            refusal?.let { return say(JSONObject().put("ok", false).put("error", it).toString()) }
            say("""{"ok":true}""")
            offer(1)
            for (line in lines.lineSequence()) {
                val m = JSONObject(line)
                heard += m
                when (m.getString("type")) {
                    "serve" -> frame(m.getString("page"), m.getInt("offer"), m.getJSONObject("body"))
                    "return" -> return say("""{"type":"end","reason":"returned"}""")
                }
            }
        }

        private fun frame(page: String, offer: Int, f: JSONObject) {
            val id = f.getInt("id")
            fun back(body: String) = say("""{"type":"serve","page":"$page","offer":$offer,"body":$body}""")
            if (f.getString("kind") == "resource") {
                val bytes = when (f.getString("path")) {
                    "state" -> """{"draft":{"notes":[],"replies":{},"revision":$revision},"fit":false,"lossy":false,"readable":true,"review":{"cards":[],"id":"R","kind":"document","path":"/tmp/plan.txt","title":"plan"},"unsaved":false,"wholeFits":false}"""
                    "pictures" -> """{"cards":{},"document":{}}"""
                    else -> "one\ntwo\nthree\n"
                }.toByteArray()
                back("""{"id":$id,"kind":"head","mimeType":"text/plain"}""")
                back("""{"id":$id,"kind":"chunk","data":"${Base64.getEncoder().encodeToString(bytes)}"}""")
                back("""{"id":$id,"kind":"end"}""")
                return
            }
            val request = if (f.getString("kind") == "bridge") f.getString("request") else String(Base64.getDecoder().decode(f.getString("data")))
            requests += request
            refusing = { why -> back(JSONObject().put("id", id).put("kind", "reply").put("response", """{"failed":{"_0":{"refused":{"_0":"$why"}}}}""").toString()) }
            reply = { text -> back(JSONObject().put("id", id).put("kind", "reply").put("response", text).toString()) }
            onReview(request) {
                if (request.startsWith("{\"edit\"")) revision++
                back(JSONObject().put("id", id).put("kind", "reply").put("response", """{"done":{"revision":$revision}}""").toString())
            }
        }
    }

    private companion object {
        const val WAIT = 10_000L
    }
}
