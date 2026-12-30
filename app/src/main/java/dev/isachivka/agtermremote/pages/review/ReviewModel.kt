// Adapted from agdroid (MIT, Copyright (c) 2026 Viktor Usachev). See THIRD_PARTY.md, entry "agdroid: the review core".
package dev.isachivka.agtermremote.pages.review

import dev.isachivka.agtermremote.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The reason of a refusal in words for a person; what the origin said is kept as it is. */
fun ReviewFailure.text(): UiText = when (this) {
    ReviewFailure.Unknown -> UiText.of(R.string.review_unknown)
    is ReviewFailure.Ended -> UiText.of(if (submitted) R.string.review_was_submitted else R.string.review_was_cancelled)
    is ReviewFailure.Stale -> UiText.of(R.string.review_stale)
    is ReviewFailure.Refused -> UiText.raw(reason)
    is ReviewFailure.Open -> UiText.of(R.string.review_open, cards.joinToString(", "))
    is ReviewFailure.NotSaved -> UiText.of(R.string.review_not_saved, reason)
    is ReviewFailure.Local -> UiText.of(when (why) {
        ReviewFailure.Why.GONE -> R.string.review_gone
        ReviewFailure.Why.PAUSED -> R.string.review_paused
        ReviewFailure.Why.TOO_LONG -> R.string.review_too_long
        ReviewFailure.Why.UNREADABLE -> R.string.review_unreadable
        ReviewFailure.Why.NO_ANSWER -> R.string.review_may_be_lost
        ReviewFailure.Why.UNCONFIRMED -> R.string.review_unconfirmed
    })
}

/**
 * The rules of the review screen (agterm `ReviewModel`): what a pick does, how an open editor saves and puts back what was
 * there, what holds a submit back and what is asked twice. [holder] holds the draft. All of it runs on the thread of [scope].
 */
class ReviewModel(val review: Review, private val holder: ReviewHolder, private val scope: CoroutineScope) {
    /** What the editor writes: an answer to a card, or a note. */
    sealed interface Target {
        data class Card(val id: String) : Target
        data class Note(val anchor: ReviewAnchor) : Target
    }

    /** [id] tells the editor from earlier ones: text can arrive late. */
    class Editor internal constructor(val id: Int, val target: Target, internal var original: ReviewReply) {
        /** What the editor itself wrote last. */
        internal var written: ReviewReply? = null
        var text = original.text; internal set
        /** [text] as it went into the draft, which trims it. */
        internal var stored = original.text
        /** Opened on an empty place: cancelling leaves nothing. */
        val isNew get() = original.text.isEmpty()
    }

    /** A question or a refusal the button shows for a few seconds. [confirms]: a second press will work. */
    data class Alert(val button: Button, val label: UiText, val confirms: Boolean) {
        enum class Button { SUBMIT, CANCEL }
    }

    enum class Submitted { UNSAVED, UNANSWERED, ASKED, SENT }

    var draft = holder.view.value?.draft ?: ReviewDraft(); private set
    var editor: Editor? = null; private set
    /** Questions that held a submit back and are still unanswered. */
    var missing: Set<String> = emptySet(); private set
    var alert: Alert? = null; private set
    var unsaved = holder.view.value?.unsaved ?: false; private set
    /** The origin has not confirmed the submit or the cancel yet. */
    var ending = false; private set
    private var refusal: ReviewFailure? = null
    /** What failed in the screen itself; visible until the next edit. */
    private var report: UiText? = null
    /** The draft did not take the open editor's text: that may have stopped a move to another screen. */
    private var wasRefused = false
    private var alertJob: Job? = null
    private var saving: Job? = null
    private var closed = false
    private var editors = 0

    var onChange: () -> Unit = {}
    /** End the review; returns the refusal if that failed. */
    var onEnd: suspend (ReviewExit) -> ReviewFailure? = { null }
    /** Close the page here and leave open a review whose origin is silent. */
    var onLeave: () -> Unit = {}

    private val watching = scope.launch { holder.view.collect { readDraft(); onChange() } }

    /** Save what is typed and stop following the review. */
    fun close() {
        if (closed) return
        store()
        closed = true
        watching.cancel()
        alertJob?.cancel()
        editor = null
    }

    val pause get() = holder.view.value?.pause ?: ReviewView.Pause.ENDING.takeIf { ending }
    val isAway get() = holder.view.value?.away == true
    val isSaving get() = holder.view.value?.saving == true

    /** What there is to know about the last edit, or why editing is not possible now. */
    val problem: UiText? get() = when (pause) {
        ReviewView.Pause.ENDING -> UiText.of(R.string.review_ending)
        ReviewView.Pause.MOVING -> UiText.of(R.string.review_moving)
        null -> refusal?.text() ?: report ?: when (val p = holder.view.value?.problem) {
            is ReviewView.Problem.Refused -> p.failure.text()
            ReviewView.Problem.MayBeLost -> UiText.of(R.string.review_may_be_lost)
            null -> null
        }
    }

    // ---- draft

    private fun readDraft() {
        val now = holder.view.value ?: return
        draft = now.draft
        unsaved = now.unsaved
        missing = if (draft.blocking(review).isEmpty()) emptySet() else missing intersect draft.unanswered(review).map { it.id }.toSet()
    }

    /** false: the draft did not take the edit; one that the origin's disk refused, it did take. */
    private fun send(edit: ReviewEdit): Boolean {
        refusal = null
        report = null
        if (pause != null) return false
        refusal = holder.apply(edit).takeIf { it !is ReviewFailure.NotSaved }
        readDraft()
        return refusal == null
    }

    fun report(problem: UiText) {
        report = problem
        onChange()
    }

    /** Try again what the disk refused: the draft holds it, so any edit will do, and the same note on [file] will too. */
    fun saveAgain(file: ReviewAnchor) {
        send(ReviewEdit.Note(file, draft.note(file).orEmpty()))
        onChange()
    }

    fun saved(target: Target): ReviewReply = when (target) {
        is Target.Card -> draft.replies[target.id] ?: ReviewReply()
        is Target.Note -> ReviewReply(text = draft.note(target.anchor).orEmpty())
    }

    /** How [target] is drawn: a pick that the text being typed replaces is already gone. */
    fun shown(target: Target): ReviewReply {
        val reply = saved(target)
        return if (editor?.let { it.target == target && replacesPick(it) } == true) reply.copy(picks = emptyList()) else reply
    }

    private fun replacesPick(e: Editor) = e.target is Target.Card && review.card(e.target.id)?.multi == false && e.text.isNotBlank()

    private fun put(reply: ReviewReply, target: Target) = send(when (target) {
        is Target.Card -> ReviewEdit.Reply(target.id, reply)
        is Target.Note -> ReviewEdit.Note(target.anchor, reply.text)
    })

    // ---- editor

    /** A card opens in place of another editor, whose text is saved; a note waits for that one to close. */
    fun open(target: Target): Boolean {
        if (pause != null) return false
        editor?.let { if (it.target == target || target is Target.Note || !leave()) return false }
        disarm()
        editor = Editor(++editors, target, saved(target))
        return true
    }

    /** The open editor's text; it reaches the draft within half a second. */
    fun typed(text: String) {
        val e = editor ?: return
        if (e.text == text) return
        e.text = text
        holder.typing = true
        disarm()
        if (saving == null) saving = scope.launch {
            delay(AUTOSAVE_MS)
            saving = null
            store()
            onChange()
        }
    }

    /** Save what is typed without closing the editor; false: the draft did not take it. */
    fun store(): Boolean = store(overCommand = false)

    private fun store(overCommand: Boolean): Boolean {
        saving?.cancel()
        saving = null
        if (!write(overCommand)) { wasRefused = true; return false }
        holder.typing = false
        return true
    }

    // text the person has not changed goes over an outside edit only on their own "Save": they send what they see
    private fun write(overCommand: Boolean): Boolean {
        val e = editor
        if (closed || e == null || (!overCommand && e.text == e.stored)) return true
        val held = saved(e.target)
        if (e.text == held.text) { e.stored = e.text; return true }
        if (!put(held.copy(picks = if (replacesPick(e)) emptyList() else held.picks, text = e.text), e.target)) return false
        // cancelling puts back the last outside edit, not what was there before it
        if (held != (e.written ?: e.original)) e.original = held
        e.written = saved(e.target)
        e.stored = e.text
        return true
    }

    private fun closeEditor() {
        saving?.cancel()
        saving = null
        if (editor == null) return
        editor = null
        holder.typing = false
        if (wasRefused) {
            wasRefused = false
            refusal = null
            holder.refusedTextIsGone()
        }
    }

    /** "Save": closes the editor; text that was refused stays in the open one, and the result is false. */
    fun save(): Boolean {
        if (editor == null) return true
        if (!store(overCommand = true)) return false
        closeEditor()
        return true
    }

    /** Close the editor on the way to another place: only what the person changed is written. */
    fun leave(): Boolean {
        if (!store()) return false
        closeEditor()
        return true
    }

    /** Hand over the open editor before the review moves to another screen; a refusal says why it failed. */
    fun handOver(): ReviewFailure? = if (closed || leave()) null else refusal ?: ReviewFailure.Local(ReviewFailure.Why.PAUSED)

    /** Put back what was there before the editor, unless someone else changed it since. */
    fun cancelEditor() {
        val e = editor ?: return
        if (e.written != null && saved(e.target) == e.written) put(e.original, e.target)
        closeEditor()
    }

    fun deleteText() {
        val e = editor ?: return
        put(saved(e.target).copy(text = ""), e.target)
        closeEditor()
    }

    // ---- picks

    /** Option [index] was pressed; with [ReviewCard.multi], "none of these" and "select all" follow the options. */
    fun choose(index: Int, card: ReviewCard): Boolean {
        val labels = card.options.map { it.label }
        val count = if (labels.isEmpty()) 0 else labels.size + if (card.multi) 2 else 0
        if (index !in 0 until count || pause != null) return false
        disarm()
        val target = Target.Card(card.id)
        val replaces = editor?.target == target && !card.multi
        if (replaces) closeEditor() else if (editor?.target != target && !leave()) return false
        val old = saved(target)
        val reply = when {
            // a pick made while typing replaces the text, even when the same pick is saved under it
            !card.multi -> old.copy(picks = if (!replaces && old.picks == listOf(labels[index])) emptyList() else listOf(labels[index]), text = "")
            index < labels.size -> old.copy(picks = if (labels[index] in old.picks) old.picks - labels[index] else old.picks + labels[index], none = false)
            index == labels.size -> old.copy(picks = emptyList(), none = !old.none)
            else -> old.copy(picks = if (old.picks.size == labels.size) emptyList() else labels, none = false)
        }
        put(reply, target)
        editor?.let { e ->
            val now = saved(target)
            fun ReviewReply.choiceOf(r: ReviewReply) = copy(picks = r.picks, none = r.none, seeded = r.seeded)
            e.original = e.original.choiceOf(now)
            e.written = e.written?.choiceOf(now)
        }
        return true
    }

    // ---- end

    /** [asks]: when there is something to send, asks for a second press (from a keyboard). */
    fun submit(asks: Boolean = false): Submitted {
        if (!save()) return Submitted.UNSAVED
        val blocking = draft.blocking(review)
        if (blocking.isNotEmpty()) {
            missing = blocking.map { it.id }.toSet()
            show(Alert(Alert.Button.SUBMIT, UiText.of(R.string.review_unanswered, blocking.size), confirms = false))
            return Submitted.UNANSWERED
        }
        if (asks && draft.holdsInput && !confirmed(Alert.Button.SUBMIT)) {
            show(Alert(Alert.Button.SUBMIT, UiText.of(R.string.review_press_again), confirms = true))
            return Submitted.ASKED
        }
        end(ReviewExit.SUBMIT)
        return Submitted.SENT
    }

    /** End without an answer; when there is something to lose, on the second try, unless the person was already asked. */
    fun cancel(sure: Boolean = false) {
        // the origin is silent: a second press closes the page here, and the review stays with the origin
        if (ending) return onLeave()
        val typing = editor?.let { it.text.isNotBlank() && saved(it.target).text.isEmpty() } == true
        val notes = draft.notes.size + if (typing) 1 else 0
        val answers = draft.replies.values.count { !it.seeded }
        if (!sure && notes + answers > 0 && !confirmed(Alert.Button.CANCEL)) return show(Alert(Alert.Button.CANCEL, when {
            notes == 0 -> UiText.of(R.string.review_discard_answers, answers)
            answers == 0 -> UiText.of(R.string.review_discard_notes, notes)
            else -> UiText.of(R.string.review_discard_both, notes + answers)
        }, confirms = true))
        end(ReviewExit.CANCEL)
    }

    /** Put off a review shown over another session: it goes back to its own. */
    fun later() {
        if (!isAway) return
        if (leave()) end(ReviewExit.LATER) else onChange()
    }

    private fun confirmed(button: Alert.Button) = alert?.button == button && alert?.confirms == true

    private fun end(exit: ReviewExit) {
        if (ending) return
        disarm()
        ending = true
        scope.launch {
            val failure = onEnd(exit) ?: return@launch
            ending = false
            refusal = failure
            onChange()
        }
    }

    private fun show(next: Alert) {
        alert = next
        alertJob?.cancel()
        alertJob = scope.launch { delay(ALERT_MS); disarm() }
        onChange()
    }

    /** Take the question off the button. */
    fun disarm() {
        if (alert == null) return
        alert = null
        alertJob?.cancel()
        onChange()
    }

    private companion object {
        const val AUTOSAVE_MS = 500L
        const val ALERT_MS = 3000L
    }
}
