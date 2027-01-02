package dev.isachivka.agtermremote.pages.web

import dev.isachivka.agtermremote.pages.PageSocket
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** The port on the phone, asked by its own WebView and by anybody else. The Mac is a server that keeps what reached it. */
class LocalDoorTest {

    private val loopback = InetAddress.getByName("127.0.0.1")
    private val reached = CopyOnWriteArrayList<String>()
    private val dialled = AtomicInteger()
    private val mac = ServerSocket(0, 50, loopback).also { server ->
        thread(isDaemon = true) {
            while (true) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { runCatching { socket.use(::answer) } }
            }
        }
    }
    private var dial: () -> PageSocket = {
        dialled.incrementAndGet()
        val socket = Socket(loopback, mac.localPort)
        object : PageSocket {
            override val input = socket.getInputStream()
            override val output = socket.getOutputStream()
            override fun close() = socket.close()
        }
    }
    private val door = LocalDoor("http://localhost:7420/board?x=1#top") { dial() }
    private val cookie = door.cookie.substringBefore(';')

    @After fun tearDown() {
        door.close()
        mac.close()
    }

    /** One answer for each request, and for /events two that come apart. */
    private fun answer(socket: Socket) {
        val input = socket.getInputStream()
        while (true) {
            val head = head(input) ?: return
            val length = Regex("(?i)content-length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
            reached += head + String(input.readNBytes(length))
            val out = socket.getOutputStream()
            if (head.startsWith("GET /events ")) {
                out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n\r\ndata: one\n\n".toByteArray())
                Thread.sleep(300)
                out.write("data: two\n\n".toByteArray())
                return
            }
            out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok".toByteArray())
        }
    }

    private fun head(input: InputStream): String? {
        val read = StringBuilder()
        while (!read.endsWith("\r\n\r\n")) read.append(input.read().takeIf { it >= 0 }?.toChar() ?: return null)
        return read.toString()
    }

    private fun asked(what: Socket.() -> Unit) = Socket(loopback, door.port).use { it.soTimeout = 5_000; it.what() }
    private fun Socket.say(text: String) = getOutputStream().write(text.toByteArray())
    private fun Socket.status() = head(getInputStream())?.substringAfter(' ')?.substringBefore(' ')
    private fun Socket.ok() { assertEquals("200", status()); assertEquals("ok", String(getInputStream().readNBytes(2))) }
    private fun Socket.ended() = assertEquals(-1, runCatching { getInputStream().readAllBytes(); -1 }.getOrDefault(-1))
    private fun get(path: String = "/", cookies: String? = cookie) =
        "GET $path HTTP/1.1\r\nHost: 127.0.0.1:${door.port}\r\n" + (cookies?.let { "Cookie: $it\r\n" }.orEmpty()) + "\r\n"

    private fun refused(status: String, request: String) {
        asked { say(request); assertEquals(status, status()) }
        assertEquals("nothing of it reached the Mac", 0, dialled.get())
    }

    @Test
    fun `the page keeps its path and is looked for on this phone alone`() {
        assertEquals("http://127.0.0.1:${door.port}/board?x=1#top", door.url)
        assertEquals("http://localhost:7420/a?b=c#d", door.onMac("http://127.0.0.1:${door.port}/a?b=c#d"))
        assertEquals("http://localhost:7420/", LocalDoor("http://localhost:7420") { dial() }.use { it.onMac(it.url) })
        assertEquals("another address is left alone", "https://a.example/", door.onMac("https://a.example/"))
        assertTrue(door.cookie.contains("; HttpOnly") && door.cookie.contains("; SameSite=Strict"))
    }

    @Test
    fun `nobody gets in without this opening's cookie`() {
        refused("403", get(cookies = null))
        refused("403", get(cookies = "a=b"))
        refused("403", get(cookies = cookie.dropLast(1)))
        refused("403", get(cookies = "x$cookie"))
        LocalDoor("http://127.0.0.1:1/") { dial() }.use { refused("403", get(cookies = it.cookie.substringBefore(';'))) }
    }

    @Test
    fun `every request of a connection is asked for it`() = asked {
        say(get("/first")); ok()
        say(get("/second", cookies = null)); ended()
        assertEquals(listOf("/first"), reached.map { it.split(' ')[1] })
    }

    @Test
    fun `the cookie stays on the phone, and the page's own ones and its words go on`() = asked {
        say(get("/get", cookies = "a=1; $cookie; b=2")); ok()
        val body = "{\"cookie\":\"$cookie\"}"
        say("POST /post HTTP/1.1\r\nHost: h\r\ncookie: $cookie\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\n\r\n$body"); ok()
        say(get("/other", cookies = "agterm-door-1=old; $cookie; c=3")); ok()
        assertTrue(reached[0], "Cookie: a=1; b=2\r\n" in reached[0] && cookie !in reached[0])
        assertEquals("POST /post HTTP/1.1\r\nHost: h\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\n\r\n$body", reached[1])
        assertTrue(reached[2], "Cookie: c=3\r\n" in reached[2])
        assertEquals("one connection of the page is one to the Mac", 1, dialled.get())
    }

    /** In UTF-8 they end in bytes that a line reader and a trimmer of Latin-1 take for a line's end and a space. */
    @Test
    fun `the page's own cookies may be in any letters`() = asked {
        val letters = "\u0445\u0420"
        say(get(cookies = "a=$letters; $cookie")); ok()
        assertTrue(reached[0], "Cookie: a=${String(letters.toByteArray(), Charsets.ISO_8859_1)}\r\n" in reached[0])
    }

    @Test
    fun `events arrive as the Mac sends them`() = asked {
        say(get("/events"))
        assertEquals("200", status())
        assertEquals("data: one\n\n", String(getInputStream().readNBytes(11)))
        assertEquals("data: two\n\n", String(getInputStream().readNBytes(11)))
        ended()
    }

    @Test
    fun `a request whose end cannot be known is refused`() {
        val start = "POST / HTTP/1.1\r\nHost: h\r\nCookie: $cookie\r\n"
        refused("411", start + "Transfer-Encoding: chunked\r\n\r\n0\r\n\r\n")
        refused("400", start + "Content-Length: 1\r\nContent-Length: 2\r\n\r\nab")
        refused("400", start + "Content-Length: -1\r\n\r\n")
        refused("400", start + "Content-Length: 1\r\n folded: 2\r\n\r\na")
        refused("400", start + "a: b\nTransfer-Encoding: chunked\r\n\r\n")
        refused("501", start + "Upgrade: websocket\r\n\r\n")
        refused("431", start + "A: " + "a".repeat(70_000) + "\r\n\r\n")
    }

    @Test
    fun `a Mac that cannot be reached is an answer and not silence`() {
        dial = { throw IOException("nothing answers there") }
        asked { say(get()); assertEquals("502", status()) }
        assertEquals("nothing answers there", door.trouble?.message)
    }

    /** The WebView lets go of its connections as the page closes, so the last one may go at the very moment of [LocalDoor.close]. */
    @Test
    fun `closing while the last connection leaves is no trouble`() {
        repeat(300) { turn ->
            val door = LocalDoor("http://localhost:7420/") { dial() }
            val caller = Socket(loopback, door.port)
            // the door has taken it in once it answers
            caller.getOutputStream().write("x\r\n\r\n".toByteArray())
            caller.getInputStream().read()
            val leaving = thread { caller.close() }
            repeat(turn % 200) { Thread.onSpinWait() }
            door.close()
            leaving.join()
        }
    }

    @Test
    fun `closing ends what is open and takes the port away`() = asked {
        say(get("/before")); ok()
        door.close()
        ended()
        // Linux lets a caller in for a moment more, until the thread that waited in accept() is out of it.
        val deadline = System.nanoTime() + 5_000_000_000
        fun listens() = runCatching { Socket(loopback, door.port).close() }.isSuccess
        // with a pause: without one this machine's ports run out, and that looks like a closed door
        while (listens() && System.nanoTime() < deadline) Thread.sleep(20)
        assertFalse("somebody still listens", listens())
    }
}
