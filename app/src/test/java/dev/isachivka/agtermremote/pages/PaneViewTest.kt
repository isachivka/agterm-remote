package dev.isachivka.agtermremote.pages

import dev.isachivka.agtermremote.agterm.BridgeConnection
import dev.isachivka.agtermremote.agterm.BridgeRefused
import dev.isachivka.agtermremote.agterm.Pane
import dev.isachivka.agtermremote.wire.WireException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.PipedInputStream
import java.io.PipedOutputStream

/** A pane's pages over a pair of pipes, with the test in the bridge's place. */
class PaneViewTest {

    private val toPhone = PipedOutputStream()
    private val fromPhone = PipedInputStream(1 shl 16)
    private val connection = BridgeConnection.ofStreams(PipedInputStream(toPhone, 1 shl 16), PipedOutputStream(fromPhone))
    private val heard: BufferedReader = fromPhone.bufferedReader()

    private fun say(line: String) {
        toPhone.write((line + "\n").toByteArray())
        toPhone.flush()
    }

    private fun hear() = JSONObject(heard.readLine())

    private fun open(): PageStream {
        say("""{"ok":true}""")
        return connection.viewPages("SESSION-1", Pane.Right)
    }

    private val ask = """{"type":"present","kind":"ask.request","body":{"id":"Q","owner":4,"offer":8,"title":"Go?",
        "buttons":[{"id":"yes","label":"Yes"},{"id":"no"}],"defaultID":"yes","cancelID":"no","remaining":90.5,
        "choices":{"choices":[{"id":"0","label":"A"},{"id":"1","label":"B","subtitle":"b"}],"multiple":true,"checked":["1"]}}}"""
        .replace("\n", "")

    @Test
    fun `the pane and what this build can draw are named in the request`() {
        open()
        val sent = hear()
        assertEquals("page.view", sent.getString("verb"))
        assertEquals("SESSION-1", sent.getString("session"))
        assertEquals("right", sent.getString("pane"))
        assertEquals(PageStream.KINDS.size, sent.getJSONArray("kinds").length())
    }

    @Test
    fun `a bridge that does not carry pages is a refusal and not a broken connection`() {
        say("""{"ok":false,"error":"unknown verb"}""")
        assertThrows(BridgeRefused::class.java) { connection.viewPages("SESSION-1", Pane.Left) }
    }

    @Test
    fun `a question is shown, answered and taken down by agterm`() = runBlocking<Unit> {
        val view = PaneView(open())
        hear()
        val end = async { view.run() }
        say(ask)
        val asked = withTimeout(WAIT) { view.state.first { it.questions.isNotEmpty() } }.questions.single()
        assertEquals("no", asked.question.buttons[1].label)
        assertEquals("b", asked.question.choices!!.items[1].subtitle)
        assertFalse(asked.sent)

        view.answer(asked.question, asked.question.answer("yes", Draft.of(asked.question))!!)
        val sent = hear()
        assertEquals("ask", sent.getString("type"))
        assertEquals("""["1"]""", sent.getJSONObject("body").getJSONArray("selected").toString())
        assertEquals("yes", sent.getJSONObject("body").getString("button"))
        assertTrue("still shown until agterm takes it", view.state.value.questions.single().sent)

        say("""{"type":"present","kind":"ask.dismiss","body":{"id":"Q","owner":4,"offer":8}}""")
        withTimeout(WAIT) { view.state.first { it.questions.isEmpty() } }
        say("""{"type":"end","reason":"taken"}""")
        assertEquals(ViewEnd.Taken, withTimeout(WAIT) { end.await() })
    }

    @Test
    fun `a dismissal names no button`() {
        val stream = open()
        hear()
        say(ask)
        val question = (stream.next() as PageEvent.Asked).question
        stream.answer(question, question.answer("no", Draft.of(question))!!)
        assertFalse(hear().getJSONObject("body").has("button"))
    }

    @Test
    fun `a page offered again replaces itself, and what is sent names the offer in force`() = runBlocking<Unit> {
        val stream = open()
        val served = mutableListOf<PageEvent>()
        val view = PaneView(stream, onPage = { served += it })
        hear()
        val end = async { view.run() }
        for (offer in 3..4) {
            say("""{"type":"present","kind":"page.request","body":{"page":"P","offer":$offer,"source":{"review":{}}}}""")
        }
        val page = withTimeout(WAIT) { view.state.first { it.pages.singleOrNull()?.offer == 4 } }.pages.single()
        stream.serve(page, JSONObject().put("id", 1).put("kind", "resource").put("path", "state"))
        val sent = hear()
        assertEquals(4, sent.getInt("offer"))
        assertEquals("state", sent.getJSONObject("body").getString("path"))
        say("""{"type":"serve","page":"P","offer":4,"body":{"id":1,"kind":"end"}}""")
        say("""{"type":"something newer"}""")
        say("""{"type":"end","reason":"a newer reason"}""")
        assertEquals(ViewEnd.Other, withTimeout(WAIT) { end.await() })
        assertTrue(served.any { it is PageEvent.Served })
        assertTrue("an ended view shows nothing", view.state.value.pages.isEmpty())
    }

    @Test
    fun `leaving the screen stops a read that is waiting`() = runBlocking<Unit> {
        val view = PaneView(open())
        val job = launch { view.run() }
        say(ask)
        withTimeout(WAIT) { view.state.first { it.questions.isNotEmpty() } }
        withTimeout(WAIT) { job.cancelAndJoin() }
        assertTrue(view.state.value.questions.isEmpty())
    }

    @Test
    fun `a connection that ends without a word is a failure and not an end`() {
        val view = PaneView(open())
        toPhone.close()
        assertThrows(WireException::class.java) { runBlocking { view.run() } }
    }

    private companion object {
        const val WAIT = 5_000L
    }
}
