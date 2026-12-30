// Adapted from agdroid (MIT, Copyright (c) 2026 Viktor Usachev). See THIRD_PARTY.md, entry "agdroid: the review core".
package dev.isachivka.agtermremote.pages.review

object MarkdownPage {
    internal fun isMarkdown(path: String) = path.substringAfterLast('.', "").lowercase() in setOf("md", "markdown")
}
