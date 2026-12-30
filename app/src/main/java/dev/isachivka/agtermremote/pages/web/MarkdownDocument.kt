// Adapted from agdroid (MIT, Copyright (c) 2026 Viktor Usachev). See THIRD_PARTY.md, entry "agdroid: HTML pages".
package dev.isachivka.agtermremote.pages.web

import dev.isachivka.agtermremote.pages.review.MarkdownPage.isMarkdown
import dev.isachivka.agtermremote.pages.review.PageServeClient
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.util.Base64
import java.util.UUID

/**
 * A Markdown page as agterm makes it: the text in a hidden element, rendered by markdown-it, highlight.js and
 * render.js, with the pictures of its own folder put in as `data:`.
 */
object MarkdownDocument {
    const val MAX_BYTES = 4 shl 20
    private const val MAX_IMAGE_BYTES = 32 shl 20
    private const val MAX_IMAGES = 256

    data class Image(val reference: String, val path: String)

    /** Reads [path] and its pictures through [fetch] and builds the page. Blocks. */
    fun build(fetch: (String) -> PageServeClient.Response, path: String, assets: (String) -> String, css: String, links: Boolean): String {
        val md = fetch(path).body
        require(md.size <= MAX_BYTES) { "the file is over 4 MB" }
        val text = md.toString(Charsets.UTF_8)
        var total = 0
        val images = imageReferences(text, folderOf(path)).mapNotNull { img ->
            val r = runCatching { fetch(img.path) }.getOrNull() ?: return@mapNotNull null
            if (!r.mimeType.startsWith("image/") || total + r.body.size > MAX_IMAGE_BYTES) return@mapNotNull null
            total += r.body.size
            img.reference to "data:${r.mimeType};base64," + Base64.getEncoder().encodeToString(r.body)
        }
        val scripts = listOf("markdown/markdown-it-14.1.0.min.js", "markdown/highlight-11.11.1.min.js", "markdown/render.js").map(assets)
        return html(text, images, assets("markdown/page.css"), scripts, UUID.randomUUID().toString().replace("-", ""), css, links)
    }

    /** The pictures of `![alt](src)` and `<img src>` in order, only files strictly inside [folder] by their path. */
    fun imageReferences(markdown: String, folder: String): List<Image> {
        val found = mutableListOf<Image>()
        val seen = mutableSetOf<String>()
        val refs = (MD_IMAGE.findAll(markdown) + HTML_IMAGE.findAll(markdown)).map { it.range.first to it.groupValues[1] }.sortedBy { it.first }.map { it.second }
        for (src in refs) {
            val reference = runCatching { URLDecoder.decode(src.replace("+", "%2B"), "UTF-8") }.getOrDefault(src)
            if (!seen.add(reference)) continue
            if (isMarkdown(reference)) continue // the Mac would give it as text
            val path = lexicalPath(reference, folder) ?: continue
            found += Image(reference, path)
            if (found.size >= MAX_IMAGES) break
        }
        return found
    }

    private val MD_IMAGE = Regex("""!\[[^\]]*]\(\s*<?([^)\s>]+)>?(?:\s+["'][^"']*["'])?\s*\)""")
    private val HTML_IMAGE = Regex("""<img\b[^>]*\bsrc\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)

    /** [reference] from [folder], without reading the disk; null when it leaves the folder, is `~`, has a scheme or is empty. */
    fun lexicalPath(reference: String, folder: String): String? {
        if (!folder.startsWith("/") || reference.isEmpty()) return null
        if (reference.startsWith("~") || SCHEME.containsMatchIn(reference)) return null
        val root = normalize(folder)
        val path = normalize(if (reference.startsWith("/")) reference else "$folder/$reference")
        return if (path != root && path.startsWith(if (root == "/") "/" else "$root/")) path else null
    }

    private val SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")

    fun normalize(path: String): String {
        val out = ArrayDeque<String>()
        for (part in path.split('/')) when (part) {
            "", "." -> {}
            ".." -> out.removeLastOrNull()
            else -> out.addLast(part)
        }
        return "/" + out.joinToString("/")
    }

    fun folderOf(path: String) = normalize(path).substringBeforeLast('/').ifEmpty { "/" }

    /** The file a link of the page opens: a `.md` strictly inside [root], or null. The Mac checks the path again when it is read. */
    fun linked(requested: String, root: String): String? {
        if (!requested.startsWith("/") || !isMarkdown(requested)) return null
        return lexicalPath(requested, root)
    }

    /** Only our scripts run, with [nonce], and only `data:` pictures load: whatever the Markdown says, nothing goes to a network. */
    fun html(markdown: String, images: List<Pair<String, String>>, style: String, scripts: List<String>, nonce: String, theme: String, links: Boolean): String {
        val references = JSONObject().apply { images.forEachIndexed { i, (reference, _) -> put(reference, i) } }
        val map = JSONObject().put("uris", JSONArray(images.map { it.second })).put("references", references).toString()
        return "<!doctype html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
            "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; img-src data:; style-src 'unsafe-inline'; script-src 'nonce-$nonce'\">" +
            "<style id=\"agterm-theme\">$theme</style><style>$style</style><style>html { background-color: var(--agterm-background); }</style></head><body>" +
            "<div id=\"agterm-markdown\" hidden data-images=\"${escaped(map)}\"${if (links) " data-links=\"local\"" else ""}>${escaped(markdown)}</div>" +
            "<main id=\"agterm-page\"></main>" + scripts.joinToString("") { "<script nonce=\"$nonce\">$it</script>" } + "</body></html>"
    }

    fun escaped(text: String): String = buildString(text.length) {
        for (c in text) when (c) {
            '&' -> append("&amp;"); '<' -> append("&lt;"); '>' -> append("&gt;")
            '"' -> append("&quot;"); '\'' -> append("&#39;"); else -> append(c)
        }
    }
}

/** The pages this app writes itself around a picture or a text. */
object PlainPages {
    /** The picture across the whole width, in the middle of the window. [src] is served by the page's channel. */
    fun image(src: String, css: String) =
        "<!doctype html><html><head><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"><style id=\"agterm-theme\">$css</style>" +
            "<style>html,body{margin:0;background-color:var(--agterm-background)}img{display:block;width:100%;height:auto}</style></head><body><img src=\"${MarkdownDocument.escaped(src)}\">" +
            "<script>function c(){var i=document.images[0];document.body.style.paddingTop=Math.max(0,(innerHeight-i.offsetHeight)/2)+'px'}" +
            "addEventListener('resize',c);document.images[0].addEventListener('load',c);c()</script></body></html>"

    /** The text with [line] marked and in the middle of the window. */
    fun text(text: String, line: Int?, css: String): String {
        val body = text.split('\n').mapIndexed { i, l -> "<span id=\"L${i + 1}\">${MarkdownDocument.escaped(l)}</span>" }.joinToString("\n")
        val jump = line?.let {
            "<script>var e=document.getElementById('L$it');if(e){e.scrollIntoView({block:'center'});" +
                "e.style.background='color-mix(in srgb, var(--agterm-color-3) 30%, transparent)'}</script>"
        }.orEmpty()
        return "<!doctype html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
            "<style id=\"agterm-theme\">$css</style><style>html{background-color:var(--agterm-background)}body{margin:0;padding:12px}" +
            "pre{margin:0;font:13px/1.45 ui-monospace,monospace;white-space:pre-wrap;overflow-wrap:anywhere}</style></head><body><pre>$body</pre>$jump</body></html>"
    }

    /**
     * A page is not given files: a file input, a drop and a paste of one do nothing. The WebView has no file picker
     * here either, so this is the second layer.
     */
    private const val FILE_GUARD = """(()=>{const stop=e=>{e.preventDefault();e.stopImmediatePropagation()};
const files=e=>!!e.dataTransfer&&Array.from(e.dataTransfer.types||[]).includes('Files');
addEventListener('click',e=>{if(e.composedPath().some(n=>n instanceof HTMLInputElement&&n.type==='file'))stop(e)},true);
for(const t of['dragenter','dragover'])addEventListener(t,e=>{if(files(e))e.stopImmediatePropagation()},true);
addEventListener('drop',e=>{if(files(e))stop(e)},true);
addEventListener('paste',e=>{const i=e.clipboardData?Array.from(e.clipboardData.items):[];if(i.some(x=>x.kind==='file'))stop(e)},true)})();"""

    /** An author's HTML file with the theme, a viewport and [script] before anything of the author's, and without `--js` the policy before them. */
    fun file(html: String, css: String, nonce: String, script: String, noScript: Boolean): String {
        val viewport = if (VIEWPORT.containsMatchIn(html)) "" else "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
        // as a tag too, and the first one: not every version of the WebView applies the header of a response made here
        val policy = if (noScript) "<meta http-equiv=\"Content-Security-Policy\" content=\"${PageBridge.noScriptPolicy(nonce)}\">" else ""
        val tags = "$policy$viewport<style id=\"agterm-theme\">$css</style><script nonce=\"$nonce\">$FILE_GUARD</script>" +
            if (script.isNotEmpty()) "<script nonce=\"$nonce\">$script</script>" else ""
        // After the doctype: a tag before it would turn quirks mode on. Not after <head>, which may stand in a comment.
        val cut = DOCTYPE.find(html)?.let { it.range.last + 1 } ?: 0
        return html.substring(0, cut) + tags + html.substring(cut)
    }

    private val VIEWPORT = Regex("<meta[^>]+name\\s*=\\s*[\"']?viewport", RegexOption.IGNORE_CASE)
    private val DOCTYPE = Regex("^\uFEFF?(?:[\\t\\n\\f\\r ]+|<!--[\\s\\S]*?-->)*<!doctype[^>]*>", RegexOption.IGNORE_CASE)
}
