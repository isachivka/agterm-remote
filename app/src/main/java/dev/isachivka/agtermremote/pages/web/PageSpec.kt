// Adapted from agdroid (MIT, Copyright (c) 2026 Viktor Usachev). See THIRD_PARTY.md, entry "agdroid: HTML pages".
package dev.isachivka.agtermremote.pages.web

import org.json.JSONObject
import java.net.IDN

/** What a page shows. A review is not one of these: it has a screen of its own. */
sealed interface PageSource {
    data class Url(val url: String) : PageSource

    /** An address on the Mac's own loopback, which this phone reaches through the bridge. */
    data class Forwarded(val url: String) : PageSource

    /** An HTML file, with whatever agterm lets it read beside it. */
    data class File(val path: String) : PageSource
    data class Markdown(val path: String) : PageSource
    data class Image(val path: String) : PageSource

    /** [line] is the one to open at. */
    data class Text(val path: String, val line: Int?) : PageSource

    /** Something this build cannot draw. */
    data class Other(val kind: String) : PageSource

    companion object {
        fun of(o: JSONObject?): PageSource {
            val kind = o?.keys()?.asSequence()?.firstOrNull() ?: return Other("?")
            val b = o.optJSONObject(kind) ?: return Other(kind)
            val path = b.optString("path")
            return when {
                kind == "url" && b.optString("_0").isNotEmpty() -> Url(b.optString("_0"))
                kind == "forwarded" && PageRules.onTheMac(b.optString("_0")) -> Forwarded(b.optString("_0"))
                path.isEmpty() -> Other(kind)
                kind == "file" -> File(path)
                kind == "markdown" -> Markdown(path)
                kind == "image" -> Image(path)
                kind == "text" -> Text(path, b.optInt("line").takeIf { it > 0 })
                else -> Other(kind)
            }
        }
    }
}

/** How agterm described a page. */
data class PageSpec(
    val source: PageSource,
    val javascript: Boolean = false,
    /** Whether to show back, forward and reload. */
    val navigation: Boolean = false,
    /** Whether a link's page may leave its first site. */
    val browse: Boolean = false,
    val persistent: Boolean = false,
    val backgroundColor: String? = null,
    /** The folder within which a Markdown page's links to other `.md` files open. */
    val linksRoot: String? = null,
) {
    /** The WebView loads a link itself; everything else comes over the page's channel. */
    val usesChannel get() = source !is PageSource.Url && source !is PageSource.Forwarded && source !is PageSource.Other

    companion object {
        fun of(body: JSONObject) = PageSpec(
            source = PageSource.of(body.optJSONObject("source")),
            javascript = body.optBoolean("javascript"),
            navigation = body.optBoolean("navigation"),
            browse = body.optBoolean("browse"),
            persistent = body.optBoolean("persistent"),
            backgroundColor = body.optString("backgroundColor").takeIf { HEX.matches(it) },
            linksRoot = body.optJSONObject("markdownLinks")?.optString("root")?.takeIf { it.startsWith("/") },
        )

        private val HEX = Regex("#[0-9a-fA-F]{6}")
    }
}

/**
 * Where a link's page without `--browse` may go by itself: its own address, with scheme, host and port. The same host
 * with another port is another server. From http to https of the same site is allowed, as ordinary servers answer so.
 */
object PageRules {
    private val WEB = Regex("""^(https?)://([^/?#\\\s]+)""", RegexOption.IGNORE_CASE)
    private val HOST = Regex("""(\[[0-9A-Fa-f:.]+]|[^:]+):?(\d*)""")

    /** Whose site is on the screen. http keeps its scheme, as a warning; a login and a path are not shown. */
    fun site(url: String?): String? {
        val (scheme, host, port) = parts(url ?: return null) ?: return null
        val named = if (port == (if (scheme == "https") 443 else 80)) host else "$host:$port"
        return if (scheme == "https") named else "http://$named"
    }

    fun staysHome(url: String, first: String): Boolean {
        val to = parts(url) ?: return false
        val home = parts(first) ?: return false
        return to == home || (home.first == "http" && to.first == "https" && to.second == home.second && home.third == 80 && to.third == 443)
    }

    /** A page the bridge can connect: plain http on the loopback of the machine that opened it. */
    fun onTheMac(url: String): Boolean = parts(url)?.let { (scheme, host) -> scheme == "http" && host in setOf("127.0.0.1", "localhost", "[::1]") } == true

    /** Whether a request would reach some port of the phone itself. */
    fun onThisPhone(url: String): Boolean {
        // a WebSocket goes where http does, and the WebView has already written out a name such as 127.1
        val host = parts(url.replaceFirst(SOCKET, "http"))?.second?.removeSuffix(".") ?: return false
        return host == "localhost" || host.endsWith(".localhost") || LOOPBACK.matches(host)
    }

    private val SOCKET = Regex("^ws", RegexOption.IGNORE_CASE)
    private val LOOPBACK = Regex("""127(\.\d{1,3}){3}|0\.0\.0\.0|\[::1?]|\[::ffff:(7f[0-9a-f]{2}|0):[0-9a-f]{1,4}]""")

    private fun parts(url: String): Triple<String, String, Int>? {
        // not java.net.URI: it finds no host in names a WebView opens, such as `my_host`
        val (_, scheme, authority) = WEB.find(url)?.groupValues ?: return null
        val (_, name, port) = HOST.matchEntire(authority.substringAfterLast('@'))?.groupValues ?: return null
        val host = if (name.startsWith("[")) name else runCatching { IDN.toASCII(name) }.getOrDefault(name)
        val default = if (scheme.equals("https", ignoreCase = true)) 443 else 80
        return Triple(scheme.lowercase(), host.lowercase(), if (port.isEmpty()) default else port.toIntOrNull() ?: return null)
    }
}
