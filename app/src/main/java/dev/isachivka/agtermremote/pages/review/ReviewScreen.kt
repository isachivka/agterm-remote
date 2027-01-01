// Adapted from agdroid (MIT, Copyright (c) 2026 Viktor Usachev). See THIRD_PARTY.md, entry "agdroid: the review screen".
package dev.isachivka.agtermremote.pages.review

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import dev.isachivka.agtermremote.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * A review on the page from assets/review (agterm `ReviewPageBridge`): gives it the text and every change of the draft, and
 * takes what was done there to [ReviewModel]. The WebView belongs to it and not to the composition: after the screen is left,
 * the page still hands over what was typed last. Everything runs on the main thread.
 */
class ReviewScreen(private val ctx: Context, private val pageId: String, private val replica: ReviewReplica, private var colors: PageColors) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** null: there is nothing to load, or the page's process was killed. */
    var web by mutableStateOf<WebView?>(null); private set
    var loading by mutableStateOf(true); private set
    var failure by mutableStateOf<UiText?>(null); private set
    /** What the review asks or says when the page that would show it is not there. */
    var notice by mutableStateOf<UiText?>(null); private set
    /** A list or an editor is open on the page: "back" closes it first. */
    var inner by mutableStateOf(false); private set
    var link by mutableStateOf<Uri?>(null)
    var onLoad: (WebLoad) -> Unit = {}
    var onLeave: () -> Unit = {}

    private var model by mutableStateOf<ReviewModel?>(null)
    /** The review was read, so it can be cancelled from here. */
    val canCancel get() = model != null
    private var page: ReviewPage? = null
    private var loads = 0
    /** The page holds the text: it can be given the draft. */
    private var filled = false
    /** The page has shown the text since the last load: its editor may hold something typed. */
    private var showing = false
    private var pushing = false
    private var flushes = 0
    private var flushed = 0
    private var closed = false
    /** [replica] holds the diff's files whole: the lines around the changes are chosen here. */
    private var holdsWhole = false
    private var layingOut = false
    /** What the diff was laid out around the last time: a place it does not have is tried once. */
    private var widened: Set<ReviewAnchor> = emptySet()
    /** The layout the page was given and has not drawn yet. */
    private var given: ReviewDiff? = null
    /** The last hand-over of what was typed: the screen is closed. */
    private var parting: Deferred<ReviewFailure?>? = null

    init { replica.saveScreen = { parting?.await() ?: saveEditor() } }

    // ---- loading

    /** Read the review if it is not here yet, and start the page over. */
    fun load() {
        val load = ++loads
        filled = false
        showing = false
        layingOut = false
        given = null
        loading = true
        failure = null
        onLoad(WebLoad("loading"))
        scope.launch {
            val why = read()
            if (load != loads || closed) return@launch
            if (why != null) return@launch fail(why)
            val shell = withContext(Dispatchers.IO) { shell() }
            if (load != loads || closed) return@launch
            (web ?: newWeb().also { web = it }).loadDataWithBaseURL("https://${PageOrigin.host(pageId)}/", shell, "text/html", "utf-8", null)
        }
    }

    private fun fail(why: UiText) {
        failure = why
        loading = false
        changed()
        onLoad(WebLoad("failed", error = why.get(ctx)))
    }

    /** null: it was read. A review without a text still has notes, and they can be cancelled. */
    private suspend fun read(): UiText? {
        if (page != null) return null
        try { replica.load() } catch (e: java.io.IOException) { return UiText.from(e) } catch (_: IllegalArgumentException) { return UiText.of(R.string.review_unreadable) }
        val state = replica.state ?: return UiText.of(R.string.review_unreadable)
        if (closed) return null
        val model = this.model ?: ReviewModel(state.review, replica, scope).also {
            this.model = it
            it.onChange = ::changed
            it.onEnd = { exit -> hideKeyboard(); replica.exit(exit) }
            it.onLeave = { onLeave() }
        }
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return UiText.of(R.string.review_old_webview)
        val content = replica.source?.content ?: return UiText.of(R.string.review_unreadable)
        page = ReviewPage(model, wholeFits = content is ReviewContent.Diff && state.wholeFits)
        return null
    }

    private fun shell(): String {
        fun asset(name: String) = ctx.assets.open(name).bufferedReader().use { it.readText() }
        return ReviewPage.shell(asset("markdown/page.css") + "\n" + asset("review/review.css"), css(),
            listOf("markdown/markdown-it-14.1.0.min.js", "markdown/highlight-11.11.1.min.js", "review/shared.js", "review/document.js", "review/diff.js", "review/render.js").map(::asset),
            WORDS.mapValues { (_, id) -> ctx.getString(id) }, nonce = java.util.UUID.randomUUID().toString().replace("-", ""))
    }

    // Android paints a dark page's canvas in a grey of its own; agterm's page shows the window through it
    private fun css() = colors.css(styled = true) + " html:root { background-color: var(--agterm-background); }"

    @SuppressLint("SetJavaScriptEnabled")
    private fun newWeb() = WebView(android.view.ContextThemeWrapper(ctx, webTheme(colors.dark))).apply {
        layoutParams = fillParent()
        settings.javaScriptEnabled = true
        settings.blockNetworkLoads = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        runCatching { settings.isAlgorithmicDarkeningAllowed = false }
        setBackgroundColor(android.graphics.Color.parseColor(colors.background))
        webViewClient = object : WebViewClient() {
            // nothing leaves the page: it sends its links as messages
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) = if (request.url.scheme == "data") null else forbidden()
            // unless this answers true, the system closes the whole app
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail?): Boolean {
                if (web !== view) return true
                web = null
                view.destroy()
                // one that was shown starts over: all but the last letters is in the draft already
                if (showing) load() else fail(UiText.of(R.string.page_stopped))
                return true
            }
        }
        WebViewCompat.addWebMessageListener(this, LISTENER, setOf("https://${PageOrigin.host(pageId)}")) { view, message, _, mainFrame, _ ->
            if (mainFrame && view === web) ReviewPage.message(message.data)?.let(::take)
        }
    }

    // ---- to the page

    /** The draft goes to the page at the end of the turn, so that several changes are drawn once. */
    private fun push() {
        if (!filled || pushing) return
        pushing = true
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            pushing = false
            val state = if (filled) page?.state(flushed) { it.get(ctx) } else null
            if (state != null) tell("agtermReview.state($state)")
        }
    }

    private fun tell(script: String) { if (filled) web?.evaluateJavascript(script, null) }

    private fun changed() {
        inner = model?.editor != null || page?.listing == true
        notice = model?.let { it.alert?.label ?: it.problem }
        push()
        if (page?.let { it.isNarrow && it.anchors != widened } == true) layOut()
    }

    fun wear(next: PageColors) {
        if (next == colors) return
        colors = next
        val w = web ?: return
        w.setBackgroundColor(android.graphics.Color.parseColor(next.background))
        w.evaluateJavascript("document.getElementById('agterm-theme').textContent = ${JsonPrimitive(css())}", null)
        tell("agtermReview.theme()")
    }

    // ---- from the page

    private fun take(message: JsonObject) {
        when (val what = (message["do"] as? JsonPrimitive)?.contentOrNull) {
            "ready" -> scope.launch { fill() }
            "filled" -> {
                given?.let { page?.show(it, widened) }
                given = null
                layingOut = false
                filled = true
                showing = true
                loading = false
                onLoad(WebLoad("loaded"))
                changed()
            }
            "failed" -> fail(UiText.raw((message["text"] as? JsonPrimitive)?.contentOrNull.orEmpty()))
            else -> {
                val page = page ?: return
                if (parting != null) return
                val step = page.take(message)
                // the page already shows what was typed
                if (what != "typed") changed() else inner = model?.editor != null
                when (step) {
                    ReviewPage.Step.None -> {}
                    is ReviewPage.Step.Unanswered -> android.os.Handler(android.os.Looper.getMainLooper()).post {
                        tell("agtermReview.unanswered(${kotlinx.serialization.json.JsonArray(step.keys.map(::JsonPrimitive))})")
                    }
                    is ReviewPage.Step.Open -> link = Uri.parse(step.url)
                    ReviewPage.Step.Whole -> layOut()
                }
            }
        }
    }

    /** Give the page its text; a diff as it is asked for now: whole, or around the changes and notes. */
    private suspend fun fill() {
        val source = replica.source ?: return
        val page = page ?: return
        val load = loads
        val review = page.model.review
        val whole = page.whole
        val around = page.anchors
        val (diff, content) = withContext(Dispatchers.Default) {
            when (val c = source.content) {
                is ReviewContent.Document -> null to ReviewPage.content(review, c, source.pictures)
                is ReviewContent.Diff -> ReviewDiff(if (whole) c.patch else c.patch.view(around)).let { it to ReviewPage.content(review, it, source.pictures) { t -> t.get(ctx) } }
            }
        }
        if (load != loads || closed) return
        widened = around
        given = diff
        filled = false
        web?.evaluateJavascript("agdroidLoad($content)", null)
    }

    /** Show the diff with other lines; what was typed and the place on the page stay. */
    private fun layOut() {
        val page = page ?: return
        if (layingOut || !filled) return
        layingOut = true
        val load = loads
        scope.launch {
            // the origin has the whole files, and with them the lines around new notes
            if (!holdsWhole) try {
                replica.loadText(page.whole)
                holdsWhole = page.whole
            } catch (_: java.io.IOException) {
                page.whole = false
                if (load != loads) return@launch
                layingOut = false
                widened = page.anchors
                page.model.report(UiText.of(R.string.review_diff_unread))
                return@launch
            }
            if (load == loads && !closed) fill()
        }
    }

    // ---- from the app

    /** Cancel the review; false: there is none here, and the page itself is what to close. */
    fun cancel(sure: Boolean = false): Boolean {
        val m = model ?: return false
        m.cancel(sure)
        changed()
        return true
    }

    /** "Back": close a list or the editor; what was typed stays in the draft. */
    fun back() {
        if (page?.listing == true) return tell("agtermReview.back()")
        scope.launch { if (saveEditor() == null) changed() }
    }

    // or the keyboard would stay up over the screen that follows
    private fun hideKeyboard() {
        val token = web?.takeIf { it.hasFocus() }?.windowToken ?: return
        ctx.getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.hideSoftInputFromWindow(token, 0)
    }

    // ---- leaving

    /**
     * Take the open editor's text as the page has it now: the message about it may still be on its way. The page takes no
     * input until this is done. false: the page did not answer.
     */
    private suspend fun catchUp(): Boolean {
        val w = web
        if (!showing || w == null) return true
        val flush = ++flushes
        val answer = CompletableDeferred<String?>()
        w.evaluateJavascript("agtermReview.last($flush)") { answer.complete(it) }
        val last = withTimeoutOrNull(ANSWER_MS) { answer.await() }?.let(ReviewPage::message)
        last?.let { page?.hear((it["editor"] as? JsonPrimitive)?.intOrNull, (it["text"] as? JsonPrimitive)?.contentOrNull) }
        flushed = maxOf(flushed, flush)
        push()
        return last != null
    }

    private suspend fun saveEditor(): ReviewFailure? = if (!catchUp()) ReviewFailure.Local(ReviewFailure.Why.NO_ANSWER) else model?.handOver()

    /** The screen is closed: take what was typed last, then let the WebView go. */
    fun close() {
        if (closed) return
        closed = true
        val last = scope.async { saveEditor() }
        parting = last
        scope.launch {
            last.await()
            model?.close()
            web?.destroy()
            web = null
        }
    }

    private companion object {
        const val LISTENER = "agdroidReview"
        const val ANSWER_MS = 3_000L
        /** The page's words in English, and their translation. */
        val WORDS = mapOf(
            "recommended" to R.string.review_js_recommended, "none of these" to R.string.review_js_none,
            "select all" to R.string.review_js_all, "unselect all" to R.string.review_js_no_all,
            "Save" to R.string.review_js_save, "Cancel" to R.string.review_cancel, "Delete" to R.string.review_js_delete,
            "Ctrl+↵ save · esc cancel" to R.string.review_js_keys, "Submit" to R.string.review_submit,
            "Filter the inbox" to R.string.review_js_filter_inbox, "Filter the notes" to R.string.review_js_filter_notes, "Filter" to R.string.review_js_filter,
            "Show notes" to R.string.review_js_show_notes, "Hide notes" to R.string.review_js_hide_notes,
            "Not saved, try again" to R.string.review_js_again, "Saving" to R.string.review_js_saving,
            "Files" to R.string.review_js_files, "Contents" to R.string.review_js_contents, "Inbox" to R.string.review_js_inbox,
            "Notes" to R.string.review_js_notes, "File note" to R.string.review_js_file_note, "Changes" to R.string.review_js_changes, "Later" to R.string.review_js_later,
            "file note" to R.string.review_js_file_note, "line %1\$s" to R.string.review_line, "lines %1\$s" to R.string.review_lines,
            "no content changes" to R.string.review_js_no_changes, "⋯ 1 unchanged line" to R.string.review_js_gap_one, "⋯ {n} unchanged lines" to R.string.review_js_gap,
        )
    }
}

/** A review in a page's place. [belowError]: what else to offer when it did not load. */
@Composable
fun ReviewPane(page: String, title: String, review: ReviewReplica, onLoad: (WebLoad) -> Unit, onLeave: () -> Unit,
               onScreen: (ReviewScreen?) -> Unit, modifier: Modifier = Modifier, belowError: @Composable () -> Unit = {}) {
    val ctx = LocalContext.current
    val colors = pageColors()
    val screen = remember(review) { ReviewScreen(ctx, page, review, colors) }
    DisposableEffect(screen) {
        onScreen(screen)
        screen.onLoad = { onLoad(it.copy(title = title.takeIf { _ -> it.load == "loaded" })) }
        screen.onLeave = onLeave
        screen.load()
        onDispose { onScreen(null); screen.close() }
    }
    LaunchedEffect(screen, colors) { screen.wear(colors) }
    BackHandler(enabled = screen.inner) { screen.back() }
    Box(modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background), contentAlignment = Alignment.Center) {
        val web = screen.web
        if (web != null) key(web) { AndroidView({ web }, Modifier.fillMaxSize().testTag(TAG_REVIEW_WEB)) }
        val failure = screen.failure
        if (failure != null) Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).verticalScroll(rememberScrollState()).padding(24.dp).testTag(TAG_REVIEW_ERROR),
            verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Text(stringResource(R.string.page_load_failed), style = MaterialTheme.typography.titleMedium)
            Text(failure.get(ctx), Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
            // the page usually asks "discard the notes?", and there is no page
            screen.notice?.let { Text(it.get(ctx), Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center) }
            Button(onClick = { screen.load() }, Modifier.padding(top = 16.dp)) { Text(stringResource(R.string.page_reload)) }
            belowError()
        } else if (screen.loading) CircularProgressIndicator()
    }
    screen.link?.let { OutsideLink(it) { screen.link = null } }
}

const val TAG_REVIEW_WEB = "review-web"
const val TAG_REVIEW_ERROR = "review-error"
