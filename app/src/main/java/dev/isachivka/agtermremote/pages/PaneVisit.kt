package dev.isachivka.agtermremote.pages

import dev.isachivka.agtermremote.agterm.BridgeConnection
import dev.isachivka.agtermremote.agterm.BridgeRefused
import dev.isachivka.agtermremote.agterm.Pane
import dev.isachivka.agtermremote.pages.review.PageServeClient
import dev.isachivka.agtermremote.pages.review.ReviewExit
import dev.isachivka.agtermremote.pages.review.ReviewReplica
import dev.isachivka.agtermremote.pages.review.WebLoad
import dev.isachivka.agtermremote.wire.WireException
import dev.isachivka.agtermremote.wire.WireFailure
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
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

/** A page on this phone. [review] is null for a page this build cannot draw. */
data class VisitPage(
    val offered: OfferedPage,
    val title: String,
    val review: ReviewReplica?,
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
    val state: StateFlow<VisitState> = _state.asStateFlow()

    /** Channels by page and offer, read by the reading thread. A page that went stays until its channel closes. */
    private val channels = ConcurrentHashMap<Pair<String, Int>, PageServeClient>()
    private val finishing = mutableSetOf<Job>()
    private var stream: PageStream? = null
    private var view: PaneView? = null
    private var leaving = false

    /** The reviews that went, by page. One offered again is open again, whatever became of it before. */
    private val gone = linkedMapOf<String, ReviewReplica>()

    /** What is told about pages, by one writer, so that two reports of a page arrive in the order they were made. */
    private val outgoing = Channel<PageStream.() -> Unit>(Channel.UNLIMITED)

    val job: Job = scope.launch {
        after?.join()
        val why = follow()
        // The connection is gone by now, so this only takes in what the screens still hold.
        channels.values.toList().forEach { it.lost() }
        val last = _state.value.pages.map { it.offered.id }
        takeDown()
        withTimeoutOrNull(SAVE_MS) { finishing.toList().joinAll() }
        val outcomes = gone.mapNotNull { (page, review) -> review.outcome?.let { page to it } }.toMap()
        val done = outcomes.values.lastOrNull()?.takeIf { last.all(outcomes::containsKey) }
        _state.value = VisitState(
            over = when {
                outcomes.values.any { !it.confirmed } -> VisitEnd.Unconfirmed
                done != null -> VisitEnd.Done(done.exit)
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
                val client = if (event.page.isReview) channel(event.page) else null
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
        remove(page.id)
        gone -= page.id
        val shown = VisitPage(page, page.title, client?.let { ReviewReplica(it, scope) })
        if (leaving) {
            shown.review?.let { finish(page.id, it) }
            return
        }
        _state.update { it.copy(pages = it.pages + shown) }
        // agterm wants to hear of a page at once, before it is drawn.
        report(shown)
    }

    /** The channel of a page still shown broke. Said so, agterm offers the page once more. */
    private fun broken(page: String, offer: Int) {
        val shown = _state.value.pages.firstOrNull { it.offered.id == page && it.offered.offer == offer } ?: return
        remove(page)
        tell { report(shown.offered, "page.closed", JSONObject().put("reason", "channel-lost")) }
    }

    private fun command(body: JSONObject) {
        val seq = body.optInt("seq")
        val shown = _state.value.pages.firstOrNull { it.offered.id == body.optString("page") } ?: return
        when (val action = body.optString("action")) {
            "follow", "search", "wrap", "expand", "changes", "files" -> tell {
                report(shown.offered, "page.result", JSONObject().put("seq", seq).put("ok", false).put("error", "a review on a phone has no text controls"))
            }
            "hide", "show" -> change(shown.offered) { it.copy(hidden = action == "hide", appliedSeq = maxOf(it.appliedSeq, seq)) }
            // A review has nothing to go back to or to reload, and it always fills the phone.
            else -> change(shown.offered) { it.copy(appliedSeq = maxOf(it.appliedSeq, seq)) }
        }
    }

    // ---- from the screen

    fun loaded(page: OfferedPage, load: WebLoad) = change(page) { it.copy(load = load) }

    fun show(page: OfferedPage) = change(page) { it.copy(hidden = false) }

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
        // Still connecting, or waiting for the visit before: [follow] sees the flag.
        val stream = stream ?: return
        scope.launch {
            takeDown()
            withTimeoutOrNull(SAVE_MS) { finishing.toList().joinAll() }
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
                .put("canGoBack", false)
                .put("canGoForward", false)
                .apply {
                    page.load.title?.let { put("title", it.take(MAX_TEXT)) }
                    page.load.error?.let { put("error", it.take(MAX_TEXT)) }
                },
        )
    }

    private fun tell(what: PageStream.() -> Unit) { outgoing.trySend(what) }

    private fun remove(page: String) {
        val shown = _state.value.pages.firstOrNull { it.offered.id == page } ?: return
        _state.update { s -> s.copy(pages = s.pages - shown) }
        shown.review?.let { finish(page, it) }
    }

    private fun takeDown() {
        val all = _state.value.pages
        _state.update { it.copy(pages = emptyList()) }
        all.forEach { p -> p.review?.let { finish(p.offered.id, it) } }
    }

    /** The review's channel lives until agterm confirms everything typed here. */
    private fun finish(page: String, review: ReviewReplica) {
        gone[page] = review
        val saving = scope.launch {
            review.finish()
            val s = _state.value
            // The bridge would wait a few seconds for another page before it says there is none.
            if (review.outcome?.confirmed == true && s.pages.isEmpty() && s.questions.isEmpty()) leave()
        }
        finishing += saving
        saving.invokeOnCompletion { finishing -= saving }
    }

    companion object {
        /** How long a page that is leaving may take to hand over what was typed. */
        const val SAVE_MS = 8_000L
        private const val FAREWELL_MS = 3_000L

        /** agterm's limit on a title and on an error. */
        private const val MAX_TEXT = 1024
    }
}

val OfferedPage.isReview: Boolean get() = body.optJSONObject("source")?.has("review") == true

private val OfferedPage.title: String
    get() = body.optJSONObject("source")?.optJSONObject("review")?.optString("title").orEmpty().ifEmpty { body.optString("identity") }
