package dev.isachivka.agtermremote.pages

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.isachivka.agtermremote.R
import dev.isachivka.agtermremote.agterm.BridgeSession
import dev.isachivka.agtermremote.agterm.Pane
import dev.isachivka.agtermremote.agterm.PaneToggle
import dev.isachivka.agtermremote.agterm.SessionLink
import dev.isachivka.agtermremote.agterm.copyFor
import dev.isachivka.agtermremote.agterm.pageOver
import dev.isachivka.agtermremote.agterm.pagesBeside
import dev.isachivka.agtermremote.pages.review.ReviewExit
import dev.isachivka.agtermremote.pages.review.ReviewPane
import dev.isachivka.agtermremote.pages.review.ReviewScreen
import dev.isachivka.agtermremote.pages.review.pageColors
import dev.isachivka.agtermremote.pages.web.LivePages
import dev.isachivka.agtermremote.pages.web.PageSource
import dev.isachivka.agtermremote.pages.web.PageWeb
import dev.isachivka.agtermremote.ui.AppIcons
import dev.isachivka.agtermremote.ui.theme.AppTheme

/** What the screen of a page lets the owner do besides the page itself. */
class PaneActions(
    /** To the list. The page stays open on the Mac. */
    val back: () -> Unit,
    /** The pages are over: on to what is under them. */
    val done: () -> Unit,
    /** To the terminal under a page that is still open. */
    /** To the terminal under this page, or under all there was. */
    val terminal: (page: String?) -> Unit,
    val again: () -> Unit,
    val togglePane: () -> Unit,
    /** To the session whose link was tapped in the page. */
    val session: (SessionLink) -> Unit,
)

/**
 * A page over one pane of the Mac, in place of that pane's terminal, and the questions asked of it meanwhile.
 *
 * **Leaving gives the pane back and ends nothing.** Ending a page is a button of its own, because a command
 * on the Mac may be waiting for the answer.
 */
@Composable
fun PaneScreen(
    visit: PaneVisit,
    live: LivePages,
    session: BridgeSession,
    shown: Pane,
    /** Another page waits over the other pane. */
    waiting: Boolean,
    /** The pages the owner went past to the terminal, by id. */
    passed: Set<String>,
    actions: PaneActions,
    modifier: Modifier = Modifier,
) {
    val state by visit.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var screen by remember(visit) { mutableStateOf<ReviewScreen?>(null) }
    BackHandler(onBack = actions.back)

    val over = state.over
    if (over?.leadsOn == true) {
        LaunchedEffect(visit) {
            val sent = when {
                over is VisitEnd.Done && over.exit == ReviewExit.SUBMIT -> R.string.pane_review_sent
                over is VisitEnd.Closed && over.answered -> R.string.pane_answer_sent
                else -> null
            }
            sent?.let { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
            actions.done()
        }
        return
    }

    // With the left pane come its own pages too, which are not over the right one.
    val beside = session.pagesBeside(shown) + passed
    val expected = session.pageOver(shown, passed)?.id
    val here = state.pages.filter { it.offered.id !in beside }
    val page = here.filter { !it.hidden }.let { open -> open.firstOrNull { it.offered.id == expected } ?: open.lastOrNull() }
    // While one is still expected, it is on its way.
    val nothingHere = over == null && here.isEmpty() && state.pages.isNotEmpty() && expected == null
    LaunchedEffect(nothingHere) { if (nothingHere) actions.done() }
    var ending by remember(page?.offered?.id, page?.offered?.offer) { mutableStateOf(false) }
    val colors = pageColors(page?.spec?.backgroundColor)
    val web = page?.takeIf { it.spec != null && it.spec.source !is PageSource.Other }
        ?.let { p -> remember(live, p.offered.id, p.offered.offer) { live.of(p, colors) } }
    web?.session?.let { link ->
        LaunchedEffect(link) {
            web.session = null
            actions.session(link)
        }
    }
    Column(modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = actions.back, Modifier.testTag(TAG_PANE_RETURN)) {
                Icon(painterResource(AppIcons.ArrowBack), stringResource(R.string.nav_back), tint = MaterialTheme.colorScheme.onSurface)
            }
            // A page writes its own title, so a link's says under it whose site this really is.
            val site = web?.site
            val heading = (web?.heading ?: site ?: page?.title.orEmpty()).ifEmpty { session.name }
            val place = listOf(session.workspace, session.name).filter { it.isNotEmpty() }.joinToString(" / ")
            Column(Modifier.weight(1f)) {
                Text(heading, style = MaterialTheme.typography.titleMedium, lineHeight = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    site ?: place,
                    if (site != null) Modifier.testTag(TAG_PANE_SITE) else Modifier,
                    style = MaterialTheme.typography.bodySmall,
                    lineHeight = 16.sp,
                    color = AppTheme.colors.onSurfaceSubtle,
                    maxLines = 1,
                    overflow = if (site != null) TextOverflow.MiddleEllipsis else TextOverflow.Ellipsis,
                )
            }
            PaneToggle(shown, waiting, actions.togglePane)
            if (page?.review != null) {
                TextButton(onClick = { ending = true }, Modifier.testTag(TAG_PANE_CANCEL), enabled = screen?.canCancel == true) {
                    Text(stringResource(R.string.pane_end_review))
                }
            }
            if (page != null && page.review == null) {
                TextButton(onClick = { ending = true }, Modifier.testTag(TAG_PANE_CLOSE)) { Text(stringResource(R.string.pane_end_page)) }
            }
        }
        when {
            over != null -> {
                val missed = missedBy(state).filter { it != R.string.pane_unconfirmed }.map { stringResource(it) }
                Message(
                    (listOf(wordsFor(over)) + missed).joinToString("\n\n"),
                    onTerminal = { actions.terminal(null) }.takeIf { over != VisitEnd.Ended(ViewEnd.Session) },
                    onAgain = actions.again.takeIf { canComeBack(over) },
                )
            }
            page?.review != null -> key(page.offered.id, page.offered.offer) {
                ReviewPane(
                    page = page.offered.id,
                    title = page.title,
                    review = page.review,
                    onLoad = { visit.loaded(page.offered, it) },
                    onLeave = { actions.terminal(page.offered.id) },
                    onScreen = { screen = it },
                    modifier = Modifier.weight(1f),
                    belowError = { ToTerminal { actions.terminal(page.offered.id) } },
                )
            }
            page != null && web != null -> key(web) { PageWeb(web, colors, Modifier.weight(1f)) { ToTerminal { actions.terminal(page.offered.id) } } }
            page != null -> Centred(R.string.pane_cannot_draw) { ToTerminal { actions.terminal(page.offered.id) } }
            here.isNotEmpty() -> Centred(R.string.pane_hidden) {
                Button(onClick = { visit.show(here.last().offered) }, Modifier.padding(top = 16.dp)) {
                    Text(stringResource(R.string.pane_show))
                }
                ToTerminal { actions.terminal(null) }
            }
            else -> Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) {
                CircularProgressIndicator(Modifier.testTag(TAG_PANE_WAITING))
            }
        }
    }
    if (ending && page != null) {
        EndDialog(
            review = page.review != null,
            onKeep = actions.back,
            onEnd = {
                ending = false
                if (page.review != null) screen?.cancel(sure = true) else visit.dismiss(page.offered)
            },
            onDismiss = { ending = false },
        )
    }
    state.questions.firstOrNull()?.let { asked ->
        QuestionDialog(
            asked,
            kept = visit.drafts[asked.question.id],
            onDraft = { visit.drafts[asked.question.id] = it },
            onReturn = actions.back,
            onAnswer = visit::answer,
        )
    }
}

/** Ending cannot be undone and answers a waiting command with nothing, so it is asked every time. */
@Composable
private fun EndDialog(review: Boolean, onKeep: () -> Unit, onEnd: () -> Unit, onDismiss: () -> Unit) = AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(if (review) R.string.pane_end_review_title else R.string.pane_end_page_title)) },
    text = { Text(stringResource(if (review) R.string.pane_end_review_text else R.string.pane_end_page_text)) },
    confirmButton = { TextButton(onKeep, Modifier.testTag(TAG_PANE_KEEP)) { Text(stringResource(R.string.pane_keep_open)) } },
    dismissButton = {
        TextButton(onEnd, Modifier.testTag(TAG_PANE_END)) {
            Text(stringResource(if (review) R.string.pane_end_review else R.string.pane_end_page), color = MaterialTheme.colorScheme.error)
        }
    },
)

@Composable
private fun Centred(@StringRes text: Int, below: @Composable () -> Unit = {}) =
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp), Arrangement.Center, Alignment.CenterHorizontally) {
        Text(stringResource(text), textAlign = TextAlign.Center)
        below()
    }

@Composable
private fun Message(words: String, onTerminal: (() -> Unit)?, onAgain: (() -> Unit)?) =
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp), Arrangement.Center, Alignment.CenterHorizontally) {
        Text(words, Modifier.testTag(TAG_PANE_OVER), textAlign = TextAlign.Center)
        if (onAgain != null) {
            Button(onClick = onAgain, Modifier.padding(top = 16.dp).testTag(TAG_PANE_AGAIN)) { Text(stringResource(R.string.pane_again)) }
        }
        onTerminal?.let { ToTerminal(it) }
    }

@Composable
private fun ToTerminal(onClick: () -> Unit) =
    TextButton(onClick, Modifier.padding(top = 8.dp).testTag(TAG_PANE_TERMINAL)) { Text(stringResource(R.string.pane_terminal)) }

@Composable
private fun wordsFor(over: VisitEnd): String = when (over) {
    is VisitEnd.Ended -> stringResource(wordsOf(over.why))
    // The caller closes the screen instead.
    is VisitEnd.Done, is VisitEnd.Closed -> ""
    VisitEnd.Unconfirmed -> stringResource(R.string.pane_unconfirmed)
    is VisitEnd.Unreachable -> stringResource(copyFor(over.failure))
    // An empty reason is a bridge that said no and nothing else.
    is VisitEnd.Refused -> over.reason.ifEmpty { stringResource(R.string.pane_lost) }
}

@StringRes
internal fun wordsOf(why: ViewEnd): Int = when (why) {
    ViewEnd.Returned -> R.string.pane_returned
    ViewEnd.Taken -> R.string.pane_taken
    ViewEnd.Session -> R.string.pane_session_closed
    ViewEnd.Unsupported -> R.string.pane_unsupported
    ViewEnd.Lost, ViewEnd.Other -> R.string.pane_lost
    ViewEnd.Empty -> R.string.pane_empty
    ViewEnd.Slow -> R.string.pane_slow
}

/** An end after which nothing is left to show or to say: the terminal under the page comes next. */
internal val VisitEnd.leadsOn: Boolean
    get() = this is VisitEnd.Done || this is VisitEnd.Closed || this == VisitEnd.Ended(ViewEnd.Empty)

/** What the owner has to know after a visit besides how it ended. */
internal fun missedBy(state: VisitState): List<Int> = listOfNotNull(
    R.string.pane_unconfirmed.takeIf { state.over == VisitEnd.Unconfirmed },
    R.string.pane_text_missing.takeIf { state.textMissing },
    R.string.pane_still_open.takeIf { state.stillOpen },
)

/** [missedBy] of a visit whose screen is gone. */
@Composable
fun MissedNotice(missed: List<Int>, onRead: () -> Unit) {
    if (missed.isEmpty()) return
    AlertDialog(
        onDismissRequest = onRead,
        confirmButton = { TextButton(onClick = onRead) { Text(stringResource(R.string.pane_missed_ok)) } },
        title = { Text(stringResource(R.string.pane_missed_title)) },
        text = { Text(missed.map { stringResource(it) }.joinToString("\n\n")) },
    )
}

/** Whether taking the pane once more can show something. */
internal fun canComeBack(over: VisitEnd): Boolean = when (over) {
    is VisitEnd.Ended -> over.why !in setOf(ViewEnd.Session, ViewEnd.Unsupported, ViewEnd.Empty)
    is VisitEnd.Done, is VisitEnd.Closed -> false
    VisitEnd.Unconfirmed, is VisitEnd.Unreachable, is VisitEnd.Refused -> true
}

const val TAG_PANE_RETURN = "pane-return"
const val TAG_PANE_CANCEL = "pane-cancel"
const val TAG_PANE_CLOSE = "pane-close"
const val TAG_PANE_KEEP = "pane-keep"
const val TAG_PANE_END = "pane-end"
const val TAG_PANE_SITE = "pane-site"
const val TAG_PANE_WAITING = "pane-waiting"
const val TAG_PANE_OVER = "pane-over"
const val TAG_PANE_AGAIN = "pane-again"
const val TAG_PANE_TERMINAL = "pane-terminal"
