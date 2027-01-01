// Adapted from agdroid (MIT, Copyright (c) 2026 Viktor Usachev). See THIRD_PARTY.md, entry "agdroid: the review screen".
package dev.isachivka.agtermremote.pages.review

import android.content.Intent
import android.net.Uri
import android.webkit.WebResourceResponse
import android.widget.Toast
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.isachivka.agtermremote.R
import dev.isachivka.agtermremote.pages.web.PageRules
import java.io.ByteArrayInputStream

/** A page's colours: those of the app's theme. */
data class PageColors(val background: String, val foreground: String, val dark: Boolean, val palette: List<String> = PageTheme.palette(dark)) {
    fun css(styled: Boolean) = PageTheme.css(background, foreground, dark, palette, styled)
}

/** What the WebView says about loading; agterm hears it as `page.state`. */
data class WebLoad(
    val load: String,
    val title: String? = null,
    val error: String? = null,
    val address: String? = null,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
)

/** Without this AndroidView gives WRAP_CONTENT, and the WebView then takes the page's `vh` for zero. */
internal fun fillParent() = android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)

internal fun webTheme(dark: Boolean) = if (dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar

internal fun forbidden() = WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))

private fun Color.hex() = "#%06x".format(toArgb() and 0xffffff)

@Composable
fun pageColors(own: String? = null): PageColors {
    // a background given to the page, and a text colour that can be read on it
    if (own != null) return PageTheme.isDark(own).let { PageColors(own, if (it) "#ffffff" else "#000000", it) }
    val background = MaterialTheme.colorScheme.background.hex()
    return PageColors(background, MaterialTheme.colorScheme.onBackground.hex(), PageTheme.isDark(background))
}

/** A link from a page goes to the browser or to another app only with the owner's consent. [onApp]: it went to an app. */
@Composable
internal fun OutsideLink(link: Uri, onApp: () -> Unit = {}, onDone: () -> Unit) {
    val ctx = LocalContext.current
    val app = PageRules.opensApp(link.scheme)
    val open = {
        onDone()
        // BROWSABLE: only what an app offers to web pages
        val intent = Intent(Intent.ACTION_VIEW, link).apply { if (app) addCategory(Intent.CATEGORY_BROWSABLE) }
        val opened = runCatching { ctx.startActivity(intent) }.isSuccess
        if (app && opened) onApp()
        if (app && !opened) Toast.makeText(ctx, R.string.page_no_app, Toast.LENGTH_LONG).show()
    }
    AlertDialog(onDismissRequest = onDone,
        title = { Text(stringResource(if (app) R.string.page_open_app else R.string.page_open_browser)) }, text = { Text(link.toString()) },
        confirmButton = { TextButton(onClick = open) { Text(stringResource(R.string.page_open)) } },
        dismissButton = { TextButton(onClick = onDone) { Text(stringResource(android.R.string.cancel)) } })
}

object PageTheme {
    /** Whether a background is dark (agtermCore `ThemeBrightness.isDark`): it decides the colour of the text on it. */
    fun isDark(hex: String): Boolean {
        val (r, g, b) = listOf(1, 3, 5).map { hex.substring(it, it + 2).toInt(16) }
        return 0.299 * r + 0.587 * g + 0.114 * b < 127.5
    }

    fun css(background: String, foreground: String, dark: Boolean, palette: List<String>, styled: Boolean): String {
        val vars = buildString {
            append("--agterm-background: $background; --agterm-foreground: $foreground;")
            palette.forEachIndexed { i, c -> append(" --agterm-color-$i: $c;") }
        }
        val scheme = if (styled) "color-scheme: ${if (dark) "dark" else "light"}; color: $foreground; " else ""
        return ":where(html) { $scheme$vars }"
    }

    /** The iPhone's palette (`PhonePageTheme`): black, red, green, yellow, blue, purple, cyan, gray, gray, the same six, white. */
    fun palette(dark: Boolean): List<String> {
        val six = if (dark) listOf("#ff453a", "#32d74b", "#ffd60a", "#0a84ff", "#bf5af2", "#64d2ff")
                  else listOf("#ff3b30", "#34c759", "#ffcc00", "#007aff", "#af52de", "#32ade6")
        val gray = if (dark) "#98989d" else "#8e8e93"
        return listOf("#000000") + six + listOf(gray, gray) + six + listOf("#ffffff")
    }
}
