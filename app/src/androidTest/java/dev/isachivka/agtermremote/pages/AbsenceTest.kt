package dev.isachivka.agtermremote.pages

import android.app.ActivityManager
import android.net.Uri
import androidx.compose.runtime.key
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.isachivka.agtermremote.agterm.BridgeConnection
import dev.isachivka.agtermremote.agterm.BridgeSession
import dev.isachivka.agtermremote.agterm.Pane
import dev.isachivka.agtermremote.pages.review.PageColors
import dev.isachivka.agtermremote.pages.web.ChoosingService
import dev.isachivka.agtermremote.pages.web.LivePage
import dev.isachivka.agtermremote.pages.web.PageWeb
import dev.isachivka.agtermremote.pages.web.TAG_PAGE_WEB
import dev.isachivka.agtermremote.ui.theme.AppTheme
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** How long a page waits for an owner who is looking at another app, the system's picker among them. */
@RunWith(AndroidJUnit4::class)
class AbsenceTest {

    @get:Rule val compose = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val colors = PageColors("#101010", "#f0f0f0", dark = true)
    private val picker = FakePicker()
    private val bridge = Bridge()
    private val visits by lazy {
        PaneVisitViewModel(instrumentation.targetContext.applicationContext, absenceMs = 300, choosingMs = 2_500, connect = bridge::connect)
    }

    @After fun tearDown() {
        instrumentation.runOnMainSync { visits.close() }
        bridge.close()
    }

    @Test
    fun aPageWaitsLongerWhileItsOwnerChoosesFiles() {
        open()
        val first = page()
        first.tap()
        until("the picker") { picker.asked == 1 }
        until("the app to be kept from freezing") { kept() }
        away(1_200)
        assertSame("the page that asked is still here", first, page())
        picker.choose(emptyList())
        until("the end of the choice") { first.choosing == null }
        until("the app to be let go") { !kept() }

        away(1_200)
        assertNotSame("without a choice it goes back to the Mac as before", first, page())
    }

    @Test
    fun aChoiceThatCameTooLateIsNobodysAndTheNextOneWorks() {
        open()
        val first = page()
        first.tap()
        until("the picker") { picker.asked == 1 }
        compose.runOnUiThread { visits.hidden() }
        until("the page to be given back") { first.web == null }
        assertNull("the page that went waits for nothing", first.choosing)

        compose.runOnUiThread { visits.visible() }
        picker.choose(listOf(Uri.parse("content://example.invalid/late")))
        val second = page()
        assertNotSame(first, second)
        Thread.sleep(500)
        assertEquals("0", second.js("window.changes"))
        assertNull(second.choosing)

        second.tap()
        until("the picker again") { picker.asked == 2 }
        picker.choose(listOf(Uri.parse("content://example.invalid/next")))
        until("the files") { second.js("window.changes") == "1" }
    }

    private fun open() {
        compose.setContent {
            AppTheme {
                Choosing(picker) {
                    visits.visit?.let { visit ->
                        key(visit) {
                            val state = visit.state.collectAsStateWithLifecycle()
                            state.value.pages.singleOrNull()?.let { page ->
                                val web = checkNotNull(visits.live).of(page, colors)
                                key(web) { PageWeb(web, colors) }
                            }
                        }
                    }
                }
            }
        }
        val session = BridgeSession(id = "SESSION-1", workspaceId = "W", workspace = "w", name = "flows", title = "", active = true)
        compose.runOnUiThread { visits.open(session, Pane.Left) }
    }

    /** Android freezes an app under another one unless it has a service in the foreground. */
    @Suppress("DEPRECATION") // still answers for the app's own services
    private fun kept() = instrumentation.targetContext.getSystemService(ActivityManager::class.java).getRunningServices(50)
        .any { it.service.className == ChoosingService::class.java.name && it.foreground }

    /** The page on the screen, drawn. */
    private fun page(): LivePage {
        var found: LivePage? = null
        until("the page") {
            compose.runOnUiThread { found = visits.visit?.state?.value?.pages?.singleOrNull()?.let { visits.live?.of(it, colors) } }
            found?.js("document.title === 'Files' && innerWidth > 0 && document.querySelector('input').getBoundingClientRect().width > 0") == "true"
        }
        return found!!
    }

    private fun away(ms: Long) {
        compose.runOnUiThread { visits.hidden() }
        Thread.sleep(ms)
        compose.runOnUiThread { visits.visible() }
    }

    private fun LivePage.js(code: String): String {
        val answer = AtomicReference("")
        val done = CountDownLatch(1)
        instrumentation.runOnMainSync { web?.evaluateJavascript(code) { answer.set(it); done.countDown() } ?: done.countDown() }
        done.await(10, TimeUnit.SECONDS)
        return answer.get()
    }

    private fun LivePage.tap() {
        val at = js("devicePixelRatio * 30").toFloat()
        compose.onNodeWithTag(TAG_PAGE_WEB).performTouchInput { click(Offset(at, at)) }
    }

    private fun until(what: String, check: () -> Boolean) {
        val end = System.currentTimeMillis() + 15_000
        while (!check()) {
            check(System.currentTimeMillis() < end) { "not in time: $what" }
            compose.waitForIdle()
            Thread.sleep(50)
        }
    }

    /** The Mac with one page over one pane, served on its loopback: every connection is a view or one of the page's own. */
    private class Bridge : AutoCloseable {
        private val door = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))

        init {
            thread(isDaemon = true) { while (true) (runCatching { door.accept() }.getOrNull() ?: break).let { s -> thread(isDaemon = true) { runCatching { s.use(::serve) } } } }
        }

        fun connect(): BridgeConnection = Socket(door.inetAddress, door.localPort).let { BridgeConnection.ofStreams(it.getInputStream(), it.getOutputStream()) }

        private fun serve(s: Socket) {
            val lines = s.getInputStream().bufferedReader()
            fun say(line: String) = s.getOutputStream().run { write((line + "\n").toByteArray()); flush() }
            val verb = JSONObject(lines.readLine()).getString("verb")
            say("""{"ok":true}""")
            if (verb == "page.connect") {
                while (true) {
                    while ((lines.readLine() ?: return).isNotEmpty()) Unit
                    val body = """<title>Files</title><style>body{margin:0}input{display:block;width:200px;height:60px}</style>
                        <script>window.changes = 0</script><input type="file" multiple onchange="window.changes++">""".toByteArray()
                    s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray() + body)
                }
            }
            say("""{"type":"present","kind":"page.request","body":{"page":"P","offer":1,"identity":"flows","javascript":true,"source":{"forwarded":{"_0":"http://127.0.0.1:7420/"}}}}""")
            for (line in lines.lineSequence()) if (JSONObject(line).getString("type") == "return") return say("""{"type":"end","reason":"returned"}""")
        }

        override fun close() = door.close()
    }
}
