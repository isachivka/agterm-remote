package dev.isachivka.agtermremote.pages

import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onChildAt
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.isachivka.agtermremote.R
import dev.isachivka.agtermremote.pages.review.PageColors
import dev.isachivka.agtermremote.pages.review.PageServeClient
import dev.isachivka.agtermremote.pages.review.WebLoad
import dev.isachivka.agtermremote.pages.web.LivePage
import dev.isachivka.agtermremote.pages.web.PageSource
import dev.isachivka.agtermremote.pages.web.PageSpec
import dev.isachivka.agtermremote.pages.web.PageWeb
import dev.isachivka.agtermremote.pages.web.TAG_PAGE_NAV
import dev.isachivka.agtermremote.pages.web.TAG_PAGE_WEB
import dev.isachivka.agtermremote.ui.theme.AppTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** What a page may do in the real WebView. The Mac is a map of files and a list of what reached it. */
@RunWith(AndroidJUnit4::class)
class LivePageTest {

    @get:Rule val compose = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val asked = CopyOnWriteArrayList<String>()
    private val loads = CopyOnWriteArrayList<WebLoad>()
    private val pages = mutableListOf<LivePage>()
    private val colors = PageColors("#101010", "#f0f0f0", dark = true)

    @After fun tearDown() = instrumentation.runOnMainSync { pages.forEach { it.close() } }

    private fun open(spec: PageSpec, files: Map<String, String> = emptyMap(), id: String = "PAGE-${pages.size}"): LivePage {
        lateinit var page: LivePage
        instrumentation.runOnMainSync {
            page = LivePage(
                app = instrumentation.targetContext.applicationContext,
                page = id,
                spec = spec,
                fetch = { path ->
                    val type = when (path.substringAfterLast('.')) { "html" -> "text/html"; "md" -> "text/markdown"; else -> "text/plain" }
                    PageServeClient.Response(type, (files[path] ?: throw PageServeClient.Failed("no such file")).toByteArray())
                },
                bridge = { asked += it; """{"ok":true,"result":{"text":"done"}}""" },
                colors = colors,
                onLoad = { loads += it },
            )
            pages += page
        }
        return page
    }

    private fun file(html: String, js: Boolean = false, more: Map<String, String> = emptyMap()) =
        open(PageSpec(PageSource.File("/t/a.html"), javascript = js), mapOf("/t/a.html" to html) + more).also { it.waitFor("location.protocol === 'https:' && document.readyState === 'complete'") }

    private fun LivePage.js(code: String): String {
        val answer = AtomicReference<String>()
        val done = CountDownLatch(1)
        instrumentation.runOnMainSync { web?.evaluateJavascript(code) { answer.set(it); done.countDown() } ?: done.countDown() }
        assertTrue("the page does not answer", done.await(10, TimeUnit.SECONDS))
        return answer.get().orEmpty()
    }

    private fun LivePage.waitFor(code: String) = until("$code; last: ${loads.lastOrNull()}") { js(code) == "true" }

    /** A real touch, which a script's click() is not. */
    private fun LivePage.tap(selector: String) {
        val (x, y) = js("(() => { const r = document.querySelector('$selector').getBoundingClientRect(); return (r.x + r.width / 2) * devicePixelRatio + ' ' + (r.y + r.height / 2) * devicePixelRatio })()")
            .trim('"').split(' ').map { it.toFloat() }
        compose.onNodeWithTag(TAG_PAGE_WEB).performTouchInput { click(Offset(x, y)) }
    }

    private fun log(what: String) { android.util.Log.i("LivePageTest", what) }

    private fun until(what: String, check: () -> Boolean) {
        val end = System.currentTimeMillis() + 15_000
        while (!check()) {
            check(System.currentTimeMillis() < end) { "not in time: $what" }
            Thread.sleep(50)
        }
    }

    @Test
    fun aPageWithoutJsKeepsItsButtonsAndRunsNothingOfItsOwn() {
        val page = file(
            """<!doctype html><head><title>Own title</title><script>document.title='ran'</script></head><body onload="document.title='ran'">
            <form data-agterm="session.overlay.submit" data-agterm-into="#out"><input name="value" value="yes"><button id="b">Send</button></form>
            <button id="c" type="button" onclick="document.title='ran'">x</button><p id="out"></p>
            <iframe srcdoc="<script>parent.document.title='ran'</script>"></iframe></body>""",
        )
        page.js("document.getElementById('c').click()")
        page.js("document.getElementById('b').click()")
        page.waitFor("document.getElementById('out').textContent === 'done'")
        assertEquals("""{"cmd":"session.overlay.submit","args":{"value":"yes"}}""", asked.single())
        assertEquals("\"Own title\"", page.js("document.title"))
        assertEquals("true", page.js("typeof window.agterm === 'undefined' && typeof window.agtermBridge === 'undefined'"))
        assertEquals("\"#101010\"", page.js("getComputedStyle(document.documentElement).getPropertyValue('--agterm-background').trim()"))
        until("title") { loads.any { it.load == "loaded" && it.title == "Own title" && it.address == "/t/a.html" } }
    }

    @Test
    fun aPageWithJsAsksAgtermButItsFramesDoNot() {
        val page = file(
            """<script>agterm.request('tree').then(r => { window.got = r.text })</script><iframe src="frame.html"></iframe>""", js = true,
            more = mapOf("/t/frame.html" to """<script>const p = window.agtermBridge; p.onmessage = e => { parent.refused = e.data }; p.postMessage(new ArrayBuffer(1)); p.postMessage(JSON.stringify({id: 1, body: {cmd: 'session.type'}}))</script>"""),
        )
        page.waitFor("window.got === 'done'")
        page.waitFor("(window.refused || '').includes('frames are refused')")
        assertEquals(listOf("""{"cmd":"tree"}"""), asked.toList())
    }

    @Test
    fun aMissingFileIsAnErrorTheMacHearsOf() {
        val page = open(PageSpec(PageSource.File("/t/gone.html")))
        until("the error") { loads.lastOrNull()?.load == "failed" }
        Thread.sleep(500)
        assertEquals("a late start of the same page does not wipe it", "failed", loads.last().load)
        assertTrue(page.error != null)
    }

    @Test
    fun markdownIsDrawnAndItsLinksStayInsideTheFolder() {
        val page = open(
            PageSpec(PageSource.Markdown("/d/a.md"), linksRoot = "/d", navigation = true),
            mapOf("/d/a.md" to "# One\n\n[next](b.md) [out](/etc/c.md)\n\n<script>document.title='ran'</script>", "/d/b.md" to "# Two", "/etc/c.md" to "# Secret"),
        )
        page.waitFor("document.querySelector('h1')?.textContent === 'One'")
        assertEquals("the raw script is text", "0", page.js("document.querySelectorAll('#agterm-page script').length"))
        until("the end of loading") { loads.last().load == "loaded" }
        page.js("location.href = 'https://' + location.host + '/etc/c.md'")
        compose.setContent { AppTheme { PageWeb(page, colors) } }
        until("the page to be laid out") { page.js("innerWidth > 0 && document.querySelector('a').getBoundingClientRect().width > 0") == "true" }
        // the WebView does not go back to a page that was left without a touch
        page.tap("a[href=\"b.md\"]")
        page.waitFor("document.querySelector('h1')?.textContent === 'Two'")
        compose.waitUntil(15_000) { page.canBack }
        compose.onNodeWithTag(TAG_PAGE_NAV).onChildAt(0).performClick()
        page.waitFor("document.querySelector('h1')?.textContent === 'One'")
    }

    @Test
    fun aLinkForAnotherAppOpensItAfterATapAndAQuestion() {
        val html = """<title>Site</title><style>button{display:block;width:200px;height:60px}</style>
            <button id="tg" onclick="location = 'tg://resolve?domain=x'">a</button><button id="own" onclick="location = 'intent://x#Intent;scheme=tg;end'">b</button>"""
        ServerSocket(0, 10, InetAddress.getByName("127.0.0.1")).use { door ->
            thread(isDaemon = true) {
                while (true) (runCatching { door.accept() }.getOrNull() ?: break).let { socket -> thread(isDaemon = true) { runCatching { socket.use { s ->
                    s.getInputStream().bufferedReader().lineSequence().takeWhile { it.isNotEmpty() }.toList()
                    s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: ${html.length}\r\nConnection: close\r\n\r\n$html".toByteArray())
                } } } }
            }
            val page = open(PageSpec(PageSource.Url("http://127.0.0.1:${door.localPort}/"), javascript = true))
            page.waitFor("document.title === 'Site'")
            val opened = CopyOnWriteArrayList<Intent>()
            var installed = true
            var away = 0
            compose.setContent {
                val here = LocalContext.current
                val context = object : ContextWrapper(here) {
                    override fun startActivity(intent: Intent) { if (installed) opened += intent else throw ActivityNotFoundException() }
                }
                CompositionLocalProvider(LocalContext provides context) { AppTheme { PageWeb(page, colors, onApp = { away++ }) } }
            }
            until("the page to be laid out") { page.js("innerWidth > 0 && document.getElementById('tg').getBoundingClientRect().width > 0") == "true" }

            page.js("location = 'tg://resolve?domain=x'")
            Thread.sleep(1_000)
            assertEquals("a script alone asks nothing", null, page.outside)
            page.tap("#own")
            Thread.sleep(1_000)
            assertEquals("an intent: link names an app's insides", null, page.outside)

            page.tap("#tg")
            until("the question") { page.outside != null }
            assertTrue("nothing opens before the answer", opened.isEmpty())
            compose.onNodeWithText(instrumentation.targetContext.getString(R.string.page_open)).performClick()
            compose.waitUntil(5_000) { away == 1 }
            assertEquals("tg://resolve?domain=x", opened.single().dataString)
            assertTrue(opened.single().hasCategory(Intent.CATEGORY_BROWSABLE))
            assertEquals("the page waits where it was", "\"Site\"", page.js("document.title"))
            assertEquals(null, page.error)

            installed = false
            page.tap("#tg")
            until("the question again") { page.outside != null }
            compose.onNodeWithText(instrumentation.targetContext.getString(R.string.page_open)).performClick()
            compose.waitUntil(5_000) { page.outside == null }
            assertEquals("no app took the link, so the owner is still here", 1, away)
        }
    }

    @Test
    fun aTextOpensAtItsLine() {
        val page = open(PageSpec(PageSource.Text("/t/a.txt", 2)), mapOf("/t/a.txt" to "one\n<b>two</b>\nthree"))
        page.waitFor("document.getElementById('L2')?.textContent === '<b>two</b>' && document.getElementById('L2').style.background !== ''")
    }

    @Test
    fun linksDoNotShareCookiesAndDoNotLeaveTheirServer() {
        val cookies = CopyOnWriteArrayList<String>()
        var away = ""
        fun server(): ServerSocket = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1")).also { door ->
            thread(isDaemon = true) {
                // a thread for each: the WebView opens connections ahead and says nothing on them
                while (true) (runCatching { door.accept() }.getOrNull() ?: break).let { socket -> thread(isDaemon = true) { runCatching { socket.use { s ->
                    val head = s.getInputStream().bufferedReader().lineSequence().takeWhile { it.isNotEmpty() }.toList()
                    if (head.firstOrNull()?.startsWith("GET / ") == true) cookies += "${door.localPort} " + head.firstOrNull { it.startsWith("Cookie:") }.orEmpty()
                    val body = "<title>Site</title><p>hello</p>"
                    val away = away.takeIf { head.firstOrNull()?.contains(" /away ") == true }
                    s.getOutputStream().write("HTTP/1.1 ${if (away != null) "307 Go\r\nLocation: $away" else "200 OK"}\r\nSet-Cookie: a=1; Max-Age=600\r\nContent-Type: text/html\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray())
                } } } }
            }
        }
        server().use { home ->
            server().use { other ->
                val url = "http://127.0.0.1:${home.localPort}/"
                val spec = PageSpec(PageSource.Url(url), javascript = true)
                val first = open(spec)
                first.waitFor("document.title === 'Site'")
                first.js("location.href = 'http://127.0.0.1:${other.localPort}/'")
                first.js("(() => { const f = document.createElement('form'); f.method = 'post'; f.action = 'http://127.0.0.1:${other.localPort}/'; document.body.append(f); f.submit() })()")
                Thread.sleep(1_000)
                assertEquals("\"${home.localPort}\"", first.js("location.port"))
                assertEquals("http://127.0.0.1:${home.localPort}", first.site)
                open(spec).waitFor("document.title === 'Site'")
                assertEquals(listOf("${home.localPort} ", "${home.localPort} "), cookies.toList())
                away = "http://127.0.0.1:${other.localPort}/"
                first.js("(() => { const f = document.createElement('form'); f.method = 'post'; f.action = '/away'; document.body.append(f); f.submit() })()")
                Thread.sleep(1_500)
                val where = first.js("location.port").trim('"')
                log("after a form's redirect: $where ${first.site} ${first.error}")
                assertTrue("another server is shown", where == "${home.localPort}" || first.error != null)
                assertTrue("the wrong server is named", first.site == "http://127.0.0.1:$where" || first.error != null)
                val led = open(PageSpec(PageSource.Url(url + "away")))
                until("a page that leads away at once is an error, not an endless wait") { led.error != null }
                assertFalse("nothing but a file's page has a way to agterm", first.js("typeof window.agtermBridge") != "\"undefined\"")
            }
        }
    }
}
