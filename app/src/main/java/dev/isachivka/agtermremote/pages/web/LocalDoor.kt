package dev.isachivka.agtermremote.pages.web

import dev.isachivka.agtermremote.pages.PageSocket
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * A port on this phone's loopback, behind which a page served on the Mac's own loopback answers.
 *
 * Any app on the phone can reach the port, and what is behind it asks for no password, so every request must carry a
 * cookie that only this page's WebView was given. Requests are therefore read one by one: the cookie is looked for in
 * each and taken out of it before a byte goes to the Mac. Answers go back as they are.
 */
class LocalDoor(
    /** The page's address on the Mac. */
    private val address: String,
    /** A connection to the page's server. Blocks. */
    private val dial: () -> PageSocket,
) : Closeable {

    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val open = ConcurrentHashMap.newKeySet<Closeable>()
    private val name = PREFIX + random(4)
    private val value = random(32)
    private val onMac = address.substring(0, address.pathAt())
    private val here = "http://127.0.0.1:${server.localPort}"

    val port: Int get() = server.localPort

    /** What the WebView loads. */
    val url: String = here + address.substring(address.pathAt()).let { if (it.startsWith("/")) it else "/$it" }

    /** For the WebView's cookie store, and for nobody else. */
    val cookie = "$name=$value; Path=/; HttpOnly; SameSite=Strict"

    /** Takes [cookie] out of the store again. */
    val noCookie = "$name=; Path=/; Max-Age=0"

    /** Why the Mac could not be reached, when it last could not. */
    @Volatile var trouble: Exception? = null
        private set

    init {
        thread(name = "page-door", isDaemon = true) {
            while (true) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                if (open.size >= MAX_OPEN || !keep(socket)) {
                    socket.close()
                    continue
                }
                thread(name = "page-request", isDaemon = true) {
                    try { serve(socket) } catch (_: IOException) { } finally { drop(socket) }
                }
            }
        }
    }

    /** The address as the Mac knows it, for the owner and for agterm. One that is not behind this door stays. */
    fun onMac(url: String): String = if (url == here || url.startsWith("$here/")) onMac + url.removePrefix(here) else url

    override fun close() {
        server.close()
        // not toList(): it fails when the last connection goes by itself meanwhile
        for (what in open) drop(what)
    }

    private fun keep(what: Closeable): Boolean {
        open += what
        // closed in between: nobody else would end this one
        if (server.isClosed) drop(what)
        return !server.isClosed
    }

    private fun drop(what: Closeable) {
        if (open.remove(what)) runCatching { what.close() }
    }

    private fun serve(socket: Socket) {
        // for a caller that says nothing at all; a WebView's own idle connection is opened again when it is needed
        socket.soTimeout = QUIET_MS
        val input = BufferedInputStream(socket.getInputStream())
        var mac: PageSocket? = null
        try {
            while (true) {
                val request = try {
                    next(input) ?: return
                } catch (e: Refusal) {
                    // an answer written now could land inside one of the Mac's
                    if (mac == null) socket.refuse(e.status, e.message.orEmpty())
                    return
                }
                val to = mac ?: try {
                    dial().also { trouble = null }
                } catch (e: Exception) {
                    trouble = e
                    return socket.refuse("502 Bad Gateway", "the Mac cannot be reached")
                }.also { far ->
                    mac = far
                    if (!keep(far)) return
                    socket.soTimeout = 0
                    thread(name = "page-answer", isDaemon = true) {
                        try { far.input.copyTo(socket.getOutputStream()) } catch (_: Exception) { } finally { drop(socket) }
                    }
                }
                request.send(input, to)
            }
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            // the connection under [PageSocket] has words of its own for being gone
            throw IOException(e)
        } finally {
            mac?.let(::drop)
        }
    }

    private fun Socket.refuse(status: String, why: String) {
        val body = why.toByteArray()
        getOutputStream().write(("HTTP/1.1 $status\r\nContent-Type: text/plain\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray() + body)
        shutdownOutput()
        // closing with something unread would take the answer away from the caller
        soTimeout = LINGER_MS
        val rest = ByteArray(8_192)
        var left = MAX_HEAD
        while (left > 0) left -= getInputStream().read(rest).takeIf { it > 0 } ?: break
    }

    private class Refusal(val status: String, why: String) : Exception(why)

    /** One request: its head without the cookie, and how much of the body follows. */
    private class Request(private val head: ByteArray, private val length: Long) {

        fun send(input: InputStream, to: PageSocket) {
            to.output.write(head)
            val piece = ByteArray(16_384)
            var left = length
            while (left > 0) {
                val n = input.read(piece, 0, minOf(left, piece.size.toLong()).toInt())
                if (n < 0) throw EOFException()
                to.output.write(piece, 0, n)
                left -= n
            }
            to.output.flush()
        }
    }

    /** The next request, or null when the caller is done. Throws [Refusal] for one that must not go on. */
    private fun next(input: InputStream): Request? {
        val lines = head(input)?.split("\r\n") ?: return null
        // anything the Mac's server could read otherwise than this does would let a second request by unasked
        if (lines.any { l -> l.any { it == '\n' || it == '\r' || it == '\u0000' } } || !START.matches(lines[0])) throw bad()
        val fields = lines.drop(1).map { FIELD.matchEntire(it)?.destructured ?: throw bad() }.map { (key, text) -> key.lowercase() to text.trim(' ', '\t') }
        val cookies = fields.filter { it.first == "cookie" }.flatMap { it.second.split(';') }.map { it.trim(' ') }.filter { it.isNotEmpty() }
        if (cookies.none(::opens)) throw Refusal("403 Forbidden", "this page is open in agterm remote only")
        if (fields.any { it.first == "transfer-encoding" }) throw Refusal("411 Length Required", "a body needs its length")
        if (fields.any { it.first == "upgrade" }) throw Refusal("501 Not Implemented", "WebSocket is not carried")
        val lengths = fields.filter { it.first == "content-length" }.map { it.second }
        if (lengths.size > 1 || lengths.any { !LENGTH.matches(it) }) throw bad()
        val kept = cookies.filterNot { it.startsWith(PREFIX) }
        val out = lines.filterIndexed { i, _ -> i == 0 || fields[i - 1].first != "cookie" } +
            listOfNotNull(kept.joinToString("; ").takeIf { it.isNotEmpty() }?.let { "Cookie: $it" })
        return Request((out.joinToString("\r\n") + "\r\n\r\n").toByteArray(Charsets.ISO_8859_1), lengths.firstOrNull()?.toLong() ?: 0)
    }

    private fun opens(cookie: String) = MessageDigest.isEqual(cookie.toByteArray(), "$name=$value".toByteArray())

    /** Up to the empty line, without it. */
    private fun head(input: InputStream): String? {
        val read = StringBuilder()
        while (!read.endsWith("\r\n\r\n")) {
            val byte = input.read()
            if (byte < 0) return null
            read.append(byte.toChar())
            if (read.length > MAX_HEAD) throw Refusal("431 Request Header Fields Too Large", "the request's head is too long")
        }
        return read.dropLast(4).toString()
    }

    private companion object {
        const val PREFIX = "agterm-door-"
        const val MAX_HEAD = 65_536
        const val MAX_OPEN = 64
        const val QUIET_MS = 30_000
        const val LINGER_MS = 1_000
        val START = Regex("[A-Z]+ /\\S* HTTP/1\\.[01]")
        val FIELD = Regex("([!#$%&'*+.^_`|~0-9A-Za-z-]+):(.*)", RegexOption.DOT_MATCHES_ALL)
        val LENGTH = Regex("\\d{1,18}")

        fun bad() = Refusal("400 Bad Request", "the request cannot be read")
        fun random(bytes: Int) = ByteArray(bytes).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        fun String.pathAt() = indexOfAny(charArrayOf('/', '?', '#'), indexOf("://") + 3).let { if (it < 0) length else it }
    }
}
