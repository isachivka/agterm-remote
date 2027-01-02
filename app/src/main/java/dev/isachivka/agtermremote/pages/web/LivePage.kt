// Adapted from agdroid (MIT, Copyright (c) 2026 Viktor Usachev). See THIRD_PARTY.md, entry "agdroid: HTML pages".
package dev.isachivka.agtermremote.pages.web

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.DragEvent
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.ServiceWorkerClient
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.graphics.toColorInt
import androidx.webkit.Profile
import androidx.webkit.ScriptHandler
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import dev.isachivka.agtermremote.R
import dev.isachivka.agtermremote.agterm.SessionLink
import dev.isachivka.agtermremote.agterm.copyFor
import dev.isachivka.agtermremote.pages.PageSocket
import dev.isachivka.agtermremote.pages.review.PageColors
import dev.isachivka.agtermremote.pages.review.PageOrigin
import dev.isachivka.agtermremote.pages.review.PageServeClient
import dev.isachivka.agtermremote.pages.review.UiText
import dev.isachivka.agtermremote.pages.review.WebLoad
import dev.isachivka.agtermremote.pages.review.fillParent
import dev.isachivka.agtermremote.pages.review.forbidden
import dev.isachivka.agtermremote.pages.review.webTheme
import dev.isachivka.agtermremote.wire.WireException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.UUID
import kotlin.concurrent.thread

/** A page's request for files of this phone. */
class FileChoice(val answer: ValueCallback<Array<Uri>?>) {
    /** The system's picker is open, and a screen made anew must not open another. */
    var asked = false
}

/**
 * One page of the Mac in a WebView: a link, an HTML file, a picture, Markdown or a text.
 *
 * It lives as long as the page is on this phone and not as long as a screen, so turning the phone over keeps what was
 * typed into the page and where its scripts were. [attach] and [detach] give it the activity of the moment.
 *
 * What the WebView may do is decided here. Files of the Mac arrive only through [fetch], under a host that exists
 * nowhere; the phone's own files are closed, but for those the owner chooses for a page of the Mac; and [bridge] is given
 * only to an HTML file's main frame.
 */
class LivePage(
    private val app: Context,
    private val page: String,
    val spec: PageSpec,
    /** One file from the Mac. Blocks. */
    private val fetch: (String) -> PageServeClient.Response,
    /** One request of the page to agterm, and its reply. Blocks. */
    private val bridge: (String) -> String,
    /** A connection to the server of a page on the Mac's own loopback. Blocks. */
    private val dial: () -> PageSocket,
    private var colors: PageColors,
    private val onLoad: (WebLoad) -> Unit,
) {
    var web by mutableStateOf<WebView?>(null); private set
    var loading by mutableStateOf(true); private set
    var error by mutableStateOf<UiText?>(null); private set
    var canBack by mutableStateOf(false); private set
    var canForward by mutableStateOf(false); private set

    /** The page's own title and, for a link, whose site is shown. */
    var heading by mutableStateOf<String?>(null); private set
    var site by mutableStateOf<String?>(null); private set

    /** A link the owner tapped that leads out of the page. */
    var outside by mutableStateOf<Uri?>(null)

    /** A session of the Mac whose link the owner tapped. */
    var session by mutableStateOf<SessionLink?>(null)

    /** The page waits while the owner chooses files for it. */
    var choosing by mutableStateOf<FileChoice?>(null); private set

    /** A page of this load was shown, so a refused navigation leaves it on the screen. */
    private var shown = false

    private val context = MutableContextWrapper(app)
    private val themed = ContextThemeWrapper(context, webTheme(colors.dark))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var loader: Job? = null
    private var themeScript: ScriptHandler? = null
    private val origin = PageOrigin.host(page)

    /** Not without profiles: another page would be given the cookie that opens the door. */
    private val door = (spec.source as? PageSource.Forwarded)?.takeIf { PageProfiles.supported }?.let { LocalDoor(it.url, dial) }
    private var profile: Profile? = null
    private val home = (spec.source as? PageSource.Url)?.url ?: door?.url
    private val nonce = UUID.randomUUID().toString().replace("-", "")
    private val bridged = spec.source is PageSource.File && WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
    private val noScript = spec.source is PageSource.File && !spec.javascript

    /** A Markdown page with links is navigated for real, so its history is the WebView's. */
    private val linked = (spec.source as? PageSource.Markdown)?.takeIf { spec.linksRoot != null }
    private val navigable = home != null || spec.source is PageSource.File || linked != null

    init { load() }

    // ---- what the screen and the Mac ask for

    /** Starts the page over from its first address. */
    fun load() {
        loader?.cancel()
        error = null
        loading = true
        shown = false
        onLoad(WebLoad("loading"))
        if (spec.source is PageSource.Forwarded && door == null) return fail(UiText.of(R.string.page_needs_webview))
        val view = web ?: newWeb().also { web = it }
        val base = "https://$origin/"
        val css = colors.css(styled = home == null)
        loader = scope.launch {
            try {
                when (val s = spec.source) {
                    is PageSource.Url -> view.loadUrl(s.url)
                    is PageSource.File -> view.loadUrl(PageOrigin.url(page, s.path))
                    is PageSource.Markdown ->
                        if (linked != null) view.loadUrl(PageOrigin.url(page, s.path))
                        else view.loadDataWithBaseURL(base, withContext(Dispatchers.IO) { MarkdownDocument.build(fetch, s.path, ::asset, css, links = false) }, "text/html", "utf-8", null)
                    // the picture itself comes through the interception: as `data:` a large one would be held three times over
                    is PageSource.Image -> view.loadDataWithBaseURL(base, PlainPages.image(PageOrigin.url(page, s.path), css), "text/html", "utf-8", null)
                    is PageSource.Text -> {
                        val html = withContext(Dispatchers.IO) {
                            val text = fetch(s.path).body
                            require(text.size <= MarkdownDocument.MAX_BYTES) { "the file is over 4 MB" }
                            PlainPages.text(text.toString(Charsets.UTF_8), s.line, css)
                        }
                        view.loadDataWithBaseURL(base, html, "text/html", "utf-8", null)
                    }
                    is PageSource.Forwarded -> enter(view, door!!)
                    is PageSource.Other -> Unit
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(UiText.of(R.string.page_failed_because, e.message ?: e.toString()))
            }
        }
    }

    /** Loads the page through [door], once the store has the cookie. */
    private fun enter(view: WebView, door: LocalDoor) =
        profile!!.cookieManager.setCookie(door.url, door.cookie) { if (web === view) view.loadUrl(door.url) }

    /** Loads what is shown now. */
    fun reload() {
        val view = web
        if (view != null && navigable && error == null) view.reload() else load()
    }

    fun back() { web?.takeIf { it.canGoBack() }?.goBack() }
    fun forward() { web?.takeIf { it.canGoForward() }?.goForward() }

    /** The theme changed. The page keeps its place and what was typed: only its colours are replaced. */
    fun wear(next: PageColors) {
        if (next == colors) return
        colors = next
        val view = web ?: return
        paint(view)
        themed.setTheme(webTheme(next.dark))
        view.dispatchConfigurationChanged(view.resources.configuration) // the WebView reads its context's theme only here
        val css = JSONObject.quote(next.css(styled = home == null))
        if (view.settings.javaScriptEnabled) view.evaluateJavascript("(()=>{const s=document.getElementById('agterm-theme');if(s)s.textContent=$css})()", null)
    }

    fun attach(activity: Context) {
        context.baseContext = activity
        (web?.parent as? ViewGroup)?.removeView(web)
    }

    fun detach() {
        (web?.parent as? ViewGroup)?.removeView(web)
        context.baseContext = app
    }

    /** What the owner chose, or nothing. Answered once: without an answer the WebView asks no more, and a second one breaks it. */
    fun chosen(files: List<Uri>) {
        val asked = choosing ?: return
        choosing = null
        ChoosingService.stop(app)
        asked.answer.onReceiveValue(files.toTypedArray().takeIf { it.isNotEmpty() })
    }

    /** The page is not on this phone any more. */
    fun close() {
        scope.cancel()
        chosen(emptyList())
        detach()
        web?.destroy()
        web = null
        door?.let {
            it.close()
            profile?.cookieManager?.setCookie(it.url, it.noCookie)
        }
        if (!spec.persistent) PageProfiles.drop(page)
    }

    // ---- the WebView

    private fun asset(name: String) = app.assets.open(name).bufferedReader().use { it.readText() }

    private fun fail(why: UiText, address: String? = null) {
        error = why
        loading = false
        onLoad(WebLoad("failed", error = why.get(app), address = address, canGoBack = canBack, canGoForward = canForward))
    }

    private fun allowed(url: String) = home != null && !astray(url) && (spec.browse || PageRules.staysHome(url, home))

    /**
     * A page of the Mac's loopback asks for another port of the phone. On the Mac it would reach a neighbour there; here
     * some app would answer, and be given the cookie that opens [door], since a cookie does not tell ports apart.
     */
    private fun astray(url: String) = door != null && PageRules.onThisPhone(url) && !PageRules.staysHome(url, door.url)

    private fun paint(view: WebView) {
        view.setBackgroundColor(colors.background.toColorInt())
        themeScript?.remove()
        // a link's page gets the theme's variables before its own scripts run
        themeScript = if (home != null && spec.javascript && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT))
            WebViewCompat.addDocumentStartJavaScript(view, themeScript(colors.css(styled = false)), setOf("*")) else null
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun newWeb() = WebView(themed).apply {
        layoutParams = fillParent()
        profile = PageProfiles.attach(this, page, spec.persistent, (spec.source as? PageSource.Forwarded)?.let { PageRules.site(it.url) })
        // what a service worker asks for is not told to the web view's own client
        if (door != null) profile?.serviceWorkerController?.setServiceWorkerClient(object : ServiceWorkerClient() {
            override fun shouldInterceptRequest(request: WebResourceRequest) = forbidden().takeIf { astray(request.url.toString()) }
        })
        // Markdown, text and a picture run this app's scripts only. An HTML file without --js runs only the bridge's:
        // PageBridge.noScriptPolicy holds its own ones.
        settings.javaScriptEnabled = if (home != null) spec.javascript else true
        settings.domStorageEnabled = spec.javascript
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.builtInZoomControls = true // to pinch; the buttons are off
        settings.displayZoomControls = false
        runCatching { settings.isAlgorithmicDarkeningAllowed = false }
        paint(this)
        // only text may be dragged in from outside
        setOnDragListener { _, e ->
            e.action == DragEvent.ACTION_DRAG_STARTED && e.clipDescription?.let { d ->
                (0 until d.mimeTypeCount).any { !d.getMimeType(it).startsWith("text/") }
            } == true
        }
        if (spec.javascript) webChromeClient = Chrome()
        webViewClient = Client()
        if (bridged) WebViewCompat.addWebMessageListener(this, PageBridge.LISTENER, setOf("https://$origin")) { _, message, _, mainFrame, reply ->
            // data throws for bytes, which a script may send too
            if (message.type != WebMessageCompat.TYPE_STRING) return@addWebMessageListener
            val o = try { JSONObject(message.data.orEmpty()) } catch (_: JSONException) { return@addWebMessageListener }
            val id = o.optInt("id", -1).takeIf { it >= 0 } ?: return@addWebMessageListener
            // not view.post: out of a window it waits until the page is shown
            fun answer(text: String) { main.post { runCatching { reply.postMessage(text) } } }
            val body = o.optJSONObject("body")
            when {
                !mainFrame -> answer(PageBridge.refusal(id, "requests from frames are refused"))
                body == null -> answer(PageBridge.refusal(id, "invalid request"))
                // An answer may wait for a person, so each request has a thread and not a place in a pool.
                else -> thread(name = "page-bridge", isDaemon = true) {
                    answer(try { PageBridge.answer(id, bridge(body.toString())) } catch (e: Exception) { PageBridge.refusal(id, e.message ?: "request failed") })
                }
            }
        }
    }

    /** Shows alert, confirm and prompt as the plain one does, and says no to the camera and the location. */
    private inner class Chrome : WebChromeClient() {
        /** Only a page of the Mac itself may ask for files, and only while its own server is on the screen. The WebView asks after a tap. */
        override fun onShowFileChooser(view: WebView, answer: ValueCallback<Array<Uri>?>, params: FileChooserParams): Boolean {
            if (door == null || !PageRules.staysHome(view.url.orEmpty(), door.url)) return false
            chosen(emptyList())
            choosing = FileChoice(answer)
            ChoosingService.start(app)
            return true
        }
    }

    private inner class Client : WebViewClient() {
        /** The WebView tells of a refusal before it tells that the same page started, which must not wipe the refusal. */
        private var refused: String? = null

        private fun refuse(url: String) { if (!shown) main.post { fail(UiText.of(R.string.page_leads_away), address(url)) } }

        // without true the system ends the whole app
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail?): Boolean {
            if (web === view) {
                (view.parent as? ViewGroup)?.removeView(view)
                web = null
                themeScript = null
                canBack = false
                canForward = false
                fail(UiText.of(R.string.page_stopped))
                view.destroy()
            }
            return true
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val url = request.url
            // the WebView tells of its own loadDataWithBaseURL like this too: an answer here would leave the page empty
            if (url.scheme == "data") return null
            if (url.host != origin) {
                // Markdown and a text come from somebody's output, and a picture needs nothing else
                if (home == null && spec.source !is PageSource.File) return forbidden()
                // shouldOverrideUrlLoading does not see a form being posted. On 204 the WebView stays where it is.
                if (request.isForMainFrame && !allowed(url.toString())) {
                    main.post { refuse(url.toString()) }
                    return response(204, "No Content", "text/plain", ByteArray(0))
                }
                return forbidden().takeIf { astray(url.toString()) }
            }
            val path = url.path ?: return null
            return try {
                when (val s = spec.source) {
                    is PageSource.File -> file(path, request.isForMainFrame)
                    is PageSource.Markdown -> linkedMarkdown(path, request.isForMainFrame)
                    // not favicon.ico, which the WebView asks for by itself
                    is PageSource.Image -> if (path == s.path) fetch(path).let { response(200, "OK", it.mimeType, it.body) } else notFound("")
                    else -> notFound("")
                }
            } catch (e: Exception) {
                if ((spec.source as? PageSource.Image)?.path == path) main.post { fail(UiText.of(R.string.page_failed_because, e.message ?: e.toString())) }
                notFound(e.message.orEmpty())
            }
        }

        private fun file(path: String, mainFrame: Boolean): WebResourceResponse {
            val r = fetch(path)
            val html = r.mimeType.substringBefore(';').trim() == "text/html"
            val body = if (html && mainFrame)
                PlainPages.file(r.body.toString(Charsets.UTF_8), colors.css(styled = true), nonce, if (bridged) PageBridge.script(spec.javascript) else "", noScript).toByteArray()
            else r.body
            return response(200, "OK", r.mimeType, body, if (noScript) mapOf("Content-Security-Policy" to PageBridge.noScriptPolicy(nonce)) else emptyMap())
        }

        private fun linkedMarkdown(path: String, mainFrame: Boolean): WebResourceResponse {
            val file = target(path)
            if (!mainFrame || file == null) return notFound("not a linked markdown file")
            val html = MarkdownDocument.build(fetch, file, ::asset, colors.css(styled = true), links = true)
            return response(200, "OK", "text/html; charset=utf-8", html.toByteArray())
        }

        /** The Markdown file that [path] of this page opens, or null. */
        private fun target(path: String): String? {
            val first = linked?.path ?: return null
            return if (MarkdownDocument.normalize(path) == MarkdownDocument.normalize(first)) first else MarkdownDocument.linked(path, spec.linksRoot!!)
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val u = request.url
            if (u.host == origin) return if (linked != null) target(u.path.orEmpty()) == null else spec.source !is PageSource.File
            // the app's own link: nothing else opens it from here, and a script alone must not take the owner away
            if (home != null && request.isForMainFrame && request.hasGesture()) SessionLink.of(u.toString())?.let { session = it; return true }
            val isWeb = u.scheme == "http" || u.scheme == "https"
            // a frame inside a link's page, such as a map or a video, may be from another site
            if (home != null && isWeb && (!request.isForMainFrame && !astray(u.toString()) || allowed(u.toString()))) return false
            // asked only after a tap: a script could show the dialog without end
            // a neighbour of the page on the Mac is not there for the phone's browser either
            if (isWeb && !astray(u.toString()) && (request.hasGesture() || request.isRedirect)) outside = u
            if (request.isForMainFrame && home != null) refuse(u.toString())
            return true
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            if (elsewhere(view.url)) {
                // a form's redirect is told to nobody beforehand, and this one has led to another server
                view.stopLoading()
                shown = false
                refuse(view.url.orEmpty())
                return
            }
            if (url != null && url == refused || elsewhere(url)) return
            shown = true
            loading = true
            error = null
            heading = null
            site = siteOf(view)
            history(view)
            onLoad(WebLoad("loading", address = address(url), canGoBack = canBack, canGoForward = canForward))
        }

        // a page of one document that moves by pushState too
        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) = history(view)

        override fun onPageFinished(view: WebView, url: String?) {
            refused = null
            if (elsewhere(url)) return
            history(view)
            if (error != null) return
            loading = false
            // without a <title> the WebView gives the address, which is not one
            heading = view.title?.takeIf { it.isNotBlank() && navigable && it != "about:blank" && it != url && origin !in it && it.trimEnd('/') != url.orEmpty().substringAfter("://").trimEnd('/') }
                ?: if (linked != null) address(url)?.substringAfterLast('/') else null
            site = siteOf(view)
            onLoad(WebLoad("loaded", heading, address = address(url), canGoBack = canBack, canGoForward = canForward))
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, e: WebResourceError) {
            if (request.isForMainFrame) fail(UiText.of(R.string.page_failed_because, e.description?.toString().orEmpty()), address(request.url.toString()))
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, e: SslError) {
            handler.cancel()
            // for a part of the page this is the page's own trouble
            if (e.url == view.url || loading && PageRules.site(e.url) == site) fail(UiText.of(R.string.page_bad_certificate), address(e.url))
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, r: WebResourceResponse) {
            if (!request.isForMainFrame) return
            val why = when {
                request.url.host == origin -> UiText.of(R.string.page_unread)
                r.statusCode != 502 -> return
                // the door's own answer: the Mac's server was never asked
                else -> when (val trouble = door?.trouble ?: return) {
                    is WireException -> UiText.of(copyFor(trouble.failure))
                    else -> UiText.of(R.string.page_failed_because, trouble.message ?: trouble.toString())
                }
            }
            refused = request.url.toString()
            fail(why, address(refused))
        }

        /**
         * The WebView reports a navigation that was refused too, and the page before it stays on the screen. Its site
         * must stay named: a page could else post a form to a bank and be shown under the bank's name.
         */
        private fun elsewhere(url: String?) = home != null && url != null && !allowed(url)

        /** From the page that is on the screen, not from the address the WebView is telling about. */
        private fun siteOf(view: WebView) = PageRules.site(view.url?.let(::onMac)).takeIf { home != null }

        private fun history(view: WebView) {
            canBack = navigable && view.canGoBack()
            canForward = navigable && view.canGoForward()
        }
    }

    /** This phone's port is nothing to the owner or to agterm. */
    private fun onMac(url: String) = door?.onMac(url) ?: url

    /** The address for the Mac: a path there, or a link, and never this phone's made-up host. */
    private fun address(url: String?): String? {
        val u = Uri.parse(url ?: return null)
        if (u.host != origin) return onMac(url).takeIf { u.scheme == "http" || u.scheme == "https" }
        return u.path?.takeIf { it.length > 1 } ?: when (val s = spec.source) {
            is PageSource.Markdown -> s.path
            is PageSource.Text -> s.path
            is PageSource.Image -> s.path
            else -> null
        }
    }

    private companion object {
        val main = Handler(Looper.getMainLooper())

        fun notFound(why: String) = response(404, "Not Found", "text/plain", why.toByteArray())

        fun response(status: Int, reason: String, type: String, body: ByteArray, headers: Map<String, String> = emptyMap()): WebResourceResponse {
            val mime = type.substringBefore(';').trim()
            val charset = type.substringAfter("charset=", "").trim().ifEmpty { if (mime.startsWith("text/")) "utf-8" else null }
            return WebResourceResponse(mime, charset, status, reason, mapOf("Cache-Control" to "no-store") + headers, ByteArrayInputStream(body))
        }

        fun themeScript(css: String) = "if(window===window.top){const put=()=>{const r=document.documentElement;if(!r)return false;" +
            "const s=document.createElement('style');s.id='agterm-theme';s.textContent=${JSONObject.quote(css)};r.prepend(s);return true};" +
            "if(!put())new MutationObserver((_,o)=>{if(put())o.disconnect()}).observe(document,{childList:true})}"
    }
}
