package dev.isachivka.agtermremote.pages

import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onChildAt
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.isachivka.agtermremote.agterm.Pane
import dev.isachivka.agtermremote.agterm.SessionLink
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
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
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

    private val documents = mutableListOf<Uri>()

    @After fun tearDown() {
        instrumentation.runOnMainSync { pages.forEach { it.close() } }
        documents.forEach { instrumentation.targetContext.contentResolver.delete(it, null, null) }
    }

    private fun open(spec: PageSpec, files: Map<String, String> = emptyMap(), id: String = "PAGE-${pages.size}", dial: () -> PageSocket = { error("nothing to dial") }): LivePage {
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
                dial = dial,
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
        val (x, y) = js("(() => { const r = document.querySelector(\"$selector\").getBoundingClientRect(); return (r.x + r.width / 2) * devicePixelRatio + ' ' + (r.y + r.height / 2) * devicePixelRatio })()")
            .trim('"').split(' ').map { it.toFloat() }
        compose.onNodeWithTag(TAG_PAGE_WEB).performTouchInput { click(Offset(x, y)) }
    }

    private fun log(what: String) { android.util.Log.i("LivePageTest", what) }

    /** For what comes from the screen, which the test's own clock draws. */
    private fun untilDrawn(what: String, check: () -> Boolean) = until(what) { compose.waitForIdle(); check() }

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
        page.tap("a[href='b.md']")
        page.waitFor("document.querySelector('h1')?.textContent === 'Two'")
        compose.waitUntil(15_000) { page.canBack }
        compose.onNodeWithTag(TAG_PAGE_NAV).onChildAt(0).performClick()
        page.waitFor("document.querySelector('h1')?.textContent === 'One'")
    }

    @Test
    fun aTextOpensAtItsLine() {
        val page = open(PageSpec(PageSource.Text("/t/a.txt", 2)), mapOf("/t/a.txt" to "one\n<b>two</b>\nthree"))
        page.waitFor("document.getElementById('L2')?.textContent === '<b>two</b>' && document.getElementById('L2').style.background !== ''")
    }

    /** A little server on a loopback: what each request was, and an answer by its path. */
    private class Server(port: Int = 0, at: InetAddress = InetAddress.getByName("127.0.0.1"), private val answer: (String) -> String) : AutoCloseable {
        val asked = CopyOnWriteArrayList<String>()
        val socket = ServerSocket(port, 20, at)

        init {
            thread(isDaemon = true) {
                while (true) (runCatching { socket.accept() }.getOrNull() ?: break).let { s -> thread(isDaemon = true) { runCatching { s.use(::serve) } } }
            }
        }

        private fun serve(s: Socket) {
            val input = s.getInputStream().buffered()
            while (true) {
                val head = StringBuilder()
                while (!head.endsWith("\r\n\r\n")) head.append(input.read().takeIf { it >= 0 }?.toChar() ?: return)
                val length = Regex("(?i)content-length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
                asked += head.toString() + String(ByteArray(length) { input.read().toByte() })
                val path = head.split(' ')[1]
                val out = s.getOutputStream()
                if (path == "/events") {
                    out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n\r\ndata: one\n\n".toByteArray())
                    Thread.sleep(700)
                    out.write("data: two\n\n".toByteArray())
                    Thread.sleep(60_000)
                    return
                }
                val body = answer(path).toByteArray()
                out.write("HTTP/1.1 200 OK\r\nSet-Cookie: own=1; Path=/\r\nAccess-Control-Allow-Origin: *\r\nContent-Type: ${if (path.endsWith(".js")) "text/javascript" else "text/html"}\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray() + body)
            }
        }

        fun dial(): PageSocket = Socket(socket.inetAddress, socket.localPort).let { s ->
            object : PageSocket {
                override val input = s.getInputStream()
                override val output = s.getOutputStream()
                override fun close() = s.close()
            }
        }

        override fun close() = socket.close()
    }

    /** What flows does: a page, a POST with JSON, and a stream of events. The server here stands on the Mac's loopback. */
    @Test
    fun aPageOfTheMacsLoopbackWorksAndKeepsItsCookieFromEverybody() {
        // another app of the phone, which would like the cookie
        Server { "stolen" }.use { other ->
            val near = "127.0.0.1:${other.socket.localPort}"
            val site = """<title>Flows</title><body><script>
                window.got = [];
                new EventSource('/events').onmessage = e => got.push(e.data);
                fetch('/post', {method: 'POST', headers: {'content-type': 'application/json'}, body: JSON.stringify({a: 1})}).then(r => r.text()).then(t => window.posted = t);
                window.refusals = 0;
                fetch('http://$near/fetch', {mode: 'no-cors', credentials: 'include'}).catch(() => refusals++);
                fetch('http://localhost:${other.socket.localPort}/fetch', {credentials: 'include'}).catch(() => refusals++);
                </script><script src="http://$near/script.js"></script><img src="http://$near/a.png"><iframe src="http://$near/frame"></iframe>
                <form id="f" method="post" action="http://$near/form"></form></body>"""
            Server { if (it == "/post") "taken" else site }.use { mac ->
                // its port on the Mac is somebody else's here
                val port = other.socket.localPort
                val page = open(PageSpec(PageSource.Forwarded("http://localhost:$port/board?x=1"), javascript = true, navigation = true), dial = mac::dial)
                page.waitFor("window.posted === 'taken' && (window.got || []).join() === 'one,two'")
                page.js("document.getElementById('f').submit()")
                page.js("location.href = 'http://$near/away'")
                Thread.sleep(1_500)

                assertEquals("Flows", page.heading)
                assertEquals("the owner reads the Mac's address", "http://localhost:$port", page.site)
                assertTrue("and so does agterm: $loads", loads.any { it.load == "loaded" && it.address == "http://localhost:$port/board?x=1" })
                assertTrue("$loads", loads.none { it.address?.contains("127.0.0.1") == true })
                assertEquals("another port of the phone was asked", emptyList<String>(), other.asked.toList())
                assertEquals("""{"a":1}""", mac.asked.single { it.startsWith("POST /post ") }.substringAfter("\r\n\r\n"))
                assertTrue("${mac.asked}", mac.asked.none { "agterm-door" in it })
                assertEquals("the page does not see it either", "\"own=1\"", page.js("document.cookie"))

                val door = page.js("location.port").trim('"').toInt()
                Socket("127.0.0.1", door).use {
                    it.getOutputStream().write("GET / HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray())
                    assertTrue(it.getInputStream().bufferedReader().readLine().startsWith("HTTP/1.1 403 "))
                }
                instrumentation.runOnMainSync { page.close() }
                assertTrue("the port outlives the page", runCatching { Socket("127.0.0.1", door).close() }.isFailure)
            }
        }
    }

    /** The terminal button of flows, whose page is served on the Mac's loopback. */
    @Test
    fun aTappedLinkToASessionIsHandedToTheAppAndNoOther() {
        val id = "D219209D-BA82-453D-AF2E-58BAFBA05AA7"
        val link = "intent://session/$id?pane=right#Intent;scheme=agterm-remote;package=dev.isachivka.agtermremote;end"
        val site = """<title>Flows</title><style>button{display:block;width:200px;height:60px}</style>
            <button id="own" onclick="location.href = '$link'">a</button>
            <button id="other" onclick="location.href = 'intent://session/$id?pane=right#Intent;scheme=agterm-remote;package=org.example.other;end'">b</button>"""
        Server { site }.use { mac ->
            val page = open(PageSpec(PageSource.Forwarded("http://127.0.0.1:7420/"), javascript = true), dial = mac::dial)
            page.waitFor("document.title === 'Flows'")
            compose.setContent { AppTheme { PageWeb(page, colors) } }
            until("the page to be laid out") { page.js("innerWidth > 0 && document.getElementById('own').getBoundingClientRect().width > 0") == "true" }

            page.js("location.href = '$link'")
            Thread.sleep(1_000)
            assertEquals("a script alone leads nowhere", null, page.session)
            page.tap("#other")
            Thread.sleep(1_000)
            assertEquals("a link of another app", null, page.session)

            page.tap("#own")
            until("the session") { page.session != null }
            assertEquals(SessionLink(id, Pane.Right), page.session)
            assertEquals("the page stays", "\"Flows\"", page.js("document.title"))
            assertEquals(null, page.error)
            assertEquals(null, page.outside)
        }
    }

    private val chooser = """<!doctype html><meta name="viewport" content="width=device-width"><title>Files</title><style>input{display:block;width:200px;height:60px}</style><input type="file" multiple
        onchange="Promise.all([...this.files].map(async f => f.name + '=' + await f.text())).then(a => { window.got = a.join() })">"""

    private var onScreen by mutableStateOf<LivePage?>(null)

    private fun LivePage.show() {
        if (onScreen == null) compose.setContent { AppTheme { Choosing(picker) { onScreen?.let { key(it) { PageWeb(it, colors) } } } } }
        compose.runOnUiThread { onScreen = this }
        compose.waitForIdle()
        until("the page to be laid out") { js("innerWidth > 0 && (document.querySelector('input')?.getBoundingClientRect().width || 0) > 0") == "true" }
    }

    private val picker = FakePicker()

    /** The attach button of flows, whose page is served on the Mac's loopback. */
    @Test
    fun aPageOfTheMacsLoopbackGetsTheFilesTheOwnerChose() = Server { chooser }.use { mac ->
        val page = open(PageSpec(PageSource.Forwarded("http://127.0.0.1:7420/"), javascript = true), dial = mac::dial)
        page.waitFor("document.title === 'Files'")
        page.show()
        page.js("document.querySelector('input').click()")
        Thread.sleep(1_000)
        assertEquals("a script alone asks for nothing", 0, picker.asked)

        page.tap("input")
        untilDrawn("the picker") { picker.asked == 1 }
        picker.choose(emptyList())
        untilDrawn("the end of the choice") { page.choosing == null }
        // a WebView whose question was never answered asks no more
        page.tap("input")
        untilDrawn("the picker again") { picker.asked == 2 }
        picker.choose(listOf(document("one.txt", "first"), document("two.txt", "second")))
        page.waitFor("window.got === 'one.txt=first,two.txt=second'")
    }

    @Test
    fun noOtherPageAsksForFiles() {
        // not a loopback: a page of the Mac may be led there, and this phone's own ports are closed to it
        val near = NetworkInterface.getNetworkInterfaces().asSequence().flatMap { it.inetAddresses.asSequence() }.first { it is Inet4Address && !it.isLoopbackAddress }
        Server(at = near) { chooser }.use { elsewhere ->
            val address = "http://${near.hostAddress}:${elsewhere.socket.localPort}/"
            Server { "<title>Home</title>" }.use { mac ->
                val led = open(PageSpec(PageSource.Forwarded("http://127.0.0.1:7420/"), javascript = true, browse = true), dial = mac::dial)
                led.waitFor("document.title === 'Home'")
                led.js("location.href = '$address'")
                // a page that is just leaving does not answer
                until("the other site") { led.heading == "Files" }
                for (page in listOf(led, open(PageSpec(PageSource.Url(address), javascript = true)))) {
                    page.waitFor("document.title === 'Files'")
                    page.asksForNothing()
                }
            }
        }
    }

    @Test
    fun anHtmlFileOfTheMacDoesNotAskForFiles() = file(chooser, js = true).asksForNothing()

    private fun LivePage.asksForNothing() {
        show()
        // an HTML file's page is not given the click on a file input (PlainPages), but it could ask without one
        js("document.querySelector('input').addEventListener('touchend', e => { e.target.showPicker(); window.pressed = true })")
        tap("input")
        waitFor("window.pressed === true")
        Thread.sleep(1_000)
        compose.waitForIdle()
        assertEquals("${spec.source}", 0, picker.asked)
        assertEquals(null, choosing)
    }

    /** A document of this phone, as the system's picker names one. */
    private fun document(name: String, text: String): Uri {
        val files = instrumentation.targetContext.contentResolver
        val uri = checkNotNull(files.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply { put(MediaStore.Downloads.DISPLAY_NAME, name) }))
        documents += uri
        files.openOutputStream(uri)!!.use { it.write(text.toByteArray()) }
        return uri
    }

    @Test
    fun aMacThatCannotBeReachedIsSaid() {
        val page = open(PageSpec(PageSource.Forwarded("http://127.0.0.1:7420/"), javascript = true), dial = { throw java.io.IOException("nothing answers on that port of the Mac") })
        until("the error") { page.error != null }
        assertTrue("${page.error}", "nothing answers on that port of the Mac" in page.error.toString())
        assertEquals("http://127.0.0.1:7420/", loads.last { it.load == "failed" }.address)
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
