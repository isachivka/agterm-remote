// Adapted from agdroid (MIT, Copyright (c) 2026 Viktor Usachev). See THIRD_PARTY.md, entry "agdroid: the review core".
package dev.isachivka.agtermremote.pages.review

import dev.isachivka.agtermremote.R
import dev.isachivka.agtermremote.pages.review.ReviewModel.Target
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * A review on agterm's page (`ReviewPage.swift`, assets/review): the page draws what is in [state] and sends what the
 * person did. [ReviewModel] decides everything.
 */
class ReviewPage(val model: ReviewModel, private val wholeFits: Boolean = false) {
    /** What is left for the screen to do after a message from the page. */
    sealed interface Step {
        data object None : Step
        /** Show the questions that held the submit back. */
        data class Unanswered(val keys: List<String>) : Step
        data class Open(val url: String) : Step
        /** Lay the diff out again: [whole] has changed. */
        data object Whole : Step
    }

    /** The diff's files are shown whole. */
    var whole = false
    private var diff: ReviewDiff? = null
    private var laidAround: Set<ReviewAnchor> = emptySet()

    /** The places whose surrounding lines the diff shows besides the changes themselves. */
    val anchors: Set<ReviewAnchor> get() = (model.review.cards.map { it.anchor } + model.draft.notes.map { it.anchor } +
        listOfNotNull((model.editor?.target as? Target.Note)?.anchor)).toSet()

    private val isHtml get() = model.review.kind == ReviewKind.HTML

    /** There is a note on lines that the shown diff does not have. */
    val isNarrow: Boolean get() {
        val diff = diff ?: return false
        return !whole && anchors.any { it.lines != null && it !in laidAround && diff.row(it) == null }
    }

    /** The page has shown [diff], laid out around [around]: its rows are now those of [diff]. */
    fun show(diff: ReviewDiff, around: Set<ReviewAnchor>) { this.diff = diff; laidAround = around }

    /** A list is open on the page: "back" closes it first. */
    var listing = false; private set
    private var leave: Int? = null
    private var targets: Map<String, Target> = emptyMap()

    // ---- from the page

    /** A message about an editor that is already closed is late and changes nothing. */
    fun take(message: JsonObject): Step {
        fun s(k: String) = (message[k] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        fun i(k: String) = (message[k] as? JsonPrimitive)?.intOrNull
        fun b(k: String) = (message[k] as? JsonPrimitive)?.booleanOrNull ?: false
        val open = i("editor") != null && model.editor?.id == i("editor")
        when (s("do")) {
            "write" -> target(message)?.let(model::open)
            "typed" -> hear(i("editor"), s("text"))
            "save" -> {
                val heard = hear(i("editor"), s("text"))
                // a number: the page waits for the editor to close before it goes to another place
                val leaves = i("leave")?.also { leave = it }
                if (heard) { if (leaves != null) model.leave() else model.save() }
            }
            "cancelEdit" -> if (open) model.cancelEditor()
            "delete" -> if (open) model.deleteText()
            "choose" -> s("card")?.let(model.review::card)?.let { card -> i("index")?.let { model.choose(it, card) } }
            "submit" -> if (model.submit(b("asks")) == ReviewModel.Submitted.UNANSWERED)
                return Step.Unanswered(model.review.cards.filter { it.id in model.missing }.map { key(Target.Card(it.id)) })
            "cancel" -> model.cancel()
            "later" -> model.later()
            "again" -> model.saveAgain(file(0) ?: ReviewAnchor())
            "whole" -> if (wholeFits) { whole = !whole; return Step.Whole }
            "key" -> model.disarm()
            "shown" -> listing = b("listing")
            "open" -> s("url")?.takeIf { url -> runCatching { java.net.URI(url) }.getOrNull()?.let { it.scheme?.lowercase() in WEB && it.host != null } == true }
                ?.let { return Step.Open(it) }
        }
        return Step.None
    }

    /** The text of editor [editor] as the page has it now; false: that editor is already closed. */
    fun hear(editor: Int?, text: String?): Boolean {
        if (editor == null || text == null || model.editor?.id != editor) return false
        model.typed(text)
        return true
    }

    private fun target(message: JsonObject): Target? {
        (message["key"] as? JsonPrimitive)?.contentOrNull?.let { return targets[it] }
        fun i(k: String) = (message[k] as? JsonPrimitive)?.intOrNull
        i("file")?.let { return file(it)?.let(Target::Note) }
        i("row")?.let { row -> return (if ((message["change"] as? JsonPrimitive)?.booleanOrNull == true) diff?.changeAnchor(row) else diff?.anchor(row))?.let(Target::Note) }
        val lines = (message["lines"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.intOrNull } ?: return null
        return if (lines.size == 2) Target.Note(ReviewAnchor(lines = ReviewLines(lines[0], lines[1]))) else null
    }

    private fun file(index: Int): ReviewAnchor? = diff.let { d -> if (d == null) ReviewAnchor() else d.files.getOrNull(index)?.let { ReviewAnchor(path = it.path) } }

    // ---- to the page

    private class Item(val target: Target, val anchor: ReviewAnchor, val card: ReviewCard?)

    /** Everything but the document itself. [flushes] is the last finished handover of text; [say] translates strings. */
    fun state(flushes: Int, say: (UiText) -> String): String {
        val draft = model.draft
        val items = model.review.cards.map { Item(Target.Card(it.id), it.anchor, it) } +
            draft.notes.map { Item(Target.Note(it.anchor), it.anchor, null) } +
            // a new note lives only in the editor
            listOfNotNull((model.editor?.target as? Target.Note)?.takeIf { draft.note(it.anchor) == null }?.let { Item(it, it.anchor, null) })
        targets = items.associate { key(it.target) to it.target }
        val alert = model.alert
        fun label(button: ReviewModel.Alert.Button, plain: Int) = say(alert?.label.takeIf { alert?.button == button } ?: UiText.of(plain))
        return buildJsonObject {
            // under the last of its lines, on HTML at its own element; what is about the whole file goes on top
            putJsonArray("items") {
                items.sortedWith(compareBy({ diff?.file(it.anchor) ?: 0 }, { (if (diff != null) diff?.row(it.anchor) else if (isHtml) it.anchor.lines?.first else it.anchor.lines?.last) ?: -1 },
                    { if (isHtml) it.anchor.lines?.last ?: -1 else 0 }))
                    .forEach { add(json(it, say)) }
            }
            putJsonObject("bar") {
                put("notes", draft.notes.size)
                put("cards", model.review.cards.size)
                put("unanswered", draft.unanswered(model.review).size)
                put("open", draft.blocking(model.review).size)
                alert?.let { put("alert", if (it.button == ReviewModel.Alert.Button.CANCEL) "cancel" else "submit") }
                model.problem?.let { put("problem", say(it)) }
                put("unsaved", model.unsaved)
                put("saving", model.isSaving)
                put("submit", label(ReviewModel.Alert.Button.SUBMIT, R.string.review_submit))
                put("cancel", label(ReviewModel.Alert.Button.CANCEL, R.string.review_cancel))
                put("away", model.isAway)
                put("whole", whole)
                put("wholeFits", wholeFits)
            }
            model.pause?.let { put("pause", it.name) }
            put("flushes", flushes)
            leave?.let { put("leave", it) }
        }.toString()
    }

    private fun json(item: Item, say: (UiText) -> String) = buildJsonObject {
        val reply = model.shown(item.target)
        val lines = item.anchor.lines
        val old = item.anchor.side == ReviewSide.OLD
        val place = lines?.let { say(UiText.of(when {
            it.first == it.last -> if (old) R.string.review_old_line else R.string.review_line
            else -> if (old) R.string.review_old_lines else R.string.review_lines
        }, it.label)) }
        val row = diff?.row(item.anchor)
        val exact = row != null && diff?.anchor(row) == item.anchor
        put("key", key(item.target))
        put("kind", when (item.card?.kind) {
            ReviewCard.Kind.QUESTION -> "question"; ReviewCard.Kind.REMARK -> "remark"; ReviewCard.Kind.CHANGE -> "change"; null -> "note"
        })
        put("short", when { lines == null -> say(UiText.of(R.string.review_file)); old -> say(UiText.of(R.string.review_old, lines.label)); else -> lines.label })
        // without a row of its own on the page, a place alone does not say which file it is in
        (if (place != null && diff != null && row == null) "${item.anchor.path}, $place" else place)?.let { put("place", it) }
        diff?.let { d ->
            item.anchor.path?.let { put("path", it) }
            put("file", d.file(item.anchor) ?: 0)
            row?.let { put("row", it) }
        }
        lines?.let { putJsonArray("lines") { add(it.first); add(it.last) } }
        put("exact", exact)
        put("text", reply.text)
        put("none", reply.none)
        putJsonArray("picks") { item.card?.options?.forEachIndexed { i, o -> if (o.label in reply.picks) add(i) } }
        put("open", item.card?.let { !model.draft.isAnswered(it) } ?: false)
        put("missing", item.card?.let { it.id in model.missing } ?: false)
        put("hint", say(when {
            item.card?.kind == ReviewCard.Kind.QUESTION -> UiText.of(R.string.review_hint_answer)
            item.card != null -> UiText.of(R.string.review_hint_reply)
            place == null -> UiText.of(if (isHtml) R.string.review_hint_page else R.string.review_hint_file)
            isHtml -> UiText.of(R.string.review_hint_element)
            exact -> UiText.of(R.string.review_hint_line)
            else -> UiText.of(R.string.review_hint_note, place)
        }))
        item.card?.let { put("card", it.id) }
        model.editor?.takeIf { it.target == item.target }?.let {
            putJsonObject("editing") { put("id", it.id); put("text", it.text); put("isNew", it.isNew) }
        }
    }

    companion object {
        private val WEB = setOf("http", "https")
        /** Nothing larger than this is highlighted (agterm `TextPage.maxHighlightBytes`). */
        const val MAX_HIGHLIGHT_BYTES = 256 shl 10

        private fun key(target: Target) = when (target) {
            is Target.Card -> "card ${target.id}"
            is Target.Note -> target.anchor.let { "note ${it.side?.name.orEmpty()} ${it.lines?.label.orEmpty()} ${it.path.orEmpty()}" }
        }

        /** A message from the page; null: not one of its own. */
        fun message(text: String?): JsonObject? = runCatching { Json.parseToJsonElement(text.orEmpty()) as? JsonObject }.getOrNull()

        /** The document as the page lays it out. */
        fun content(review: Review, document: ReviewContent.Document, pictures: ReviewPictures): String = content(review, pictures) {
            if (review.kind == ReviewKind.HTML) return@content html(document)
            val markdown = MarkdownPage.isMarkdown(review.path)
            val text = document.lines.joinToString("\n")
            put("format", if (markdown) "markdown" else "text")
            put("text", text)
            if (!markdown && text.toByteArray().size <= MAX_HIGHLIGHT_BYTES) TextPage.grammar(review.path)?.let { put("language", it) }
        }

        private fun JsonObjectBuilder.html(document: ReviewContent.Document) {
            val nonce = java.util.UUID.randomUUID().toString()
            val page = ReviewHtml(OfflinePage.seal(document.lines.joinToString("\n")), nonce)
            put("format", "html")
            put("text", page.text)
            put("nonce", nonce)
            putJsonArray("anchors") { page.anchors.forEach { add(it.first); add(it.tagEnd); add(it.last ?: 0); add(it.next) } }
        }

        fun content(review: Review, diff: ReviewDiff, pictures: ReviewPictures, say: (UiText) -> String): String = content(review, pictures) {
            put("format", "diff")
            put("text", diff.text)
            putJsonArray("files") {
                diff.files.forEach { file ->
                    add(buildJsonObject {
                        put("path", file.path)
                        put("status", file.status.letter)
                        putJsonArray("facts") { file.facts.forEach { add(say(it)) } }
                        file.language?.let { put("language", it) }
                        put("row", file.row)
                        putJsonArray("numbers") { file.lines.forEach { add(it.old); add(it.new) } }
                        putJsonArray("gaps") { diff.gaps(file).forEach { (after, count) -> add(after); add(count) } }
                        putJsonArray("words") { diff.words(file).forEach { add(it.row); add(it.from); add(it.to) } }
                    })
                }
            }
        }

        private fun content(review: Review, pictures: ReviewPictures, body: JsonObjectBuilder.() -> Unit): String = buildJsonObject {
            body()
            put("strip", false) // the page draws the buttons itself
            putJsonObject("cards") { review.cards.forEach { put(it.id, card(it)) } }
            putPictures("pictures", pictures.cards)
            putPictures("images", pictures.document)
        }.toString()

        private fun card(card: ReviewCard): JsonElement = buildJsonObject {
            put("text", card.text)
            put("multi", card.multi)
            put("options", buildJsonArray {
                card.options.forEach { add(buildJsonObject { put("label", it.label); put("description", it.description); put("recommended", it.recommended) }) }
            })
        }

        private fun JsonObjectBuilder.putPictures(name: String, pictures: Map<String, ByteArray>) = putJsonObject(name) {
            pictures.forEach { (reference, data) -> mime(data)?.let { put(reference, "data:$it;base64," + java.util.Base64.getEncoder().encodeToString(data)) } }
        }

        /** The type of a picture by its first bytes: anything may have been sent. */
        private fun mime(data: ByteArray): String? {
            val head = String(data, 0, minOf(12, data.size), Charsets.ISO_8859_1)
            return when {
                head.startsWith("\u0089PNG\r\n\u001a\n") -> "image/png"
                head.startsWith("\u00ff\u00d8\u00ff") -> "image/jpeg"
                head.startsWith("GIF87a") || head.startsWith("GIF89a") -> "image/gif"
                head.startsWith("RIFF") && head.endsWith("WEBP") -> "image/webp"
                else -> null
            }
        }

        /**
         * An empty page that the scripts fill. The reviewed text is not part of it: that arrives as data, and markdown-it builds the
         * markup without HTML. Only our own scripts with [nonce] run, and there is no network. [words] translates the page's strings.
         */
        fun shell(style: String, theme: String, scripts: List<String>, words: Map<String, String>, nonce: String): String {
            val dictionary = JsonObject(words.mapValues { JsonPrimitive(it.value) }).toString().replace("<", "\\u003c")
            val js = (listOf("const agdroidWords = $dictionary;") + scripts).joinToString("") { "<script nonce=\"$nonce\">$it</script>" }
            return "<!doctype html><html><head><meta charset=\"utf-8\"><meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; " +
                "style-src 'unsafe-inline'; img-src data:; font-src data:; media-src data:; base-uri 'none'; form-action 'none'; script-src 'nonce-$nonce'\">" +
                "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"><style id=\"agterm-theme\">$theme</style><style>$style</style></head>" +
                "<body><div id=\"sheet\"></div>$js</body></html>"
        }
    }
}
