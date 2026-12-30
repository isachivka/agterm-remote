// Adapted from agdroid (MIT, Copyright (c) 2026 Viktor Usachev). See THIRD_PARTY.md, entry "agdroid: the review core".
package dev.isachivka.agtermremote.pages.review

/**
 * Reads a patch for a text page (like iOS `TextPage.diffSections` and `diffRows`/`changeBlocks` in `text.js`):
 * the kind of every line and the files of the patch.
 */
object DiffPage {
    /** The kind of a line: ' ' is a hunk's context, '-' / '+' a change, '\\' "No newline", 'h' a header outside a hunk. */
    fun kinds(lines: List<String>): CharArray {
        var old = 0; var added = 0
        return CharArray(lines.size) { i ->
            val row = lines[i]
            if (old > 0 || added > 0) {
                if (row.startsWith("\\")) return@CharArray '\\'
                val kind = if (row.startsWith("-") || row.startsWith("+")) row[0] else ' '
                if (kind != '+') old -= 1
                if (kind != '-') added -= 1
                if (old <= 0 && added <= 0) { old = 0; added = 0 }
                kind
            } else {
                hunkCounts(row)?.let { (o, a) -> old = o; added = a }
                'h'
            }
        }
    }

    data class Section(val path: String, val line: Int)

    /** The files of the patch in order, each from the row of its header (from 0). */
    fun sections(text: String): List<Section> {
        val rows = text.replace("\r\n", "\n").replace('\r', '\n').split('\n').map(::stripEscapes)
        val out = mutableListOf<Section>()
        var open: Pair<Int, Boolean>? = null
        var old = 0; var added = 0
        var i = 0
        while (i < rows.size) {
            val row = rows[i]
            if (old > 0 || added > 0) {
                if (!row.startsWith("\\")) {
                    if (!row.startsWith("+")) old -= 1
                    if (!row.startsWith("-")) added -= 1
                    if (old <= 0 && added <= 0) { old = 0; added = 0 }
                }
                i++; continue
            }
            when {
                row.startsWith("diff --git ") -> {
                    val (from, to) = gitPaths(row.substring(11))
                    val prefixed = from.startsWith("a/") && to.startsWith("b/")
                    out += Section(if (prefixed) to.substring(2) else to, i)
                    open = out.size - 1 to prefixed
                }
                row.startsWith("diff ") -> open = null
                row.startsWith("--- ") && i + 1 < rows.size && rows[i + 1].startsWith("+++ ") -> {
                    val from = headerPath(row); val to = headerPath(rows[i + 1])
                    var path = if (to == "/dev/null") from else to
                    val o = open
                    if (o != null) {
                        if (o.second && (path.startsWith("a/") || path.startsWith("b/"))) path = path.substring(2)
                        out[o.first] = Section(path, out[o.first].line)
                    } else out += Section(path, i)
                    open = null
                    i++
                }
                else -> hunkCounts(row)?.let { (o, a) -> old = o; added = a }
            }
            i++
        }
        return out
    }

    private val HUNK = Regex("^@@ -\\d+(?:,(\\d+))? \\+\\d+(?:,(\\d+))? @@")
    private fun hunkCounts(row: String): Pair<Int, Int>? = HUNK.find(row)?.let {
        (it.groupValues[1].toIntOrNull() ?: 1) to (it.groupValues[2].toIntOrNull() ?: 1)
    }

    internal fun headerPath(row: String): String {
        val path = row.substring(4).substringBefore('\t')
        return if (path.startsWith("\"")) unquoted(path).first else path
    }

    private fun gitPaths(rest: String): Pair<String, String> {
        if (rest.startsWith("\"")) {
            val (first, end) = unquoted(rest)
            val tail = rest.substring(end).trimStart(' ')
            return first to (if (tail.startsWith("\"")) unquoted(tail).first else tail)
        }
        val q = rest.lastIndexOf(" \"")
        if (q >= 0) return rest.substring(0, q) to unquoted(rest.substring(q + 1)).first
        if (rest.length % 2 == 1 && rest[rest.length / 2] == ' ') {
            val from = rest.substring(0, rest.length / 2); val to = rest.substring(rest.length / 2 + 1)
            val prefixed = from.startsWith("a/") && to.startsWith("b/")
            if (from == to || (prefixed && from.substring(2) == to.substring(2))) return from to to
        }
        if (rest.startsWith("a/")) rest.lastIndexOf(" b/").takeIf { it >= 0 }?.let { return rest.substring(0, it) to rest.substring(it + 1) }
        val sp = rest.indexOf(' ')
        return if (sp < 0) rest to rest else rest.substring(0, sp) to rest.substring(sp + 1)
    }

    /** A quoted path as git writes it (octal UTF-8 bytes), and where the closing quote ends. */
    private fun unquoted(q: String): Pair<String, Int> {
        val bytes = java.io.ByteArrayOutputStream()
        var i = 1
        while (i < q.length) {
            val c = q[i++]
            if (c == '"') return bytes.toString(Charsets.UTF_8.name()) to i
            if (c != '\\' || i >= q.length) { bytes.write(c.toString().toByteArray()); continue }
            val e = q[i++]
            val oct = e.toString() + q.substring(i, minOf(i + 2, q.length))
            if (oct.length == 3 && oct.all { it in '0'..'7' }) { bytes.write(oct.toInt(8)); i += 2; continue }
            val named = mapOf('n' to 0x0A, 't' to 0x09, 'r' to 0x0D, 'a' to 0x07, 'b' to 0x08, 'f' to 0x0C, 'v' to 0x0B)
            named[e]?.let { bytes.write(it) } ?: bytes.write(e.toString().toByteArray())
        }
        return bytes.toString(Charsets.UTF_8.name()) to q.length
    }

    private val ESC = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]")
    fun stripEscapes(s: String) = s.replace(ESC, "")
}
