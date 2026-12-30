// Adapted from agdroid (MIT, Copyright (c) 2026 Viktor Usachev). See THIRD_PARTY.md, entry "agdroid: the review core".
package dev.isachivka.agtermremote.pages.review

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** What is typed in a review reaches the origin and is never lost silently (iOS `ReviewChannelTests`). */
class ReviewReplicaTest {
    private val mac = FakeMac()
    private val executor = Executors.newSingleThreadExecutor()
    private val main = executor.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + main)
    private val origin = Origin()
    private val second = ReviewAnchor(lines = ReviewLines(2, 2))

    @After fun tearDown() { scope.cancel(); executor.shutdown(); mac.close() }

    /** The origin of the review: holds the notes and the revision, and answers an old edit with `stale`. */
    private inner class Origin {
        val id = "0E7C2B7A-3F0B-4B3B-9B57-000000000001"
        val notes = LinkedHashMap<String, String>()
        var revision = 0
        val requests = CopyOnWriteArrayList<String>()
        /** Answer an edit in a way of its own; null: as usual. */
        @Volatile var onEdit: ((String) -> String?)? = null
        @Volatile var onLater: () -> Unit = {}
        @Volatile var silent = false
        val texts: List<String> get() = synchronized(this) { notes.values.toList() }

        fun publish() = synchronized(this) {
            val list = notes.entries.joinToString(",") { """{"anchor":${it.key},"text":"${it.value}"}""" }
            mac.pageFiles["state"] = "" to """{"draft":{"notes":[$list],"replies":{},"revision":$revision},"fit":false,"lossy":false,"readable":true,"review":{"cards":[],"id":"$id","kind":"document","path":"\/tmp\/plan.txt","title":"plan"},"unsaved":false,"wholeFits":false}""".toByteArray()
        }

        /** An edit from the Mac itself: by a command or another screen. */
        fun change(anchor: String, text: String) { synchronized(this) { notes[anchor] = text; revision++ }; publish(); say("""{"refresh":{}}""") }

        fun say(push: String) = mac.pageSay!!("""{"data":"${Base64.getEncoder().encodeToString(push.toByteArray())}","id":0,"kind":"review.push"}""")

        fun answer(request: String): String? {
            requests += request
            if (silent) return null
            val (name, body) = Json.parseToJsonElement(request).jsonObject.entries.single()
            val at = (body as JsonObject)["revision"]?.jsonPrimitive?.content?.toInt()
            if (at != null && at != revision) return """{"failed":{"_0":{"stale":{"_0":$revision}}}}"""
            if (name == "later") onLater()
            if (name == "edit") {
                onEdit?.invoke(request)?.let { return it }
                val note = body.getValue("_0").jsonObject.getValue("note").jsonObject
                synchronized(this) { notes[note.getValue("_0").toString()] = (note.getValue("_1") as JsonPrimitive).content; revision++ }
                publish()
            }
            return done()
        }
        fun done(revision: Int = this.revision) = """{"done":{"revision":$revision}}"""
    }

    private fun open(): ReviewReplica = runBlocking(main) {
        origin.publish()
        mac.pageFiles["text"] = "" to "one\ntwo\nthree\n".toByteArray()
        mac.pageFiles["pictures"] = "" to """{"cards":{},"document":{}}""".toByteArray()
        mac.review = origin::answer
        ReviewReplica(mac.pageServe(), scope).also { it.load() }
    }

    private fun ReviewReplica.note(text: String, at: ReviewAnchor = second) = runBlocking(main) { apply(ReviewEdit.Note(at, text)) }
    private fun ReviewReplica.until(what: (ReviewView) -> Boolean) = runBlocking { withTimeout(5000) { view.first { it != null && what(it) }!! } }
    private fun until(what: () -> Boolean) { val end = System.nanoTime() + 5_000_000_000; while (!what()) { check(System.nanoTime() < end) { "not in time" }; Thread.sleep(5) } }

    @Test fun aChangeOnTheMacNeverDropsWhatIsBeingTyped() {
        val screen = open()
        synchronized(origin) { origin.notes["{}"] = "from a script"; origin.revision++ } // the Mac has not told the phone about it yet
        origin.publish()
        assertNull(screen.note("first", ReviewAnchor(lines = ReviewLines(1, 1)))) // the origin will return it as `stale`
        assertNull(screen.note("ty"))
        assertNull(screen.note("typed"))
        assertEquals("typed", screen.view.value!!.draft.note(second))
        val shown = screen.until { !it.saving }
        assertEquals(listOf("from a script", "first", "typed"), origin.texts)
        assertEquals("from a script", shown.draft.note(ReviewAnchor()))
        assertEquals("typed", shown.draft.note(second))
    }

    // the edit on the Mac was read before the answer to our own came: the old text lay over the new
    @Test fun aLateReceiptDoesNotCoverANewerChange() {
        val screen = open()
        origin.onEdit = {
            origin.revision++
            origin.change("""{"lines":{"first":2,"last":2}}""", "the Mac's")
            until { screen.view.value!!.draft.revision == 2 }
            origin.done(revision = 1)
        }
        screen.note("mine")
        assertEquals("the Mac's", screen.until { !it.saving }.draft.note(second))
    }

    @Test fun aFlushTakesTheOpenEditorAndHoldsInputUntilItsOwnResume() {
        val screen = open()
        screen.saveScreen = { screen.apply(ReviewEdit.Note(second, "half a sent")) }
        origin.say("""{"flush":{"_0":"F-1"}}""")
        until { origin.requests.any { "flushed" in it } }
        assertEquals("""{"flushed":{"_0":"F-1","_1":{"saved":{}}}}""", origin.requests.single { "flushed" in it })
        assertEquals(listOf("half a sent"), origin.texts)
        assertNotNull(screen.note("more"))
        origin.say("""{"resume":{"_0":"ANOTHER"}}""")
        origin.change("{}", "from a script")
        assertNotNull(screen.until { it.draft.notes.size == 2 }.pause)
        origin.say("""{"resume":{"_0":"F-1"}}""")
        screen.until { it.pause == null }
        assertNull(screen.note("more"))
    }

    @Test fun textCutOffByALostConnectionIsNeverCalledSaved() {
        val screen = open()
        origin.silent = true
        screen.note("cut off")
        until { origin.requests.any { "cut off" in it } }
        mac.pageServeDrop!!()
        assertEquals(ReviewView.Problem.MayBeLost, screen.until { it.problem != null }.problem)
        assertNotNull(runBlocking(main) { screen.submit() })
        assertNotNull(screen.note("one more key"))
        origin.silent = false
        val next = open()
        assertEquals(ReviewView.Problem.MayBeLost, next.view.value!!.problem)
        next.note("typed again")
        assertNull(next.until { !it.saving }.problem)
    }

    @Test fun lastWordsArriveAfterThePageIsGone() {
        val screen = open()
        screen.saveScreen = { screen.apply(ReviewEdit.Note(second, "last words")) }
        runBlocking(main) { withTimeout(5000) { screen.finish() } }
        assertEquals(listOf("last words"), origin.texts)
        assertEquals("""{"flushed":{"_1":{"saved":{}}}}""", origin.requests.last { "flushed" in it })
        assertFalse(origin.id in ReviewLosses.ids.value)
    }

    // the origin takes the page away before the phone reads its answer: what was typed would count as lost
    @Test fun aReviewPutOffTakesWhatWasTypedAlong() {
        val screen = open()
        val held = CountDownLatch(1)
        origin.onLater = { held.await(5, TimeUnit.SECONDS) }
        screen.saveScreen = { screen.apply(ReviewEdit.Note(second, "just typed")) }
        val exit = scope.async { screen.exit(ReviewExit.LATER) }
        until { origin.requests.any { "later" in it } }
        assertEquals(listOf("just typed"), origin.texts)
        val finish = scope.async { screen.finish() }
        held.countDown()
        runBlocking { withTimeout(5000) { assertNull(exit.await()); finish.await() } }
        assertFalse(origin.id in ReviewLosses.ids.value)
    }

    @Test fun submitSendsOnlyWhatThePersonHasSeen() {
        val screen = open()
        val held = CountDownLatch(1)
        origin.onEdit = { held.await(5, TimeUnit.SECONDS); null }
        screen.note("typed")
        val first = scope.async { screen.submit() }
        screen.until { it.pause != null }
        assertNotNull(screen.note("typed after Submit"))
        until { origin.requests.any { "typed" in it } }
        origin.change("{}", "from a script")
        screen.until { it.draft.notes.size == 2 && it.draft.revision == 1 }
        held.countDown()
        assertTrue(runBlocking { withTimeout(5000) { first.await() } } is ReviewFailure.Stale)
        assertTrue(origin.requests.none { "submit" in it })
        assertNull(runBlocking(main) { withTimeout(5000) { screen.submit() } })
        assertEquals("""{"submit":{"revision":${origin.revision}}}""", origin.requests.last { "submit" in it })
    }

    @Test fun aRefusedOrUnsavedEditIsSaid() {
        val screen = open()
        origin.onEdit = { """{"failed":{"_0":{"notSaved":{"_0":"disk full"}}}}""" }
        screen.note("kept in memory")
        assertEquals("kept in memory", screen.until { it.unsaved }.draft.note(second))
        origin.onEdit = { """{"failed":{"_0":{"refused":{"_0":"no such line"}}}}""" }
        origin.revision = 1
        screen.note("refused")
        assertEquals(ReviewView.Problem.Refused(ReviewFailure.Refused("no such line")), screen.until { it.problem != null }.problem)
        origin.say("""{"flush":{"_0":"F-1"}}""")
        until { origin.requests.any { "F-1" in it } }
        assertTrue(origin.requests.single { "F-1" in it }.contains("""{"refused":{"_0":"no such line"}}"""))
    }
}

/** The Mac's end of a page's channel. It answers files in order and each review request on a thread of its own. */
private class FakeMac : AutoCloseable {
    val pageFiles = ConcurrentHashMap<String, Pair<String, ByteArray>>()
    @Volatile var review: (String) -> String? = { null }
    @Volatile var pageSay: ((String) -> Unit)? = null
    @Volatile var pageServeDrop: (() -> Unit)? = null
    /** The one thread that reads the connection on the phone. */
    private val wire = Executors.newSingleThreadExecutor()

    fun pageServe(): PageServeClient {
        lateinit var client: PageServeClient
        fun write(frame: String) { runCatching { wire.execute { client.receive(frame) } } }
        client = PageServeClient({ line -> answer(line, ::write) }, {})
        pageSay = ::write
        pageServeDrop = { wire.execute { client.lost() } }
        return client
    }

    private fun answer(line: String, write: (String) -> Unit) {
        val request = Json.parseToJsonElement(line).jsonObject
        val id = request.getValue("id").jsonPrimitive.content.toInt()
        when (request.getValue("kind").jsonPrimitive.content) {
            "review" -> Thread {
                val data = Base64.getDecoder().decode(request.getValue("data").jsonPrimitive.content).toString(Charsets.UTF_8)
                review(data)?.let { r -> write(buildJsonObject { put("id", id); put("kind", "reply"); put("response", r) }.toString()) }
            }.start()
            "resource" -> {
                val file = pageFiles[request.getValue("path").jsonPrimitive.content]
                    ?: return write("""{"error":"file is outside the page's folder","id":$id,"kind":"failure"}""")
                write("""{"id":$id,"kind":"head","mimeType":"${file.first}"}""")
                write("""{"data":"${Base64.getEncoder().encodeToString(file.second)}","id":$id,"kind":"chunk"}""")
                write("""{"id":$id,"kind":"end"}""")
            }
        }
    }

    override fun close() { wire.shutdown() }
}
