// Adapted from agdroid (MIT, Copyright (c) 2026 Viktor Usachev). See THIRD_PARTY.md, entry "agdroid: HTML pages".
package dev.isachivka.agtermremote.pages.web

import android.content.ActivityNotFoundException
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.isachivka.agtermremote.R
import dev.isachivka.agtermremote.pages.review.OutsideLink
import dev.isachivka.agtermremote.pages.review.PageColors
import dev.isachivka.agtermremote.ui.AppIcons

/** A [LivePage] on the screen, with its history buttons when agterm was asked for them. [belowError]: what else to offer when it did not load. */
@Composable
fun PageWeb(page: LivePage, colors: PageColors, modifier: Modifier = Modifier, belowError: @Composable () -> Unit = {}) {
    val context = LocalContext.current
    LaunchedEffect(page, colors) { page.wear(colors) }
    DisposableEffect(page) { onDispose { page.detach() } }
    val choose = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { page.chosen(it) }
    page.choosing?.let { choice ->
        LaunchedEffect(choice) {
            if (choice.asked) return@LaunchedEffect
            choice.asked = true
            try { choose.launch(arrayOf("*/*")) } catch (_: ActivityNotFoundException) { page.chosen(emptyList()) }
        }
    }
    // on only while there is somewhere to go back to, or the system would show the screen leaving
    BackHandler(enabled = page.canBack) { page.back() }
    Column(modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth().background(MaterialTheme.colorScheme.background), contentAlignment = Alignment.Center) {
            val web = page.web
            if (web != null) key(web) {
                AndroidView({ page.attach(context); web }, Modifier.fillMaxSize().testTag(TAG_PAGE_WEB))
            }
            val error = page.error
            if (error != null) Column(
                Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).verticalScroll(rememberScrollState()).padding(24.dp).testTag(TAG_PAGE_ERROR),
                verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(stringResource(R.string.page_load_failed), style = MaterialTheme.typography.titleMedium)
                Text(error.get(context), Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                Button(onClick = page::load, Modifier.padding(top = 16.dp)) { Text(stringResource(R.string.page_reload)) }
                belowError()
            } else if (page.loading) CircularProgressIndicator()
        }
        if (page.spec.navigation) Row(Modifier.fillMaxWidth().testTag(TAG_PAGE_NAV), Arrangement.SpaceEvenly) {
            IconButton(page::back, enabled = page.canBack) { Icon(painterResource(AppIcons.ArrowBack), stringResource(R.string.page_back)) }
            IconButton(page::forward, enabled = page.canForward) { Icon(painterResource(AppIcons.ArrowBack), stringResource(R.string.page_forward), Modifier.scale(-1f, 1f)) }
            IconButton(page::reload) { Icon(painterResource(AppIcons.Refresh), stringResource(R.string.page_reload)) }
        }
    }
    page.outside?.let { OutsideLink(it) { page.outside = null } }
}

const val TAG_PAGE_WEB = "page-web"
const val TAG_PAGE_ERROR = "page-error"
const val TAG_PAGE_NAV = "page-nav"
