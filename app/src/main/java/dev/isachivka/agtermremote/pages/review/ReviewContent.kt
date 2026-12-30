// Adapted from agdroid (MIT, Copyright (c) 2026 Viktor Usachev). See THIRD_PARTY.md, entry "agdroid: the review core".
package dev.isachivka.agtermremote.pages.review

/** The reviewed text as places are found in it (agterm `ReviewAnchors.swift`): line numbers of the source, not of the screen. */
sealed interface ReviewContent {
    /** [blocks]: markdown and HTML, where an empty line has nothing to hold. */
    class Document(val lines: List<String>, val blocks: Boolean) : ReviewContent
    class Diff(val patch: ReviewPatch) : ReviewContent

    /** Whether the text has such a place. */
    fun holds(anchor: ReviewAnchor): Boolean {
        val lines = anchor.lines
        if (lines != null && (lines.first < 1 || lines.first > lines.last)) return false
        return when (this) {
            is Document -> when {
                anchor.path != null || anchor.side != null -> false
                lines == null -> true
                lines.last > this.lines.size -> false
                else -> !blocks || this.lines.subList(lines.first - 1, lines.last).any { it.isNotBlank() }
            }
            is Diff -> {
                val files = patch.files.filter { it.path == anchor.path }
                if (lines == null) files.isNotEmpty() && anchor.side == null
                else anchor.side != null && files.any { ReviewPatch.find(it.lines, lines, anchor.side) != null }
            }
        }
    }

    /** The edit as the draft will write it; null: the origin would not accept it. */
    fun check(edit: ReviewEdit, review: Review): ReviewEdit? = when (edit) {
        is ReviewEdit.Note -> edit.takeIf { holds(it.anchor) && !ReviewText.tooLong(it.text) }
        is ReviewEdit.Reply -> review.card(edit.card)?.normalized(edit.reply)?.let { ReviewEdit.Reply(edit.card, it) }
    }

    companion object {
        fun of(text: String, review: Review): ReviewContent = when (review.kind) {
            ReviewKind.DIFF -> Diff(ReviewPatch(text))
            ReviewKind.HTML -> document(text, blocks = true)
            ReviewKind.DOCUMENT -> document(text, blocks = MarkdownPage.isMarkdown(review.path))
        }

        /** Any line break ends a line; the last one does not add a new line. */
        fun document(text: String, blocks: Boolean): Document {
            val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
            return Document(if (lines.size > 1 && lines.last().isEmpty()) lines.dropLast(1) else lines, blocks)
        }
    }
}

/** A patch by files and numbered lines; a hunk's lines are counted by its header, not by how the lines look. */
class ReviewPatch private constructor(private val rows: List<String>, val files: List<File>) {
    /** [kind] as in [DiffPage.kinds]; numbers from 1, 0: the line is not on that side; [row] is the row of the patch from 0. */
    class Line(val kind: Char, val old: Int, val new: Int, val row: Int) {
        fun number(side: ReviewSide) = if (side == ReviewSide.OLD) old else new
    }

    /** [head]: the rows of the header, from `diff` to the first hunk. */
    class File(val path: String, val head: List<String>, val lines: List<Line>) {
        /** A file with a merge conflict: its changes are not in the patch. */
        val unmerged get() = unmerged(head[0]) != null
    }

    constructor(text: String) : this(text.split('\n'))
    private constructor(rows: List<String>) : this(rows, read(rows))

    /** The line without the mark git puts before it. */
    fun content(line: Line) = rows[line.row].drop(1)

    /** The same patch, where files keep only lines within [CONTEXT] of the changes and of the places in [around]. */
    fun view(around: Set<ReviewAnchor>): ReviewPatch = ReviewPatch(rows, files.map { file ->
        val shown = BooleanArray(file.lines.size)
        fun show(at: Int) { for (near in maxOf(0, at - CONTEXT)..minOf(shown.size - 1, at + CONTEXT)) shown[near] = true }
        file.lines.forEachIndexed { i, line -> if (line.kind == '+' || line.kind == '-') show(i) }
        for (anchor in around) if (anchor.path == file.path && anchor.lines != null && anchor.side != null) find(file.lines, anchor.lines, anchor.side)?.forEach(::show)
        file.lines.forEachIndexed { i, line -> if (line.kind == '\\' && i > 0) shown[i] = shown[i - 1] }
        File(file.path, file.head, file.lines.filterIndexed { i, _ -> shown[i] })
    })

    companion object {
        private const val CONTEXT = 3
        private const val UNMERGED = "* Unmerged path "
        private const val MAX_HEADER = 64
        private val HUNK = Regex("^@@ -(\\d+)(?:,\\d+)? \\+(\\d+)(?:,\\d+)? @@")

        /** Where among [lines] the lines of [range] are; null: some are missing or not in a row. */
        fun find(lines: List<Line>, range: ReviewLines, side: ReviewSide): List<Int>? {
            val found = mutableListOf<Int>()
            lines.forEachIndexed { i, line ->
                val next = range.first + found.size
                val number = line.number(side)
                if (number < next) return@forEachIndexed
                if (number != next) return null
                found += i
                if (number == range.last) return found
            }
            return null
        }

        private fun unmerged(row: String): String? {
            if (row.startsWith(UNMERGED)) return row.substring(UNMERGED.length)
            val mark = listOf("diff --cc ", "diff --combined ").firstOrNull(row::startsWith) ?: return null
            return DiffPage.headerPath("--- " + row.substring(mark.length))
        }

        private fun read(rows: List<String>): List<File> {
            val kinds = DiffPage.kinds(rows)
            val found = mutableListOf<File>()
            var header = -1
            var lines = mutableListOf<Line>()
            fun close(end: Int) {
                if (header < 0) return
                // the path comes from the header of the file: the lines themselves may hold another patch
                val head = rows.subList(header, (lines.firstOrNull()?.row ?: end).coerceAtMost(header + MAX_HEADER))
                found += File(unmerged(head[0]) ?: DiffPage.sections(head.joinToString("\n")).firstOrNull()?.path.orEmpty(), head, lines)
            }
            var old = 0; var new = 0
            rows.forEachIndexed { i, row ->
                when (val kind = kinds[i]) {
                    'h' -> if (row.startsWith("diff ") || row.startsWith(UNMERGED)) {
                        close(i); header = i; lines = mutableListOf()
                    } else HUNK.find(row)?.let { old = it.groupValues[1].toIntOrNull() ?: 0; new = it.groupValues[2].toIntOrNull() ?: 0 }
                    '\\' -> lines += Line(kind, 0, 0, i)
                    else -> lines += Line(kind, if (kind == '+') 0 else old++, if (kind == '-') 0 else new++, i)
                }
            }
            close(rows.size)
            return found
        }
    }
}
