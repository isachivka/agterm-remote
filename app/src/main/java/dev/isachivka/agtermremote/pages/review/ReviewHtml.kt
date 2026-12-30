// Adapted from agdroid (MIT, Copyright (c) 2026 Viktor Usachev). See THIRD_PARTY.md, entry "agdroid: the review core".
package dev.isachivka.agtermremote.pages.review

/**
 * A reviewed HTML page where every element remembers the lines it came from (agterm `ReviewHtml.swift`). Tags are read the
 * way a browser reads them; nothing else in the page changes, and the frame it sits in decides what it may do.
 */
class ReviewHtml(source: String, private val nonce: String) {
    /**
     * The lines of one start tag: [first] is where it begins, [tagEnd] where the tag itself ends, [last] the line of its end
     * tag (null: there is none), [next] the first tag after the end tag. [last] holds only if the browser closed the element
     * there too: a comment with the nonce, which the page cannot write itself, marks the place.
     */
    class Anchor(val first: Int, val tagEnd: Int, var last: Int? = null, var next: Int = 0)

    val text: String
    val anchors: List<Anchor>

    private val src = source.replace("\r\n", "\n").replace('\r', '\n')
    private val out = StringBuilder(src.length * 5 / 4)
    private val found = mutableListOf<Anchor>()
    private var at = 0
    private var line = 1
    private var copied = 0

    private class Open(val name: String, val anchor: Int?)
    private val open = ArrayDeque<Open>()
    private val openCount = HashMap<String, Int>()
    private fun count(name: String) = openCount[name] ?: 0

    init {
        while (true) {
            val start = src.indexOf('<', at)
            if (start < 0) break
            advance(start)
            step()
        }
        out.append(src, copied, src.length)
        text = out.toString()
        anchors = found
    }

    private fun step() {
        val next = src.getOrNull(at + 1)
        when {
            isLetter(next) -> startTag()
            next == '/' -> if (isLetter(src.getOrNull(at + 2))) endTag() else skip(">")
            next != '!' && next != '?' -> advance(at + 1)
            src.startsWith("<!--", at) -> comment()
            else -> skip(if (src.startsWith("<![CDATA[", at) && isForeign) "]]>" else ">")
        }
    }

    private fun comment() {
        for (short in listOf("<!-->", "<!--->")) if (src.startsWith(short, at)) return advance(at + short.length)
        var end = src.indexOf("--", at + 4)
        while (end >= 0) {
            if (src.startsWith("-->", end)) return advance(end + 3)
            if (src.startsWith("--!>", end)) return advance(end + 4)
            end = src.indexOf("--", end + 1)
        }
        advance(src.length)
    }

    private fun startTag() {
        val first = line
        val name = name(at + 1)
        // a tag that the text ends inside draws nothing
        val tag = tagEnd(at + 1 + name.length) ?: return advance(src.length)
        val foreign = isForeign || name == "svg" || name == "math"
        // a browser does not put the content of a template on the page
        var anchor: Int? = null
        if (name != "template" && count("template") == 0) {
            anchor = found.size
            insert(" $ATTRIBUTE=\"$anchor\"", at + 1 + name.length)
            advance(tag.end)
            found += Anchor(first, line)
        } else advance(tag.end)
        // HTML ignores the slash in `<div/>`, svg does not
        if (name in VOID || (tag.closed && foreign)) return
        open.addLast(Open(name, anchor))
        openCount[name] = count(name) + 1
        if (foreign) return
        if (name == "plaintext") advance(src.length) else if (name in RAW) skipRaw(name)
    }

    private fun endTag() {
        val name = name(at + 2)
        val tag = tagEnd(at + 2 + name.length) ?: return advance(src.length)
        advance(tag.end)
        if (count(name) == 0) return
        while (true) {
            val last = open.lastOrNull() ?: return
            // an end tag inside a template closes nothing outside it
            if (last.name == "template" && name != "template") return
            open.removeLast()
            openCount[last.name] = count(last.name) - 1
            if (last.name != name) continue
            val anchor = last.anchor ?: return
            found[anchor].last = line
            found[anchor].next = found.size
            return insert("<!--$nonce-$anchor-->", at)
        }
    }

    private fun skipRaw(name: String) {
        var end = src.indexOf("</", at)
        while (end >= 0) {
            val after = end + 2 + name.length
            if (src.regionMatches(end + 2, name, 0, name.length, ignoreCase = true) &&
                (after >= src.length || isSpace(src[after]) || src[after] == '/' || src[after] == '>')) return advance(end)
            end = src.indexOf("</", end + 1)
        }
        advance(src.length)
    }

    private class Tag(val end: Int, val closed: Boolean)

    /** Read the tag's attributes: `>` can stand only inside a quoted value. */
    private fun tagEnd(start: Int): Tag? {
        var i = start
        while (i < src.length) {
            when (src[i]) {
                '>' -> return Tag(i + 1, src[i - 1] == '/')
                '/', ' ', '\t', '\n', '\u000c' -> i++
                else -> {
                    // the first character of an attribute is part of its name, even `=` or a quote
                    i++
                    while (i < src.length && !isSpace(src[i]) && src[i] !in "/>=") i++
                    var value = i
                    while (value < src.length && isSpace(src[value])) value++
                    if (src.getOrNull(value) != '=') continue
                    value++
                    while (value < src.length && isSpace(src[value])) value++
                    val quote = src.getOrNull(value) ?: return null
                    if (quote == '"' || quote == '\'') {
                        val close = src.indexOf(quote, value + 1)
                        if (close < 0) return null
                        i = close + 1
                    } else {
                        while (value < src.length && !isSpace(src[value]) && src[value] != '>') value++
                        i = value
                        // a slash at the end of an unquoted value is part of the value
                        if (src.getOrNull(i) == '>') return Tag(i + 1, false)
                    }
                }
            }
        }
        return null
    }

    // inside svg and math the rules are those of xml, except where html may stand again
    private val isForeign: Boolean get() {
        if (count("svg") + count("math") == 0) return false
        for (e in open.asReversed()) when (e.name) {
            "foreignobject", "desc", "title", "annotation-xml" -> return false
            "svg", "math" -> return true
        }
        return false
    }

    private fun name(start: Int): String {
        var end = start
        while (end < src.length && !isSpace(src[end]) && src[end] != '/' && src[end] != '>') end++
        // Latin letters only: in other alphabets the lower case can have another length
        return buildString(end - start) { for (i in start until end) append(if (src[i] in 'A'..'Z') src[i] + 32 else src[i]) }
    }

    private fun skip(past: String) {
        val end = src.indexOf(past, at)
        advance(if (end < 0) src.length else end + past.length)
    }

    private fun advance(end: Int) {
        for (i in at until end) if (src[i] == '\n') line++
        at = end
    }

    private fun insert(mark: String, index: Int) {
        out.append(src, copied, index).append(mark)
        copied = index
    }

    private companion object {
        const val ATTRIBUTE = "data-agterm-anchor"
        val VOID = setOf("area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "source", "track", "wbr")
        val RAW = setOf("script", "style", "textarea", "title", "xmp", "iframe", "noembed", "noframes")
        fun isLetter(c: Char?) = c != null && (c in 'a'..'z' || c in 'A'..'Z')
        fun isSpace(c: Char) = c == ' ' || c == '\t' || c == '\n' || c == '\u000c'
    }
}
