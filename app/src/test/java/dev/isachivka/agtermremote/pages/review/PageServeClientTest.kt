package dev.isachivka.agtermremote.pages.review

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** What this port changed in the client: it is handed frames and told of the end, instead of reading a stream. */
class PageServeClientTest {
    private val sent = LinkedBlockingQueue<String>()
    private val closings = AtomicInteger()
    private val client = PageServeClient({ sent += it }, { closings.incrementAndGet() })

    private fun fetch(path: String) = CompletableFuture.supplyAsync({ client.fetch(path) }, { Thread(it).start() })
    private fun next() = checkNotNull(sent.poll(5, TimeUnit.SECONDS)) { "nothing was sent" }
    private fun failure(of: CompletableFuture<*>) = assertThrows(ExecutionException::class.java) { of.get(5, TimeUnit.SECONDS) }.cause

    @Test fun aFileIsPutTogetherFromItsFrames() {
        val file = fetch("/a")
        assertEquals("""{"id":1,"kind":"resource","path":"/a"}""", next())
        client.receive("""{"id":1,"kind":"head","mimeType":"text/plain"}""")
        client.receive("""{"id":1,"kind":"chunk","data":"b25l"}""")
        client.receive("""{"id":1,"kind":"chunk","data":"dHdv"}""")
        client.receive("""{"id":1,"kind":"end"}""")
        val response = file.get(5, TimeUnit.SECONDS)
        assertEquals("text/plain", response.mimeType)
        assertEquals("onetwo", response.body.toString(Charsets.UTF_8))
    }

    @Test fun aLostChannelFailsEveryoneWhoWaits() {
        val files = List(PageServeClient.MAX_IN_FLIGHT + 1) { fetch("/$it") }
        repeat(PageServeClient.MAX_IN_FLIGHT) { next() }
        assertEquals(null, sent.poll(100, TimeUnit.MILLISECONDS)) // the ninth waits for its turn
        client.lost()
        files.forEach { assertTrue(failure(it) is PageServeClient.Lost) }
        assertThrows(PageServeClient.Lost::class.java) { client.fetch("/late") }
        client.close()
        assertEquals(1, closings.get())
        assertTrue(sent.isEmpty())
    }

    @Test fun aRefusalIsNotALossAndABrokenFrameIs() {
        val refused = fetch("/a")
        next()
        client.receive("""{"id":1,"kind":"failure","error":"no such file"}""")
        assertEquals(PageServeClient.Failed::class.java, failure(refused)!!.javaClass)
        val broken = fetch("/b")
        next()
        client.receive("not a frame")
        assertTrue(failure(broken) is PageServeClient.Lost)
        assertTrue(client.closed)
    }
}
