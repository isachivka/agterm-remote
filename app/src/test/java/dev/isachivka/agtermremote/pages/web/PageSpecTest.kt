package dev.isachivka.agtermremote.pages.web

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PageSpecTest {
    private fun spec(json: String) = PageSpec.of(JSONObject(json))

    @Test
    fun `every kind of page is read from agterm's description`() {
        assertEquals(PageSource.Url("https://a.b/c"), spec("""{"source":{"url":{"_0":"https://a.b/c"}}}""").source)
        assertEquals(PageSource.File("/a.html"), spec("""{"source":{"file":{"path":"/a.html","grantRoot":"/"}}}""").source)
        assertEquals(PageSource.Markdown("/a.md"), spec("""{"source":{"markdown":{"path":"/a.md"}}}""").source)
        assertEquals(PageSource.Image("/a.png"), spec("""{"source":{"image":{"path":"/a.png","width":1,"height":2}}}""").source)
        assertEquals(PageSource.Text("/a.kt", 7), spec("""{"source":{"text":{"path":"/a.kt","line":7}}}""").source)
        assertEquals(PageSource.Text("/a.kt", null), spec("""{"source":{"text":{"path":"/a.kt"}}}""").source)
        assertEquals(PageSource.Other("pdf"), spec("""{"source":{"pdf":{"path":"/a.pdf"}}}""").source)
        assertEquals(PageSource.Other("?"), spec("{}").source)
    }

    @Test
    fun `a page that lives on the Mac itself comes through the bridge, and only a plain one`() {
        fun source(url: String) = spec("""{"source":{"forwarded":{"_0":"$url"}}}""")
        for (url in listOf("http://127.0.0.1:7420/", "http://localhost:3000/a?b", "http://LOCALHOST", "http://[::1]:8080/")) {
            assertEquals(PageSource.Forwarded(url), source(url).source)
            assertFalse(source(url).usesChannel)
        }
        for (url in listOf("https://127.0.0.1:7420/", "https://localhost/", "http://app.localhost:3000/", "http://a.example/", "http://127.0.0.1@a.example/", "")) {
            assertEquals(url, PageSource.Other("forwarded"), source(url).source)
        }
    }

    @Test
    fun `another port of the phone is told from the page's own and from the rest of the world`() {
        for (url in listOf("http://127.0.0.1:8080/", "http://localhost/", "https://x.localhost:1/", "http://127.9.9.${9}/", "http://[::1]:9/", "http://0.0.0.0:9/", "ws://127.0.0.1:1/")) {
            assertTrue(url, PageRules.onThisPhone(url))
        }
        for (url in listOf("https://a.example/", "http://127.example/", "http://localhost.example/", "http://192.0.2.1/", "data:text/plain,a")) {
            assertFalse(url, PageRules.onThisPhone(url))
        }
    }

    @Test
    fun `what is not said is off`() {
        val s = spec("""{"source":{"file":{"path":"/a.html"}},"backgroundColor":"red;}","markdownLinks":{"root":"relative"}}""")
        assertFalse(s.javascript || s.navigation || s.browse || s.persistent)
        assertNull("a colour goes into the page's style", s.backgroundColor)
        assertNull(s.linksRoot)
    }

    @Test
    fun `a link's page stays on its own server`() {
        assertTrue(PageRules.staysHome("https://a.b/other?x={y}", "https://a.b/"))
        assertTrue(PageRules.staysHome("https://a.b/", "http://a.b/"))
        assertFalse(PageRules.staysHome("http://a.b/", "https://a.b/"))
        assertFalse(PageRules.staysHome("https://a.b:8443/", "https://a.b/"))
        assertFalse(PageRules.staysHome("https://a.b.evil.example/", "https://a.b/"))
        assertFalse(PageRules.staysHome("file:///a.b/", "https://a.b/"))
    }

    @Test
    fun `the site is named without a login, and http keeps its scheme`() {
        assertEquals("evil.example", PageRules.site("https://bank.example@evil.example/login"))
        assertEquals("http://a.b:8080", PageRules.site("http://a.b:8080/x"))
        assertNull(PageRules.site("about:blank"))
        assertEquals("a name java.net.URI finds no host in", "http://my_host:3000", PageRules.site("http://my_host:3000/"))
        assertEquals("http://[::1]:80".removeSuffix(":80"), PageRules.site("http://[::1]/"))
        assertTrue(PageRules.staysHome("https://xn--e1afmkfd.example/", "https://\u043f\u0440\u0438\u043c\u0435\u0440.example/"))
        assertNull(PageRules.site("https://a.b\\@evil.example/").takeIf { it != "a.b" })
    }
}
