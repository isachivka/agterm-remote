package dev.isachivka.agtermremote.pages.web

import dev.isachivka.agtermremote.pages.review.PageServeClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The documents this app puts together for the WebView. */
class WebDocumentsTest {

    @Test
    fun `a markdown page takes only the pictures of its own folder`() {
        val md = "![a](img/a.png) ![up](../secret.png) <img src='/etc/x.png'> ![web](https://a.b/c.png) ![home](~/x.png) ![again](img/a.png) ![doc](other.md)"
        assertEquals(listOf(MarkdownDocument.Image("img/a.png", "/docs/img/a.png")), MarkdownDocument.imageReferences(md, "/docs"))
    }

    @Test
    fun `a link opens only a markdown file inside the root`() {
        assertEquals("/docs/b.md", MarkdownDocument.linked("/docs/sub/../b.md", "/docs"))
        assertNull(MarkdownDocument.linked("/docs/../b.md", "/docs"))
        assertNull(MarkdownDocument.linked("/docsother/b.md", "/docs"))
        assertNull(MarkdownDocument.linked("/docs/b.html", "/docs"))
    }

    @Test
    fun `the text of a markdown file never becomes markup`() {
        val html = MarkdownDocument.build(
            { path -> PageServeClient.Response("text/markdown", if (path == "/d/a.md") "</div><script>x()</script>".toByteArray() else ByteArray(0)) },
            "/d/a.md", { "" }, "", links = false,
        )
        assertFalse("<script>x()" in html)
        assertTrue("&lt;script&gt;x()" in html)
        assertTrue("default-src 'none'" in html)
        assertTrue("1" !in PlainPages.text("</pre><script>1</script>", null, "").substringAfter("</pre></body>"))
        assertTrue("&lt;/pre&gt;" in PlainPages.text("</pre>", null, ""))
    }

    @Test
    fun `the theme and the policy go before anything the author wrote`() {
        val page = "<!DOCTYPE html><html><head lang=en><script>own()</script></head></html>"
        val html = PlainPages.file(page, "CSS", "N", "BRIDGE", noScript = true)
        val order = listOf("<!DOCTYPE", "Content-Security-Policy", "CSS", "BRIDGE", "own()").map { html.indexOf(it) }
        assertEquals(order.sorted(), order)
        assertFalse(-1 in order)
        assertTrue("without a head the doctype still comes first", PlainPages.file("<!doctype html><p>x", "", "N", "", false).startsWith("<!doctype html><meta"))
        assertFalse("Content-Security-Policy" in PlainPages.file(page, "", "N", "", noScript = false))
        val commented = PlainPages.file("<!-- <head> --><!doctype html><!-- <head> --><head></head>", "", "N", "", noScript = true)
        assertTrue("a comment does not swallow the policy", commented.startsWith("<!-- <head> --><!doctype html><meta http-equiv"))
    }

    @Test
    fun `agterm's reply becomes an answer or a refusal, and nothing else`() {
        assertEquals("yes", JSONObject(PageBridge.answer(3, """{"ok":true,"result":{"text":"yes"}}""")).getJSONObject("result").getString("text"))
        assertEquals("denied", JSONObject(PageBridge.answer(3, """{"ok":false,"error":"denied"}""")).getString("error"))
        assertEquals("invalid reply", JSONObject(PageBridge.answer(3, "<html>")).getString("error"))
        assertFalse("window.agterm is for pages with --js", "'agterm'" in PageBridge.script(false))
        assertTrue("'agterm'" in PageBridge.script(true))
    }
}
