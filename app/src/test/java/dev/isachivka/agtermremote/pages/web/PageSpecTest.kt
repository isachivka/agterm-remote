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
    fun `only a link for another app is offered to one`() {
        listOf("tg", "mailto", "tel", "MarkET").forEach { assertTrue(it, PageRules.opensApp(it)) }
        listOf("http", "HTTPS", "javascript", "data", "blob", "about", "filesystem", "file", "Content", "intent", "android-app", null)
            .forEach { assertFalse("$it", PageRules.opensApp(it)) }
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
