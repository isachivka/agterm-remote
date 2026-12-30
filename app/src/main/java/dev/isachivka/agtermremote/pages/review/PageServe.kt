// Adapted from agdroid (MIT, Copyright (c) 2026 Viktor Usachev). See THIRD_PARTY.md, entry "agdroid: the review core".
package dev.isachivka.agtermremote.pages.review

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The client of the `page-serve` channel: [fetch] asks for a file by its absolute path on the Mac and waits for the whole answer.
 * At most 8 requests are in flight, the same as on the Mac: the rest wait for their turn instead of being refused.
 *
 * It owns no stream: [send] takes one frame as a line of JSON without the line break, from any thread, and throws an
 * IOException when it cannot; whoever reads the connection calls [receive] and [lost]. [onClosed] is called once.
 */
class PageServeClient(private val send: (String) -> Unit, private val onClosed: () -> Unit) : AutoCloseable {
    class Response(val mimeType: String, val body: ByteArray)
    open class Failed(message: String) : IOException(message)
    /** There was no answer: the channel broke or the Mac was silent, unlike a refusal by the Mac. */
    class Lost(message: String) : Failed(message)

    private class Pending(val limit: Int) {
        val done = CountDownLatch(1)
        var mime = "application/octet-stream"
        val body = ByteArrayOutputStream()
        var error: String? = null
        var lost = false
        var over = false
        var reply: String? = null
    }

    /** The request is longer than a line of the channel: it cannot be sent to the Mac. */
    class TooLong : Failed("the request is too long")

    /** What the origin says about the review on this page; called on the reading thread, in order. */
    @Volatile var onReviewPush: ((ReviewPush) -> Unit)? = null

    private val nextId = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, Pending>()
    private val inFlight = Semaphore(MAX_IN_FLIGHT)
    // on the Mac, bridge has 8 places of its own: a request that waits for a person there does not hold up loading files
    private val bridges = Semaphore(MAX_IN_FLIGHT)
    private val told = AtomicBoolean()
    @Volatile var closed = false
        private set

    /** One frame from the Mac. Call it from one thread, in order; a broken frame ends the channel. */
    fun receive(frame: String) {
        if (closed) return
        try {
            if (frame.length > PageServeFrame.MAX_LINE) return lost()
            val f = PageServeFrame.parse(frame) ?: return lost()
            if (f is PageServeFrame.Review) { onReviewPush?.invoke(f.push); return }
            val p = pending[f.id] ?: return
            when (f) {
                is PageServeFrame.Head -> p.mime = f.mimeType
                is PageServeFrame.Chunk ->
                    if (p.body.size() + f.data.size > p.limit) { p.over = true; p.error = "file is over ${p.limit shr 20} MB"; finish(f.id) }
                    else p.body.write(f.data)
                is PageServeFrame.End -> finish(f.id)
                is PageServeFrame.Failure -> { p.error = f.error; finish(f.id) }
                is PageServeFrame.Reply -> { p.reply = f.response; finish(f.id) }
                is PageServeFrame.Review, is PageServeFrame.Other -> {}
            }
        } catch (_: Exception) {
            lost()
        }
    }

    /** The channel is gone: everything still waiting for an answer fails as [Lost]. */
    fun lost() {
        closed = true
        pending.keys.toList().forEach { id -> pending[id]?.let { it.lost = true; it.error = "channel closed" }; finish(id) }
        if (told.compareAndSet(false, true)) onClosed()
    }

    private fun finish(id: Int) { pending.remove(id)?.done?.countDown() }

    /** A file from the Mac; [Failed]: the Mac refused (outside the page's folder, no such file) or the channel broke. */
    fun fetch(path: String, timeoutMs: Long = 30_000, limit: Int = MAX_FILE_BYTES): Response {
        val p = request(timeoutMs, limit = limit) { id -> PageServeFrame.resource(id, path) }
        return Response(p.mime, p.body.toByteArray())
    }

    /**
     * A page's request to the Mac (`bridge`): the Mac's answer as a JSON string; [Failed]: the Mac refused (`failure`) or the channel broke.
     * The answer may wait for a person at the Mac (`ask.open`), so the timeout is long; bridge has no cancel.
     */
    fun bridge(request: String, timeoutMs: Long = BRIDGE_TIMEOUT_MS): String =
        request(timeoutMs, bridges, cancel = false) { id -> PageServeFrame.bridge(id, request) }.reply ?: throw Failed("no reply")

    /** A request to the review (`ReviewRequest`); the answer is a `ReviewReceipt`. [Failed]: a refusal, [Lost]: there was no answer. */
    fun review(request: String, timeoutMs: Long = 30_000): String =
        request(timeoutMs, bridges, cancel = false) { id -> PageServeFrame.review(id, request) }.reply ?: throw Failed("no reply")

    private fun request(timeoutMs: Long, slots: Semaphore = inFlight, cancel: Boolean = true, limit: Int = MAX_FILE_BYTES, frame: (Int) -> String): Pending {
        if (closed) throw Lost("channel closed")
        if (!slots.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS)) throw Failed("timeout")
        try {
            val id = nextId.getAndIncrement()
            val p = Pending(limit)
            val line = frame(id)
            if (line.length >= PageServeFrame.MAX_LINE) throw TooLong()
            pending[id] = p
            // [send] may outlive the channel, so a request that raced with [lost] would wait out its whole timeout
            if (closed) { pending.remove(id); throw Lost("channel closed") }
            send(line)
            if (!p.done.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                pending.remove(id)
                if (cancel) runCatching { send(PageServeFrame.cancel(id)) }
                throw Lost("timeout")
            }
            if (p.over && cancel) runCatching { send(PageServeFrame.cancel(id)) }
            p.error?.let { throw if (p.lost) Lost(it) else Failed(it) }
            return p
        } finally { slots.release() }
    }

    override fun close() = lost()

    companion object {
        const val MAX_IN_FLIGHT = 8
        /** The same as the Mac's limit for images and PDF; files of an HTML page have none there, and the answer is held in memory whole. */
        const val MAX_FILE_BYTES = 64 shl 20
        const val BRIDGE_TIMEOUT_MS = 15 * 60_000L
    }
}
