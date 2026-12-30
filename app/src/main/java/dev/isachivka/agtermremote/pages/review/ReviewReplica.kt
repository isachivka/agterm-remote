// Adapted from agdroid (MIT, Copyright (c) 2026 Viktor Usachev). See THIRD_PARTY.md, entry "agdroid: the review core".
package dev.isachivka.agtermremote.pages.review

import dev.isachivka.agtermremote.pages.review.ReviewFailure.Why
import dev.isachivka.agtermremote.pages.review.ReviewView.Pause
import dev.isachivka.agtermremote.pages.review.ReviewView.Problem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/** Reviews whose last text typed here may not have arrived: their next screen will say so. */
object ReviewLosses {
    private val _ids = MutableStateFlow<List<String>>(emptyList())
    val ids: StateFlow<List<String>> = _ids
    fun note(id: String) = _ids.update { if (id in it) it else it.takeLast(31) + id }
    fun clear(id: String) = _ids.update { it - id }
}

/**
 * The copy of a review on the phone (iOS `ReviewReplica`): edits show at once, go out one at a time and are held until the
 * origin confirms them. It owns the page's channel: what was typed arrives even after the page is left.
 *
 * All state lives on one thread, that of [scope]; call the methods from it too. [scope] outlives the screen: [finish] runs on it.
 */
class ReviewReplica(private val client: PageServeClient, private val scope: CoroutineScope) : ReviewHolder {
    class Source(val text: String, val content: ReviewContent, val pictures: ReviewPictures)
    var state: ReviewState? = null; private set
    var source: Source? = null; private set
    private val _view = MutableStateFlow<ReviewView?>(null)
    override val view: StateFlow<ReviewView?> = _view

    /** Hand over the open editor's text through [apply]; returns the refusal if that failed. */
    var saveScreen: (suspend () -> ReviewFailure?)? = null
    override var typing = false
        set(value) { field = value; tellUnsent() }

    private var refusal: ReviewFailure? = null
    /** Why the editor's text was not saved for the last flush. */
    private var unsaved: ReviewFailure? = null
    private var lossy = false
    /** Which flush stopped the input: only a resume with the same token gives it back. */
    private var paused: String? = null
    private var flushing: String? = null
    /** The flush for which the screen has not handed over its text yet. */
    private var asked: String? = null
    private var ending = false
    private var ended = false
    /** How the review was ended from here. [confirmed] is false when that was sent and no answer came: it may or may not have ended. */
    class Outcome(val exit: ReviewExit, val confirmed: Boolean)
    var outcome: Outcome? = null; private set
    /** Why the last try to end the review failed; a screen made since then has not heard of it. */
    private var exitFailure: ReviewFailure? = null
    /** Known once [finish] is over: the text typed last may not have arrived. */
    var textMissing = false; private set
    /** Known once [finish] is over: the review was being ended when its screen went, and that failed. */
    var exitDropped = false; private set
    /** [exit] is running: it outlives the page. */
    private var exiting: CompletableDeferred<Unit>? = null
    private var closing = false
    /** How many times someone else changed the draft on the screen. */
    private var outsideChanges = 0
    private val waiting = ArrayDeque<ReviewEdit>()
    private var sending: ReviewEdit? = null
    private var pumping = false
    private var told = false
    private var telling = false
    private val idle = mutableListOf<CompletableDeferred<Unit>>()

    init { client.onReviewPush = { push -> scope.launch { receive(push) } } }

    private val pause get() = when { ending -> Pause.ENDING; paused != null -> Pause.MOVING; else -> null }

    private fun publish() {
        val s = state ?: return
        var draft = s.draft
        sending?.let { draft = draft.applying(it) }
        waiting.forEach { draft = draft.applying(it) }
        val problem = (refusal ?: exitFailure)?.let(Problem::Refused) ?: Problem.MayBeLost.takeIf { lossy || s.review.id in ReviewLosses.ids.value }
        // the origin counts revisions: show the last confirmed one
        _view.value = ReviewView(draft.copy(revision = s.draft.revision), s.unsaved, problem, pause, sending != null || waiting.isNotEmpty(), s.away)
    }

    // ---- reading

    /** Read the review and its text; IOException: the channel or the origin did not give it. */
    suspend fun load() {
        readState()
        val s = state!!
        if (s.lossy) { lossy = true; publish() }
        if (!s.readable) return
        val pictures = withContext(Dispatchers.IO) { ReviewJson.pictures(client.fetch("pictures").body) }
        source = read("text", s.review, pictures)
    }

    /** Read the diff again: whole files, or the lines around the changes and notes as they are now. */
    suspend fun loadText(whole: Boolean) {
        val s = state ?: return
        source = read(if (whole) "whole" else "text", s.review, source?.pictures ?: return)
    }

    private suspend fun read(part: String, review: Review, pictures: ReviewPictures) = withContext(Dispatchers.IO) {
        val text = client.fetch(part).body.toString(Charsets.UTF_8)
        Source(text, ReviewContent.of(text, review), pictures)
    }

    private suspend fun readState() {
        val fresh = withContext(Dispatchers.IO) {
            val body = client.fetch("state").body
            try { ReviewJson.state(body) } catch (e: IllegalArgumentException) { throw IOException("not a review", e) }
        }
        val known = state?.draft
        // while this was read, the origin may have confirmed an edit newer than what was read
        if (known != null && fresh.draft.revision < known.revision) return
        if (known != null && known != fresh.draft) outsideChanges++
        state = fresh
        publish()
    }

    private suspend fun receive(push: ReviewPush) {
        when (push) {
            ReviewPush.Refresh -> try { readState() } catch (_: IOException) {}
            is ReviewPush.Flush -> {
                asked = push.token
                saveEditor()
                if (asked != push.token) return
                asked = null
                flushing = push.token
                paused = push.token
                publish()
                settle()
            }
            is ReviewPush.Resume -> {
                if (asked == push.token) asked = null
                if (paused != push.token) return
                flushing = null
                paused = null
                publish()
            }
        }
    }

    // ---- edits

    /** Take an edit: it is on the screen at once and goes to the origin next. A refusal: the edit was not taken. */
    override fun apply(edit: ReviewEdit): ReviewFailure? {
        val review = state?.review ?: return ReviewFailure.Local(Why.GONE)
        if (client.closed) {
            if (!ended) ReviewLosses.note(review.id)
            publish()
            return ReviewFailure.Local(Why.GONE)
        }
        if (pause != null) return ReviewFailure.Local(Why.PAUSED)
        val content = source?.content ?: return ReviewFailure.Local(Why.UNREADABLE)
        val checked = content.check(edit, review) ?: return when (edit) {
            is ReviewEdit.Note -> ReviewFailure.Local(if (content.holds(edit.anchor)) Why.TOO_LONG else Why.UNREADABLE)
            is ReviewEdit.Reply -> ReviewFailure.Local(Why.TOO_LONG)
        }
        refusal = null
        exitFailure = null
        lossy = false
        ReviewLosses.clear(review.id)
        waiting.removeAll { it.item == checked.item }
        waiting += checked
        publish()
        tellUnsent()
        send()
        return null
    }

    override fun refusedTextIsGone() { scope.launch { ask(ReviewRequest.RefusedTextGone) } }

    private fun flushAnswer(): ReviewFlush {
        (refusal ?: unsaved)?.let { return ReviewFlush.Refused(words(it)) }
        return if (waiting.isNotEmpty()) ReviewFlush.Lost else if (state?.unsaved == true) ReviewFlush.Unsaved else ReviewFlush.Saved
    }

    // a person at the origin sees the reason, so it is in agterm's words
    private fun words(f: ReviewFailure) = when (f) {
        is ReviewFailure.Refused -> f.reason
        is ReviewFailure.Local -> when (f.why) {
            Why.GONE -> "the connection to the review is gone"
            Why.PAUSED -> "the review takes no change now"
            Why.TOO_LONG -> "the text is too long"
            Why.UNREADABLE -> "the reviewed text cannot be read"
            Why.NO_ANSWER -> "The last text you typed may be missing"
            Why.UNCONFIRMED -> "the end of the review was not confirmed"
        }
        else -> "the last change was not taken"
    }

    /** End the review here; null: it worked. */
    suspend fun exit(exit: ReviewExit): ReviewFailure? {
        val done = CompletableDeferred<Unit>().also { exiting = it }
        try {
            return when (exit) {
                ReviewExit.SUBMIT -> submit()
                ReviewExit.CANCEL -> cancel()
                ReviewExit.LATER -> later()
            }.also {
                outcome = when {
                    it == null -> Outcome(exit, confirmed = true)
                    it is ReviewFailure.Local && it.why == Why.UNCONFIRMED -> Outcome(exit, confirmed = false)
                    else -> null
                }
            }
        } finally { done.complete(Unit) }
    }

    /** Send the review back to its session once everything typed here is confirmed. */
    private suspend fun later(): ReviewFailure? {
        saveEditor()
        unsaved?.let { return it }
        return ending {
            settled()
            refusal ?: if (waiting.isNotEmpty()) ReviewFailure.Local(Why.GONE) else failure(ReviewRequest.Later)
        }
    }

    /** Submit the answer as the person sees it now, once all is confirmed; null: accepted. Someone else's edit calls it off. */
    suspend fun submit(): ReviewFailure? = ending {
        val seen = outsideChanges
        settled()
        val s = state
        when {
            refusal != null -> refusal
            s == null || waiting.isNotEmpty() -> ReviewFailure.Local(Why.GONE)
            outsideChanges != seen -> ReviewFailure.Stale(s.draft.revision)
            else -> failure(ReviewRequest.Submit(s.draft.revision)).also {
                if (it is ReviewFailure.Stale || it is ReviewFailure.Local && it.why == Why.UNCONFIRMED) try { readState() } catch (_: IOException) {}
            }
        }
    }

    /** Cancel the review without an answer; null: cancelled. */
    suspend fun cancel(): ReviewFailure? = ending { failure(ReviewRequest.Cancel) }

    // a finished review takes no more input
    private suspend fun ending(end: suspend () -> ReviewFailure?): ReviewFailure? {
        ending = true
        exitFailure = null
        publish()
        val failure = end()
        exitFailure = failure
        ended = failure == null
        if (failure != null) ending = false
        publish()
        return failure
    }

    private suspend fun saveEditor() { unsaved = saveScreen?.invoke() }

    /** The screen is closed: send what is left, tell the origin that nothing more will come, and close the channel. */
    suspend fun finish() {
        // the origin takes the page away before its answer gets here
        val pressed = exiting?.isActive == true
        exiting?.await()
        exitDropped = pressed && !ended
        if (ended) return withContext(Dispatchers.IO) { client.close() }
        saveEditor()
        saveScreen = null
        closing = true
        settled()
        val answer = flushAnswer()
        val id = state?.review?.id
        if (!ended && id != null && answer != ReviewFlush.Saved && answer != ReviewFlush.Unsaved) {
            ReviewLosses.note(id)
            textMissing = true
        }
        ask(ReviewRequest.Flushed(null, answer))
        withContext(Dispatchers.IO) { client.close() }
    }

    /** Only for what ends the review: it was sent, so without an answer it may have been done. */
    private suspend fun failure(request: ReviewRequest): ReviewFailure? = when (val r = ask(request)) {
        is ReviewReceipt.Done -> null
        is ReviewReceipt.Failed -> r.failure
        null -> ReviewFailure.Local(Why.UNCONFIRMED)
    }

    /** null: there was no answer. */
    private suspend fun ask(request: ReviewRequest): ReviewReceipt? = withContext(Dispatchers.IO) {
        try {
            ReviewJson.receipt(client.review(ReviewJson.request(request)))
        } catch (_: PageServeClient.TooLong) {
            ReviewReceipt.Failed(ReviewFailure.Local(Why.TOO_LONG))
        } catch (_: PageServeClient.Lost) {
            null
        } catch (e: PageServeClient.Failed) {
            ReviewReceipt.Failed(ReviewFailure.Refused(e.message.orEmpty()))
        } catch (_: IOException) {
            null
        }
    }

    private fun send() {
        if (pumping) return
        pumping = true
        scope.launch {
            while (waiting.isNotEmpty()) {
                val edit = waiting.removeFirst()
                sending = edit
                val receipt = ask(ReviewRequest.Edit(edit, state!!.draft.revision))
                sending = null
                if (receipt == null) { putBack(edit); break }
                val goesOn = take(receipt, edit)
                publish()
                if (!goesOn) break
            }
            if (waiting.isNotEmpty()) ReviewLosses.note(state!!.review.id)
            pumping = false
            publish()
            settle()
            tellUnsent()
        }
    }

    /** false: there is no one left to send to. */
    private suspend fun take(receipt: ReviewReceipt, edit: ReviewEdit): Boolean {
        when (receipt) {
            is ReviewReceipt.Done -> {
                // we have already read a state newer than this edit: the edit is in it, and someone else's may lie on top
                if (receipt.revision < state!!.draft.revision) return true
                confirm(edit, unsaved = false)
                // agterm takes edits only for a review that is open
                outcome = null
                if (state!!.draft.revision != receipt.revision) try { readState() } catch (_: IOException) {}
            }
            is ReviewReceipt.Failed -> when (val f = receipt.failure) {
                is ReviewFailure.NotSaved -> confirm(edit, unsaved = true)
                is ReviewFailure.Stale -> {
                    putBack(edit)
                    try { readState() } catch (_: IOException) { return false }
                }
                else -> {
                    refusal = f
                    return f is ReviewFailure.Refused || f is ReviewFailure.Local
                }
            }
        }
        return true
    }

    // an edit that was not accepted is still ahead, unless a newer one of the same place follows it
    private fun putBack(edit: ReviewEdit) { if (waiting.none { it.item == edit.item }) waiting.addFirst(edit) }

    private fun confirm(edit: ReviewEdit, unsaved: Boolean) { state = state!!.let { it.copy(draft = it.draft.applying(edit), unsaved = unsaved) } }

    /** Keep the origin informed of whether text here has not arrived: if the connection drops, that decides whether it warns of a loss. */
    private fun tellUnsent() {
        if (telling) return
        telling = true
        scope.launch {
            while (true) {
                val unsent = typing || sending != null || waiting.isNotEmpty() || refusal != null
                if (unsent == told || ask(ReviewRequest.Unsent(unsent)) == null) break
                told = unsent
            }
            telling = false
        }
    }

    private suspend fun settled() {
        if (pumping) CompletableDeferred<Unit>().also { idle += it }.await()
    }

    private fun settle() {
        if (pumping) return
        idle.forEach { it.complete(Unit) }
        idle.clear()
        // finish answers a flush that came while the page was being left
        val token = flushing.takeUnless { closing } ?: return
        flushing = null
        val answer = flushAnswer()
        scope.launch { ask(ReviewRequest.Flushed(token, answer)) }
    }
}
