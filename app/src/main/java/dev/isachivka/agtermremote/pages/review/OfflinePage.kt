// Adapted from agdroid (MIT, Copyright (c) 2026 Viktor Usachev). See THIRD_PARTY.md, entry "agdroid: the review core".
package dev.isachivka.agtermremote.pages.review

/** HTML that terminal output named or that was sent for review: no scripts and no network (iOS `DocumentPage`, `DocumentRules`). */
object OfflinePage {
    private val TAGS = Regex("<(link|iframe|meta)(?=[\\t\\n\\f\\r />])", RegexOption.IGNORE_CASE)

    /**
     * WebView acts on `preconnect` and `dns-prefetch` hints past the policy, `blockNetworkLoads` and the interceptor. So `link`
     * becomes an empty `meta`: a `rel` of our own would not help, Chromium's preloader reads a repeated attribute too. For the rest
     * the page is built from the first of equal attributes, and ours goes right after the name. The search is plain text: a parser
     * that disagreed with the browser's would miss a tag. A nested frame is emptied whole: its text may be encoded.
     */
    fun seal(html: String): String = TAGS.replace(html) { if (it.groupValues[1].equals("iframe", ignoreCase = true)) "<iframe srcdoc=&#32; " else "<meta http-equiv=x " }
}
