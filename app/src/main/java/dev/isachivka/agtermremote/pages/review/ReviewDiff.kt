// Adapted from agdroid (MIT, Copyright (c) 2026 Viktor Usachev). See THIRD_PARTY.md, entry "agdroid: the review core".
package dev.isachivka.agtermremote.pages.review

import dev.isachivka.agtermremote.R

/**
 * A review's patch as the page draws it (agterm `ReviewDiff.swift`): only the lines of files, one file after another; git's
 * headers and marks are not in [text]. A row of the page is the number of a line of [text], from 0.
 */
class ReviewDiff(private val patch: ReviewPatch) {
    enum class Status(val letter: String) { ADDED("A"), DELETED("D"), MODIFIED("M"), RENAMED("R") }

    /** [facts]: what git says about the file besides its lines; [row]: its first row on the page. */
    class File(val path: String, val status: Status, val facts: List<UiText>, val language: String?, val row: Int, val lines: List<ReviewPatch.Line>)

    val files: List<File>
    val text: String

    init {
        val text = StringBuilder()
        var row = 0
        files = patch.files.map { file ->
            val lines = file.lines.filter { it.kind != '\\' }
            // which lines have no line break at the end
            val open = file.lines.zipWithNext().filter { (_, next) -> next.kind == '\\' }.map { (line, _) -> line.kind }.toSet()
            lines.forEach { text.append(patch.content(it)).append('\n') }
            val (status, facts) = facts(file, open)
            val small = lines.sumOf { patch.content(it).length } <= ReviewPage.MAX_HIGHLIGHT_BYTES
            File(file.path, status, facts, if (small) TextPage.grammar(file.path) else null, row, lines).also { row += lines.size }
        }
        this.text = text.toString()
    }

    private fun facts(file: ReviewPatch.File, open: Set<Char>): Pair<Status, List<UiText>> {
        if (file.unmerged) return Status.MODIFIED to listOf(UiText.of(R.string.review_fact_unmerged))
        var status = Status.MODIFIED
        val facts = mutableListOf<UiText>()
        var mode = ""
        for (row in file.head.drop(1)) {
            fun rest(prefix: String) = if (row.startsWith(prefix)) row.substring(prefix.length) else null
            if (rest("new file mode ") != null) status = Status.ADDED
            if (rest("deleted file mode ") != null) status = Status.DELETED
            rest("old mode ")?.let { mode = it }
            rest("new mode ")?.let { facts += UiText.of(R.string.review_fact_mode, mode, it) }
            rest("rename from ")?.let { status = Status.RENAMED; facts += UiText.of(R.string.review_fact_renamed, it) }
            rest("copy from ")?.let { status = Status.ADDED; facts += UiText.of(R.string.review_fact_copied, it) }
            if (rest("Binary files ") != null || rest("GIT binary patch") != null) facts += UiText.of(R.string.review_fact_binary)
        }
        if (open == setOf('-') && status != Status.DELETED) facts += UiText.of(R.string.review_fact_break_added)
        if (open == setOf('+')) facts += UiText.of(if (status == Status.ADDED) R.string.review_fact_no_break else R.string.review_fact_break_removed)
        return status to facts
    }

    // ---- places

    private fun find(row: Int): Pair<File, Int>? = files.firstOrNull { row in it.row until it.row + it.lines.size }?.let { it to row - it.row }

    /** The place of a note on a row: a removed line counts by the old file, any other by the new one. */
    fun anchor(row: Int): ReviewAnchor? = find(row)?.let { (file, at) -> anchor(file, at, at) }

    /** All added or removed lines in a row around [row]; null: the line was not changed. */
    fun changeAnchor(row: Int): ReviewAnchor? {
        val (file, at) = find(row) ?: return null
        val lines = file.lines
        if (lines[at].kind == ' ') return null
        fun joined(a: Int, b: Int) = lines[a].kind == lines[b].kind && maxOf(lines[a].old, lines[a].new) + 1 == maxOf(lines[b].old, lines[b].new)
        var first = at
        var last = at
        while (first > 0 && joined(first - 1, first)) first--
        while (last + 1 < lines.size && joined(last, last + 1)) last++
        return anchor(file, first, last)
    }

    private fun anchor(file: File, first: Int, last: Int): ReviewAnchor {
        val side = if (file.lines[first].kind == '-') ReviewSide.OLD else ReviewSide.NEW
        return ReviewAnchor(file.path, side, ReviewLines(file.lines[first].number(side), file.lines[last].number(side)))
    }

    /** The file of a place, null: there is none. Git prints a path that changed its type twice: the one that has the lines is taken. */
    fun file(anchor: ReviewAnchor): Int? {
        if (anchor.path == null) return 0
        val same = files.indices.filter { files[it].path == anchor.path }
        return same.firstOrNull { lines(files[it], anchor) != null } ?: same.firstOrNull()
    }

    /** The last row of a place; null: it is about the whole file, or its lines are not on the page. */
    fun row(anchor: ReviewAnchor): Int? {
        val file = files[file(anchor) ?: return null]
        return lines(file, anchor)?.let { file.row + it.last() }
    }

    private fun lines(file: File, anchor: ReviewAnchor) = anchor.lines?.let { ReviewPatch.find(file.lines, it, anchor.side ?: ReviewSide.NEW) }

    // ---- gaps and words

    /** Where the patch lacks lines of the file: the row above the gap (-1: it is at the start) and how many are missing. */
    fun gaps(file: File): List<Pair<Int, Int>> {
        var old = 0
        var new = 0
        val gaps = mutableListOf<Pair<Int, Int>>()
        file.lines.forEachIndexed { i, line ->
            val lacking = maxOf(line.new - new, line.old - old, 1) - 1
            if (lacking > 0) gaps += (if (i == 0) -1 else file.row + i - 1) to lacking
            old = maxOf(old, line.old)
            new = maxOf(new, line.new)
        }
        return gaps
    }

    /** The changed part of a line: the row of the page and the position in it. */
    data class Word(val row: Int, val from: Int, val to: Int)

    /** How removed lines differ from the ones added in their place. */
    fun words(file: File): List<Word> {
        val found = mutableListOf<Word>()
        val lines = file.lines
        var i = 0
        while (i < lines.size) {
            if (lines[i].kind != '-') { i++; continue }
            val removed = i
            while (i < lines.size && lines[i].kind == '-') i++
            val added = i
            while (i < lines.size && lines[i].kind == '+') i++
            for (step in 0 until minOf(added - removed, i - added)) {
                val (old, new) = wordDiff(patch.content(lines[removed + step]), patch.content(lines[added + step])) ?: continue
                old.mapTo(found) { Word(file.row + removed + step, it.first, it.last + 1) }
                new.mapTo(found) { Word(file.row + added + step, it.first, it.last + 1) }
            }
        }
        return found
    }

    companion object {
        private const val MAX_TOKENS = 400

        /** null: the lines are too long, or have too little in common for one to have become the other. */
        internal fun wordDiff(old: String, new: String): Pair<List<IntRange>, List<IntRange>>? {
            val left = tokens(old)
            val right = tokens(new)
            if (left.size > MAX_TOKENS || right.size > MAX_TOKENS) return null
            val a = left.map(old::substring)
            val b = right.map(new::substring)
            val common = Array(a.size + 1) { IntArray(b.size + 1) }
            for (i in a.indices.reversed()) for (j in b.indices.reversed())
                common[i][j] = if (a[i] == b[j]) common[i + 1][j + 1] + 1 else maxOf(common[i + 1][j], common[i][j + 1])
            val keptLeft = BooleanArray(a.size)
            val keptRight = BooleanArray(b.size)
            var kept = 0
            var i = 0
            var j = 0
            while (i < a.size && j < b.size) when {
                a[i] == b[j] -> { keptLeft[i] = true; keptRight[j] = true; kept += a[i].length; i++; j++ }
                common[i + 1][j] >= common[i][j + 1] -> i++
                else -> j++
            }
            if (kept == 0 || kept * 2 < minOf(old.length, new.length)) return null
            fun changed(tokens: List<IntRange>, texts: List<String>, kept: BooleanArray): List<IntRange> {
                val out = mutableListOf<IntRange>()
                tokens.forEachIndexed { n, range ->
                    if (kept[n] || texts[n].isBlank()) return@forEachIndexed
                    if (out.lastOrNull()?.last == range.first - 1) out[out.size - 1] = out.last().first..range.last else out += range
                }
                return out
            }
            return changed(left, a, keptLeft) to changed(right, b, keptRight)
        }

        // a word, a run of spaces or any one other character; combining marks go with their letter
        private fun tokens(line: String): List<IntRange> {
            fun kind(at: Int): Int {
                val c = line.codePointAt(at)
                return if (Character.isLetterOrDigit(c) || c == '_'.code) 0 else if (Character.isWhitespace(c)) 1 else 2
            }
            fun joins(at: Int) = when (Character.getType(line.codePointAt(at)).toByte()) {
                Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK, Character.FORMAT -> true
                else -> false
            }
            val out = mutableListOf<IntRange>()
            var start = 0
            while (start < line.length) {
                val own = kind(start)
                var end = start + Character.charCount(line.codePointAt(start))
                while (end < line.length && (joins(end) || (own != 2 && kind(end) == own))) end += Character.charCount(line.codePointAt(end))
                out += start until end
                start = end
            }
            return out
        }
    }
}
