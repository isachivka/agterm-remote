package dev.isachivka.agtermremote.pages

import dev.isachivka.agtermremote.agterm.BridgeConnection
import dev.isachivka.agtermremote.agterm.BridgeRefused
import dev.isachivka.agtermremote.agterm.Pane
import dev.isachivka.agtermremote.pages.review.PageServeClient
import dev.isachivka.agtermremote.pages.review.ReviewExit
import dev.isachivka.agtermremote.pages.review.ReviewReplica
import dev.isachivka.agtermremote.pages.review.WebLoad
import dev.isachivka.agtermremote.pages.web.PageSpec
import dev.isachivka.agtermremote.wire.WireException
import dev.isachivka.agtermremote.wire.WireFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** A page on this phone. */
data class VisitPage(
    val offered: OfferedPage,
    val title: String,
    /** The review, when the page is one. */
    val review: ReviewReplica? = null,
    /** What to draw, when it is not. */
    val spec: PageSpec? = null,
    /** The page's own channel. Null for a link, which the phone loads itself. */
    val client: PageServeClient? = null,
    val load: WebLoad = WebLoad("loading"),
    val hidden: Boolean = false,
    val appliedSeq: Int = 0,
)

/** How a visit ended, for the owner to read. */
sealed interface VisitEnd {
    /** The bridge ended it. */
    data class Ended(val why: ViewEnd) : VisitEnd

    /** The review was ended from this phone, and agterm confirmed it. */
    data class Done(val exit: ReviewExit) : VisitEnd

    /** The review was being ended from this phone when the connection went, so nobody here knows whether it was. */
    data object Unconfirmed : VisitEnd

    /** The page was ended by itself or from here. [answered]: what it sent reached the command on the Mac. */
    data class Closed(val answered: Boolean) : VisitEnd
    data class Unreachable(val failure: WireFailure) : VisitEnd

    /** The bridge would not hand the pane over, in its own words. */
    data class Refused(val reason: String) : VisitEnd
}

data class VisitState(
    /** The pages here, the newest last. */
    val pages: List<VisitPage> = emptyList(),
    val questions: List<Asked> = emptyList(),
    val over: VisitEnd? = null,
    /** Known at the end: text typed here last may not have reached the Mac. */
    val textMissing: Boolean = false,
    /** Known at the end: a review was being ended when its screen went, and it is still open. */
    val stillOpen: Boolean = false,
)

/**
 * This phone holding one pane of the Mac, from the owner's tap until the pane is back.
 *
 * It joins the bridge's stream to the reviews drawn here: a page offered gets a channel of its own, and a
 * page that goes keeps that channel until what was typed last has arrived. That is why it outlives the
 * screen: [leave] returns at once, and [job] ends when the pane is really back.
 *
 * Everything but the frames of a page's channel runs on the one thread of [scope].
 */
class PaneVisit(
    private val sessionId: String,
    private val pane: Pane,
    private val connect: () -> BridgeConnection?,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** The visit before this one. The bridge gives a pane to one view at a time. */
    after: Job? = null,
    /** What was typed into questions, by their ids. It outlives the screen, and a visit when the owner gives one for all. */
    val drafts: MutableMap<String, Draft> = mutableMapOf(),
) {
    private val _state = MutableStateFlow(VisitState())

    /** Every page agterm handed over during this visit, by id. */
    val seen: Set<String> get() = offeredIds
    private val offeredIds = mutableSetOf<String>()
    val state: StateFlow<VisitState> = _state.asStateFlow()

    /** A page is sending its answer, and giving the pane back now could lose it. */
    val answering: Boolean get() = ending.values.any { it }

    /** Channels by page and offer, read by the reading thread. A page that went stays until its channel closes. */
    private val channels = ConcurrentHashMap<Pair<String, Int>, PageServeClient>()
    private val finishing = mutableSetOf<Job>()
    private var stream: PageStream? = null
    private var view: PaneView? = null
    private var leaving = false

    /** The pages that were open when the owner left. */
    private var left: List<String>? = null

    /** The reviews that went, by page. One offered again is open again, whatever became of it before. */
    private val gone = linkedMapOf<String, ReviewReplica>()

    /** Pages asked to end from here, and whether with an answer. */
    private val ending = mutableMapOf<String, Boolean>()

    /** The same pages once they are gone, or once agterm said yes. */
    private val closed = linkedMapOf<String, Boolean>()

    /** Does what the Mac asked of a page that is not a review: `reloadCurrent`, `reloadOriginal`, `back` or `forward`. */
    var onCommand: (OfferedPage, String) -> Unit = { _, _ -> }

    /** What is told about pages, by one writer, so that two reports of a page arrive in the order they were made. */
    private val outgoing = Channel<PageStream.() -> Unit>(Channel.UNLIMITED)

    val job: Job = scope.launch {
        after?.join()
        val why = follow()
        // First of all: a channel that is lost takes its page off the screen at once.
        val last = left ?: _state.value.pages.map { it.offered.id }
        // The connection is gone by now, so this only takes in what the screens still hold.
        channels.values.toList().forEach { it.lost() }
        takeDown()
        withTimeoutOrNull(SAVE_MS) { finishing.toList().joinAll() }
        val outcomes = gone.mapNotNull { (page, review) -> review.outcome?.let { page to it } }.toMap()
        val done = outcomes.values.lastOrNull()?.takeIf { last.all(outcomes::containsKey) }
        val allClosed = closed.isNotEmpty() && last.all { it in closed || it in outcomes }
        _state.value = VisitState(
            over = when {
                outcomes.values.any { !it.confirmed } || ending.values.any { it } -> VisitEnd.Unconfirmed
                done != null -> VisitEnd.Done(done.exit)
                allClosed -> VisitEnd.Closed(answered = closed.values.any { it })
                else -> why
            },
            textMissing = gone.values.any { it.textMissing },
            stillOpen = gone.values.any { it.exitDropped && it.outcome == null },
        )
    }

    init {
        scope.launch { for (what in outgoing) withContext(io) { stream?.let { runCatching { it.what() } } } }
        job.invokeOnCompletion { outgoing.close() }
    }

    private suspend fun follow(): VisitEnd {
        if (leaving) return VisitEnd.Ended(ViewEnd.Returned)
        return try {
            val opened = withContext(io) {
                val connection = connect() ?: throw WireException(WireFailure.NotPaired)
                try {
                    connection.viewPages(sessionId, pane)
                } catch (e: Exception) {
                    connection.close()
                    throw e
                }
            }
            val pages = PaneView(opened, io, ::hear)
            stream = opened
            view = pages
            // The owner left while this was connecting.
            if (leaving) withContext(io) { runCatching { opened.giveBack() } }
            val questions = scope.launch { pages.state.collect { s -> _state.update { it.copy(questions = s.questions) } } }
            try {
                VisitEnd.Ended(pages.run())
            } finally {
                questions.cancel()
            }
        } catch (e: BridgeRefused) {
            VisitEnd.Refused(e.reason)
        } catch (e: WireException) {
            VisitEnd.Unreachable(e.failure)
        } catch (_: IOException) {
            VisitEnd.Unreachable(WireFailure.CannotReach)
        }
    }

    // ---- from the bridge

    /** On the reading thread, in order. A channel exists before its first frame is looked for. */
    private fun hear(event: PageEvent) {
        when (event) {
            is PageEvent.Offered -> {
                val client = if (event.page.isReview || PageSpec.of(event.page.body).usesChannel) channel(event.page) else null
                scope.launch { offered(event.page, client) }
            }
            is PageEvent.Served -> channels[event.page to event.offer]?.receive(event.body)
            is PageEvent.ChannelLost -> channels[event.page to event.offer]?.lost() ?: run { scope.launch { broken(event.page, event.offer) } }
            is PageEvent.Closed -> scope.launch { remove(event.page) }
            is PageEvent.Command -> scope.launch { command(event.body) }
            else -> Unit
        }
    }

    private fun channel(page: OfferedPage): PageServeClient {
        val key = page.id to page.offer
        val client = PageServeClient(
            send = { frame ->
                try {
                    (stream ?: throw IOException("closed")).serve(page, frame)
                } catch (e: WireException) {
                    throw IOException(e)
                }
            },
            onClosed = {
                channels.remove(key)
                scope.launch { broken(page.id, page.offer) }
            },
        )
        channels[key] = client
        return client
    }

    private fun offered(page: OfferedPage, client: PageServeClient?) {
        offeredIds += page.id
        remove(page.id)
        gone -= page.id
        closed -= page.id
        ending -= page.id
        val shown =
            if (page.isReview) VisitPage(page, page.title, review = client?.let { ReviewReplica(it, scope) }, client = client)
            else VisitPage(page, page.title, spec = PageSpec.of(page.body), client = client)
        if (leaving) {
            release(shown)
            return
        }
        _state.update { it.copy(pages = it.pages + shown) }
        // agterm wants to hear of a page at once, before it is drawn.
        report(shown)
    }

    /** The channel of a page still shown broke. Said so, agterm offers the page once more. */
    private fun broken(page: String, offer: Int) {
        // The page is being ended from here, and agterm ends its channel first. [request] looks again if that fails.
        if (page in ending || page in closed) return
        val shown = _state.value.pages.firstOrNull { it.offered.id == page && it.offered.offer == offer } ?: return
        remove(page)
        tell { report(shown.offered, "page.closed", JSONObject().put("reason", "channel-lost")) }
    }

    private fun command(body: JSONObject) {
        val seq = body.optInt("seq")
        val shown = _state.value.pages.firstOrNull { it.offered.id == body.optString("page") } ?: return
        when (val action = body.optString("action")) {
            "follow", "search", "wrap", "expand", "changes", "files" -> tell {
                report(shown.offered, "page.result", JSONObject().put("seq", seq).put("ok", false).put("error", "a page on a phone has no text controls"))
            }
            "hide", "show" -> change(shown.offered) { it.copy(hidden = action == "hide", appliedSeq = maxOf(it.appliedSeq, seq)) }
            // A review has nothing to go back to or to reload, and a page always fills the phone.
            else -> {
                if (shown.spec != null) onCommand(shown.offered, action)
                change(shown.offered) { it.copy(appliedSeq = maxOf(it.appliedSeq, seq)) }
            }
        }
    }

    // ---- from the screen

    fun loaded(page: OfferedPage, load: WebLoad) = change(page) { it.copy(load = load) }

    fun show(page: OfferedPage) = change(page) { it.copy(hidden = false) }

    /** Closes a page for good, on the Mac too. A command waiting for it hears that it was dismissed. */
    fun dismiss(page: OfferedPage) {
        // Before anything else: closing the last page also gives the pane back, and nothing can be said after that.
        tell { report(page, "page.closed") }
        ending[page.id] = false
        remove(page.id)
    }

    /**
     * One request of an HTML page to agterm, and agterm's reply. Blocks, and may be called from any thread.
     *
     * The page that sends its answer is closed by agterm, often before the reply is here. That is what tells an
     * answered page from one closed on the Mac.
     */
    fun request(page: VisitPage, request: String): String {
        val client = page.client ?: throw IOException("this page has no way to agterm")
        val asked = runCatching { JSONObject(request) }.getOrDefault(JSONObject())
        // One that names a target may be about another session.
        val named = asked.has("target") || asked.optJSONObject("args")?.let { a -> listOf("target", "targets", "window").any(a::has) } == true
        val answers = when (asked.optString("cmd").takeUnless { named }) {
            "session.overlay.submit" -> true
            "session.overlay.close" -> false
            else -> return client.bridge(request)
        }
        val id = page.offered.id
        scope.launch { ending[id] = answers }
        var done = false
        try {
            return client.bridge(request).also { done = JSONObject(it).optBoolean("ok") }
        } finally {
            val yes = done
            scope.launch {
                if (yes && ending.remove(id) != null) closed[id] = answers
                // The page's end may come after the reply, or before the reply that says so.
                if (yes || client.closed) delay(CLOSE_MS)
                if (!yes) ending -= id
                val here = _state.value.pages.any { it.offered.id == id && it.offered.offer == page.offered.offer }
                if (yes && here) closed -= id
                if (client.closed) broken(id, page.offered.offer)
            }
        }
    }

    /** One connection to the server of a page on the Mac's own loopback. Blocks, and may be called from any thread. */
    fun dial(page: VisitPage): PageSocket {
        val connection = connect() ?: throw WireException(WireFailure.NotPaired)
        try {
            return connection.connectPage(sessionId, pane, page.offered)
        } catch (e: Exception) {
            connection.close()
            throw e
        }
    }

    fun answer(question: Question, answer: Answer) {
        val view = view ?: return
        drafts -= question.id
        // A broken connection is reported by the reader, and the question goes with it.
        scope.launch { runCatching { view.answer(question, answer) } }
    }

    /**
     * Gives the pane back to the Mac. What was typed goes first, and the pane goes back even if that
     * does not arrive.
     */
    fun leave() {
        if (leaving) return
        leaving = true
        left = _state.value.pages.map { it.offered.id }
        // Still connecting, or waiting for the visit before: [follow] sees the flag.
        val stream = stream ?: return
        scope.launch {
            takeDown()
            withTimeoutOrNull(SAVE_MS) { finishing.toList().joinAll() }
            // The news that a page was closed here has to go before the pane does, or the page opens again on the Mac.
            val told = CompletableDeferred<Unit>()
            tell { told.complete(Unit) }
            withTimeoutOrNull(FAREWELL_MS) { told.await() }
            withContext(io) { runCatching { stream.giveBack() } }
            // The bridge says goodbye itself. One that does not is not waited for.
            withTimeoutOrNull(FAREWELL_MS) { job.join() } ?: stream.close()
        }
    }

    // ---- pages

    private fun change(page: OfferedPage, how: (VisitPage) -> VisitPage) {
        var changed: VisitPage? = null
        _state.update { s ->
            s.copy(pages = s.pages.map { p ->
                if (p.offered.id != page.id || p.offered.offer != page.offer) p else how(p).also { n -> changed = n.takeIf { it != p } }
            })
        }
        changed?.let(::report)
    }

    private fun report(page: VisitPage) = tell {
        report(
            page.offered, "page.state",
            JSONObject()
                .put("load", page.load.load)
                .put("hidden", page.hidden)
                .put("appliedSeq", page.appliedSeq)
                .put("canGoBack", page.load.canGoBack)
                .put("canGoForward", page.load.canGoForward)
                .apply {
                    page.load.title?.let { put("title", it.take(MAX_TEXT)) }
                    page.load.address?.let { put("address", it.take(MAX_ADDRESS)) }
                    page.load.error?.let { put("error", it.take(MAX_TEXT)) }
                },
        )
    }

    private fun tell(what: PageStream.() -> Unit) { outgoing.trySend(what) }

    private fun remove(page: String) {
        val shown = _state.value.pages.firstOrNull { it.offered.id == page } ?: return
        _state.update { s -> s.copy(pages = s.pages - shown) }
        ending.remove(page)?.let { closed[page] = it }
        release(shown)
        if (page in closed) leaveIfDone()
    }

    private fun release(shown: VisitPage) = shown.review?.let { finish(shown.offered.id, it) } ?: shown.client?.close()

    private fun takeDown() {
        val all = _state.value.pages
        _state.update { it.copy(pages = emptyList()) }
        all.forEach { release(it) }
    }

    /** The review's channel lives until agterm confirms everything typed here. */
    private fun finish(page: String, review: ReviewReplica) {
        gone[page] = review
        val saving = scope.launch {
            review.finish()
            if (review.outcome?.confirmed == true) leaveIfDone()
        }
        finishing += saving
        saving.invokeOnCompletion { finishing -= saving }
    }

    /** The bridge would wait a few seconds for another page before it says there is none. */
    private fun leaveIfDone() {
        val s = _state.value
        if (s.pages.isEmpty() && s.questions.isEmpty()) leave()
    }

    companion object {
        /** How long a page that is leaving may take to hand over what was typed. */
        const val SAVE_MS = 8_000L
        private const val FAREWELL_MS = 3_000L

        /** How long the news that a page is over may come after its channel. */
        private const val CLOSE_MS = 2_000L

        /** agterm's limit on a title and on an error. */
        private const val MAX_TEXT = 1024
        private const val MAX_ADDRESS = 8192
    }
}

val OfferedPage.isReview: Boolean get() = body.optJSONObject("source")?.has("review") == true

private val OfferedPage.title: String
    get() = body.optJSONObject("source")?.optJSONObject("review")?.optString("title").orEmpty()
        .ifEmpty { body.optString("identity").let { if (it.startsWith("/")) it.substringAfterLast('/') else it } }
