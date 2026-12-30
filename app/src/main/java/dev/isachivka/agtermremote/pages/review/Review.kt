// Adapted from agdroid (MIT, Copyright (c) 2026 Viktor Usachev). See THIRD_PARTY.md, entry "agdroid: the review core".
package dev.isachivka.agtermremote.pages.review

import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * A review of a document or a diff (agterm #1468, `Review.swift`, `ReviewCards.swift`): what the agent showed and what the
 * person wrote about it. The draft lives at the origin (the agterm that opened the review); the phone holds a copy.
 */
@Serializable
enum class ReviewKind { @SerialName("document") DOCUMENT, @SerialName("diff") DIFF, @SerialName("html") HTML }

/** The side of a diff whose line numbers count. */
@Serializable
enum class ReviewSide { @SerialName("old") OLD, @SerialName("new") NEW }

/** Source lines from 1, both inclusive. */
@Serializable
data class ReviewLines(val first: Int, val last: Int) {
    val label get() = if (first == last) "$first" else "$first-$last"
}

/** The place of a card or a note. Without [lines] it is the whole document or the whole file [path]; only a diff has [path] and [side]. */
@Serializable
data class ReviewAnchor(val path: String? = null, val side: ReviewSide? = null, val lines: ReviewLines? = null)

/** The agent's question, remark or explanation on some lines. */
@Serializable
data class ReviewCard(
    val id: String,
    val kind: Kind,
    val text: String,
    val anchor: ReviewAnchor = ReviewAnchor(),
    val options: List<Option> = emptyList(),
    val multi: Boolean = false,
) {
    @Serializable
    enum class Kind { @SerialName("question") QUESTION, @SerialName("remark") REMARK, @SerialName("change") CHANGE }

    @Serializable
    data class Option(val label: String, val description: String = "", val recommended: Boolean = false, val checked: Boolean = false)

    /**
     * The answer as the card takes it: known options in their own order, at most one without [multi], text of their own instead
     * of a single pick, "none of these" only alone and only with [multi]. null: such an answer will not do.
     */
    fun normalized(reply: ReviewReply): ReviewReply? {
        if (ReviewText.tooLong(reply.text)) return null
        val chosen = reply.picks.toSet()
        val picks = options.map { it.label }.filter { it in chosen }
        if (picks.size != chosen.size || (!multi && picks.size > 1)) return null
        if (reply.none && !(multi && picks.isEmpty())) return null
        if (!multi && picks.isNotEmpty() && reply.text.isNotBlank()) return null
        val seeded = reply.seeded && reply.text.isEmpty() && picks == options.filter { it.checked }.map { it.label }
        return ReviewReply(picks, reply.text, reply.none, seeded)
    }
}

@Serializable
data class Review(
    val id: String,
    val title: String,
    /** The name of the document in the answer: a file, or the git command that made the diff. */
    val path: String,
    val kind: ReviewKind,
    val cards: List<ReviewCard> = emptyList(),
    val tag: String? = null,
) {
    fun card(id: String) = cards.firstOrNull { it.id == id }
}

@Serializable
data class ReviewNote(val anchor: ReviewAnchor, val text: String)

/** [none]: every option is rejected; [seeded]: checked by the agent itself, the person has entered nothing yet. */
@Serializable
data class ReviewReply(val picks: List<String> = emptyList(), val text: String = "", val none: Boolean = false, val seeded: Boolean = false) {
    val isAnswer get() = none || picks.isNotEmpty() || text.isNotBlank()
}

object ReviewText {
    /** The limit of one note or answer, in UTF-8 bytes. */
    const val MAX_BYTES = 64 shl 10
    fun tooLong(text: String) = text.length > MAX_BYTES || text.toByteArray().size > MAX_BYTES
}

/** One edit of the draft; an empty note or answer removes it. */
sealed interface ReviewEdit {
    data class Note(val anchor: ReviewAnchor, val text: String) : ReviewEdit
    data class Reply(val card: String, val reply: ReviewReply) : ReviewEdit

    /** What the edit sets: a new edit of the same place replaces one still waiting to be sent. */
    val item: Any get() = when (this) { is Note -> anchor; is Reply -> card }
}

/** The person's draft. [revision] grows with every edit: that is how a screen with an old draft finds out. */
@Serializable
data class ReviewDraft(val revision: Int = 0, val notes: List<ReviewNote> = emptyList(), val replies: Map<String, ReviewReply> = emptyMap()) {
    fun note(anchor: ReviewAnchor) = notes.firstOrNull { it.anchor == anchor }?.text

    fun isAnswered(card: ReviewCard) = replies[card.id]?.isAnswer == true

    fun unanswered(review: Review) = review.cards.filter { it.kind == ReviewCard.Kind.QUESTION && !isAnswered(it) }

    /** Questions that hold the submit back: no answer, and no note on the whole file that says why. */
    fun blocking(review: Review) = unanswered(review).filter { note(ReviewAnchor(path = it.anchor.path)) == null }

    /** Whether cancelling would lose anything. */
    val holdsInput get() = notes.isNotEmpty() || replies.values.any { it.isAnswer && !it.seeded }

    /** The draft after an edit that [ReviewContent.check] has accepted; the same one if the edit changes nothing. */
    fun applying(edit: ReviewEdit): ReviewDraft {
        val next = when (edit) {
            is ReviewEdit.Note -> {
                val text = edit.text.trimEnd()
                val at = notes.indexOfFirst { it.anchor == edit.anchor }
                val note = ReviewNote(edit.anchor, text)
                copy(notes = when {
                    text.isEmpty() -> notes.filterNot { it.anchor == edit.anchor }
                    at >= 0 -> notes.mapIndexed { i, old -> if (i == at) note else old }
                    else -> notes + note
                })
            }
            is ReviewEdit.Reply -> {
                val old = replies[edit.card] ?: ReviewReply()
                val reply = ReviewReply(edit.reply.picks, edit.reply.text.trimEnd(), edit.reply.none)
                // an editor closed without a change is not yet the person's answer
                val seeded = edit.reply.seeded || (old.seeded && reply == old.copy(seeded = false))
                copy(replies = if (reply.isAnswer) replies + (edit.card to reply.copy(seeded = seeded)) else replies - edit.card)
            }
        }
        return if (next == this) this else next.copy(revision = revision + 1)
    }
}

/** A review as a screen reads it. */
@Serializable
data class ReviewState(
    val review: Review,
    val draft: ReviewDraft,
    /** The last edit is only in the origin's memory: its disk did not take it. */
    val unsaved: Boolean = false,
    val fit: Boolean = false,
    /** The diff can be shown with whole files. */
    val wholeFits: Boolean = false,
    /** false: the text itself is gone, only the cards and the notes are left. */
    val readable: Boolean = true,
    /** What was typed on the previous screen may not have arrived. */
    val lossy: Boolean = false,
    /** Shown over another session: "Later" sends it back home. */
    val away: Boolean = false,
)

/** Why the origin did not accept a request. */
sealed interface ReviewFailure {
    data object Unknown : ReviewFailure
    data class Ended(val submitted: Boolean) : ReviewFailure
    /** An edit to an old draft; [revision] is the current one. */
    data class Stale(val revision: Int) : ReviewFailure
    /** The reason in the origin's words. */
    data class Refused(val reason: String) : ReviewFailure
    /** Unanswered questions that hold the submit back. */
    data class Open(val cards: List<String>) : ReviewFailure
    /** The origin's disk did not take the edit, which stays in its memory. */
    data class NotSaved(val reason: String) : ReviewFailure
    /** The phone's own refusal; it never reached the origin. */
    data class Local(val why: Why) : ReviewFailure

    enum class Why { GONE, PAUSED, TOO_LONG, UNREADABLE, NO_ANSWER, UNCONFIRMED }
}

/** The draft as the screen sees it: with what the origin has not confirmed yet. */
data class ReviewView(
    val draft: ReviewDraft,
    val unsaved: Boolean = false,
    val problem: Problem? = null,
    /** Why the review takes no input now. */
    val pause: Pause? = null,
    val saving: Boolean = false,
    /** Shown over another session. */
    val away: Boolean = false,
) {
    enum class Pause { ENDING, MOVING }
    sealed interface Problem {
        data class Refused(val failure: ReviewFailure) : Problem
        data object MayBeLost : Problem
    }
}

/** How the person is done with the review on this screen. */
enum class ReviewExit { SUBMIT, CANCEL, LATER }

/** Who holds the draft for the screen (agterm `ReviewHolder`). */
interface ReviewHolder {
    /** null: not read yet. */
    val view: StateFlow<ReviewView?>
    /** Whether the open editor has text that [apply] has not taken yet. */
    var typing: Boolean
    fun apply(edit: ReviewEdit): ReviewFailure?
    /** The editor with text that could not be saved is closed: the move it was holding up may go on. */
    fun refusedTextIsGone()
}

/** How the origin's request to hand over everything typed ended. */
sealed interface ReviewFlush {
    data object Saved : ReviewFlush
    data object Unsaved : ReviewFlush
    data class Refused(val reason: String) : ReviewFlush
    data object Lost : ReviewFlush
}

sealed interface ReviewReceipt {
    data class Done(val revision: Int) : ReviewReceipt
    data class Failed(val failure: ReviewFailure) : ReviewReceipt
}

sealed interface ReviewRequest {
    data class Edit(val edit: ReviewEdit, val revision: Int) : ReviewRequest
    data class Submit(val revision: Int) : ReviewRequest
    data object Cancel : ReviewRequest
    /** Send a review shown over another session back to its own: it will be answered later. */
    data object Later : ReviewRequest
    /** The answer to [ReviewPush.Flush]; without a token, the last word of a closed screen. */
    data class Flushed(val token: String?, val answer: ReviewFlush) : ReviewRequest
    /** The person threw away text that could not be saved: it may have been holding up a move to another screen. */
    data object RefusedTextGone : ReviewRequest
    /** Whether the phone has text that has not reached the origin. */
    data class Unsent(val unsent: Boolean) : ReviewRequest
}

sealed interface ReviewPush {
    /** Someone else changed the draft. */
    data object Refresh : ReviewPush
    /** Stop the input and hand over everything not sent yet. */
    data class Flush(val token: String) : ReviewPush
    /** Give the input back after a [Flush] with the same token. */
    data class Resume(val token: String) : ReviewPush
}

/** The review's JSON: Swift writes an enum as an object `{"case":{"_0":…,"label":…}}` and leaves nil out. */
object ReviewJson {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }

    /** Throws when this is not a review's state. */
    fun state(data: ByteArray): ReviewState = json.decodeFromString(data.toString(Charsets.UTF_8))

    /** The review's pictures by the reference that names them: the document's and the cards'. */
    fun pictures(data: ByteArray): ReviewPictures {
        val o = json.parseToJsonElement(data.toString(Charsets.UTF_8)).jsonObject
        fun part(name: String) = (o[name] as? JsonObject).orEmpty().mapValues { java.util.Base64.getDecoder().decode(it.value.jsonPrimitive.content) }
        return ReviewPictures(part("document"), part("cards"))
    }

    fun request(r: ReviewRequest): String = when (r) {
        is ReviewRequest.Edit -> case("edit") { put("_0", edit(r.edit)); put("revision", r.revision) }
        is ReviewRequest.Submit -> case("submit") { put("revision", r.revision) }
        ReviewRequest.Cancel -> case("cancel")
        ReviewRequest.Later -> case("later")
        is ReviewRequest.Flushed -> case("flushed") { r.token?.let { put("_0", it) }; put("_1", flush(r.answer)) }
        ReviewRequest.RefusedTextGone -> case("refusedTextGone")
        is ReviewRequest.Unsent -> case("unsent") { put("_0", r.unsent) }
    }.toString()

    /** null: not an answer to a review request. */
    fun receipt(text: String): ReviewReceipt? = runCatching {
        val (name, body) = named(json.parseToJsonElement(text))
        when (name) {
            "done" -> ReviewReceipt.Done(body.getValue("revision").jsonPrimitive.int)
            "failed" -> ReviewReceipt.Failed(failure(body.getValue("_0")))
            else -> null
        }
    }.getOrNull()

    fun push(data: ByteArray): ReviewPush? = runCatching {
        val (name, body) = named(json.parseToJsonElement(data.toString(Charsets.UTF_8)))
        when (name) {
            "refresh" -> ReviewPush.Refresh
            "flush" -> ReviewPush.Flush(body.getValue("_0").jsonPrimitive.content)
            "resume" -> ReviewPush.Resume(body.getValue("_0").jsonPrimitive.content)
            else -> null
        }
    }.getOrNull()

    private fun failure(e: JsonElement): ReviewFailure {
        val (name, body) = named(e)
        val value = body["_0"]
        return when (name) {
            "ended" -> ReviewFailure.Ended((value as? JsonPrimitive)?.contentOrNull == "submitted")
            "stale" -> ReviewFailure.Stale(value!!.jsonPrimitive.int)
            "refused" -> ReviewFailure.Refused(value!!.jsonPrimitive.content)
            "open" -> ReviewFailure.Open(value!!.jsonArray.map { it.jsonPrimitive.content })
            "notSaved" -> ReviewFailure.NotSaved(value!!.jsonPrimitive.content)
            else -> ReviewFailure.Unknown
        }
    }

    private fun edit(e: ReviewEdit) = when (e) {
        is ReviewEdit.Note -> case("note") { put("_0", json.encodeToJsonElement(e.anchor)); put("_1", e.text) }
        is ReviewEdit.Reply -> case("reply") { put("card", e.card); put("_1", json.encodeToJsonElement(e.reply)) }
    }

    private fun flush(f: ReviewFlush) = when (f) {
        ReviewFlush.Saved -> case("saved")
        ReviewFlush.Unsaved -> case("unsaved")
        is ReviewFlush.Refused -> case("refused") { put("_0", f.reason) }
        ReviewFlush.Lost -> case("lost")
    }

    private fun case(name: String, body: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}) =
        buildJsonObject { put(name, buildJsonObject(body)) }

    private fun named(e: JsonElement): Pair<String, JsonObject> = e.jsonObject.entries.single().let { it.key to it.value.jsonObject }
}

class ReviewPictures(val document: Map<String, ByteArray> = emptyMap(), val cards: Map<String, ByteArray> = emptyMap())
