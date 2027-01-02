package dev.isachivka.agtermremote.agterm

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.isachivka.agtermremote.R
import dev.isachivka.agtermremote.pages.MissedNotice
import dev.isachivka.agtermremote.pages.PaneActions
import dev.isachivka.agtermremote.pages.PaneScreen
import dev.isachivka.agtermremote.pages.PaneVisitViewModel
import dev.isachivka.agtermremote.pairing.PairedLaptop
import dev.isachivka.agtermremote.pairing.PhoneIdentity

/** The activity's one [AgtermViewModel]: the terminal and Settings see the same connection. */
@Composable
fun agtermViewModel(): AgtermViewModel {
    val context = LocalContext.current.applicationContext
    return viewModel(factory = viewModelFactory { initializer { AgtermViewModel(context) } })
}

/** The activity's one [PaneVisitViewModel], for the same reason. */
@Composable
fun paneVisitViewModel(): PaneVisitViewModel {
    val context = LocalContext.current.applicationContext
    return viewModel(factory = viewModelFactory { initializer { PaneVisitViewModel(context) { connect(context) } } })
}

/** How long a page opened on the Mac may go unseen over an open session. */
private const val LABELS_MS = 5_000L

/** How often a page that is sending its answer is asked whether it is done, when another is to take its place. */
private const val ANSWER_MS = 300L

/**
 * Assembles the module: the paired profile, the phone's own key, the connection, the screen.
 *
 * The connection is opened lazily and lives in [AgtermViewModel], so neither a rotation nor a visit to
 * Settings costs a new handshake. Settings shows that connection and can end it, so it has to be there.
 * It is released when the activity is finished for good; see that file for why it is a ViewModel and
 * specifically not `rememberSaveable`.
 *
 * The connection is not held for the life of the process: an open mTLS session to the owner's laptop
 * is not a thing to keep alive in the background on the chance they come back.
 */
@Composable
fun AgtermHost(
    onPair: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val model = agtermViewModel()
    val sessions = model.sessions

    val state by sessions.state.collectAsStateWithLifecycle()
    val typing by sessions.typing.collectAsStateWithLifecycle()
    val draft by sessions.draft.collectAsStateWithLifecycle()
    val fit by sessions.fit.collectAsStateWithLifecycle()
    val paneShown by sessions.paneShown.collectAsStateWithLifecycle()
    val recalibrated by sessions.recalibrated.collectAsStateWithLifecycle()
    val link by sessions.link.collectAsStateWithLifecycle()
    val mutation by sessions.mutation.collectAsStateWithLifecycle()
    val opened by sessions.opened.collectAsStateWithLifecycle()
    val limits by sessions.limits.collectAsStateWithLifecycle()

    // **Refresh whenever the list BECOMES VISIBLE**, which is entry and the return from a session as
    // one event rather than two call sites that must both remember. The owner asked for the listing
    // to be refreshed every time he sees it, the return from a session included.
    //
    // This replaced `LaunchedEffect(model)`, which fired once per ViewModel - so returning from a
    // session, which remounts nothing, left them looking at a listing as old as when they opened it.
    //
    // Keyed on the predicate rather than on the state, so the fetch cannot re-trigger itself: see
    // showsList, which stays true across Loading -> Sessions and across a refresh. A rotation does not
    // re-fetch either, because the predicate does not change across one.
    val listOnScreen = showsList(state)
    // The limits card under the list follows the listing, on the same connection - after it rather
    // than beside it, because the list is what the owner came for.
    LaunchedEffect(listOnScreen) {
        if (listOnScreen) {
            sessions.refresh().join()
            sessions.loadLimits()
        }
    }

    val renaming by sessions.renaming.collectAsStateWithLifecycle()

    // The platform's picker, as with pairing: no permission, no dependency, and the owner already knows
    // how it works. `OpenMultipleDocuments` rather than `GetContent` because it gives stable URIs we
    // can read the display name from, which is the basename the bridge sanitises - and *multiple*
    // because one pick per photograph was the whole complaint. The list comes back in
    // the order he tapped, and that is the order the paths take in the box.
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            // Read on a background thread: a file is up to sixteen megabytes and the main thread is
            // drawing a terminal. The bytes never touch disk on this side and are not logged.
            scope.launch {
                val picked = withContext(Dispatchers.IO) { uris.mapNotNull { readPicked(context, it) } }
                if (picked.isNotEmpty()) sessions.sendFiles(picked)
            }
        }
    }

    // Which session has its voice panel open. By id, so the next session never opens with a live microphone button.
    val voiceSession = androidx.compose.runtime.saveable.rememberSaveable {
        mutableStateOf<String?>(null)
    }
    val headset by HeadsetService.state.collectAsStateWithLifecycle()
    var recording by remember { mutableStateOf(false) }

    val visits = paneVisitViewModel()
    // **Coming back to this screen re-asks the one question only the settings screen can change.**
    //
    // `NotPaired` is deliberately not a list - refreshing under a screen with a button on it would
    // fight the button - so the effect above never fires for it. But the only way out of NotPaired is
    // the settings screen, and the owner arrives here FROM it: they unpaired, paired again, the phone
    // came back to the terminal, and the terminal still said no laptop was paired until the process
    // was killed. Measured on real hardware on the first day this was installed.
    //
    // Keyed on Unit: this composable is disposed while settings are up and rebuilt on return, so
    // "once per composition" is exactly "once per arrival". The refresh reads the store through the
    // ViewModel's `connect`, so a laptop stored a second ago is the one it connects to.
    //
    // Widened from NotPaired alone: after an unpair the terminal is left in whatever state the dying
    // connection produced - Disconnected, or Failed with the pinned door saying no - and coming back
    // from a fresh pairing into THAT state also showed nothing until the process was killed. Any
    // state that is not a live list is re-asked on entry; a live list refreshes through the effect
    // above.
    //
    // Except a Disconnect the owner pressed. The button is in Settings, so they come back here right
    // after it, and asking again would undo it. A new pairing does not wait here: see pairingChanged.
    //
    // And except an open session, which a rotation brings here again.
    LaunchedEffect(Unit) {
        val open = (state as? AgtermUiState.Sessions)?.watching != null
        // A page that is still here while its link heals: the healing brings its session back, a refresh only the list.
        if (!listOnScreen && !open && visits.visit == null && state != AgtermUiState.Disconnected) sessions.refresh()
    }

    LifecycleStartEffect(visits) {
        visits.visible()
        onStopOrDispose { visits.hidden() }
    }
    MissedNotice(visits.notices, visits::read)
    // A page may open or close on the Mac while its session is on the screen, and the screen's own poll does not say so.
    val watching = (state as? AgtermUiState.Sessions)?.watching
    val watched = watching?.id
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(watched, owner) {
        if (watched != null) owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                delay(LABELS_MS)
                sessions.refreshPages().join()
            }
        }
    }

    val leave = {
        voiceSession.value = null
        sessions.leave(visits::away)
        Unit
    }
    // **A page covers its pane here as it does on the Mac**, so the terminal under it is not drawn at all. Only a
    // recording is let finish first: a page opened on the Mac must not cut a sentence off.
    val cover = watching?.coverOf(paneShown, visits.passed).takeUnless { recording }
    val visit = visits.visit
    LaunchedEffect(watched, paneShown, cover, visit == null) {
        // No session is also a link that broke and is being healed, and a page outlives that.
        watching?.let { while (!visits.follow(it, paneShown, cover)) delay(ANSWER_MS) }
    }
    if (visit != null) {
        LaunchedEffect(mutation) {
            // Its note is drawn over the terminal, which is not on the screen.
            if (mutation == MutationNote.PaneFailed) {
                Toast.makeText(context, R.string.agterm_notice_pane_failed_body, Toast.LENGTH_LONG).show()
                sessions.dismissMutationNote()
            }
        }
        val session = watching ?: checkNotNull(visits.session)
        val past = { page: String? ->
            visits.pass(visits.holds()?.let(session::pagesWith).orEmpty(), page)
            if (watching != null) sessions.refreshPages()
        }
        // Nothing of one visit, its end included, may be read as another's.
        key(visit) {
            PaneScreen(
                visit = visit,
                live = checkNotNull(visits.live),
                session = session,
                shown = paneShown,
                waiting = session.waitsBeside(paneShown, visits.passed),
                passed = visits.passed,
                actions = PaneActions(
                    back = {
                        visits.close()
                        leave()
                    },
                    done = { past(null) },
                    terminal = past,
                    again = visits::again,
                    togglePane = sessions::togglePane,
                    session = { link -> sessions.show(link.id, link.pane, from = session.id, onLeave = visits::away) },
                ),
                modifier = modifier,
            )
        }
        return
    }
    if (cover != null) {
        // One frame, until the effect above has run: the terminal must not flash under its page.
        Box(modifier.fillMaxSize())
        return
    }

    AgtermScreen(
        onOpenReview = { session, pane ->
            visits.anew()
            sessions.watch(session, pane)
            // Asked for by name, so it comes even if it was hidden on the Mac.
            visits.open(session, pane)
        },
        voice = when {
            headset.active -> VoiceChrome.Headset
            watched != null && voiceSession.value == watched -> VoiceChrome.Talk
            else -> VoiceChrome.Closed
        },
        waiting = watching?.waitsBeside(paneShown, visits.passed) == true,
        onVoicePanel = { open -> voiceSession.value = if (open) watched else null },
        voicePanel = { session ->
            VoicePanel(session, open = { connect(context) }, onClose = { voiceSession.value = null }, onRecording = { recording = it })
        },
        state = state,
        onRefresh = { sessions.refresh() },
        onOpen = {
            visits.anew()
            sessions.open(it)
        },
        onCloseSession = leave,
        onFitToPhone = { boxWidthDp, charMilliDp, recalibrate ->
            sessions.fitToPhone(boxWidthDp, charMilliDp, recalibrate)
        },
        onRestoreWindow = { sessions.restoreWindow() },
        fit = fit,
        typing = typing,
        draft = draft,
        onOpenTyping = { sessions.openTyping() },
        onCloseTyping = { sessions.closeTyping() },
        onDraftChange = { sessions.editDraft(it) },
        onSendText = { sessions.type(text = it) },
        onSendKey = { sessions.type(key = it) },
        // Two calls, ordered, the Return only if the text landed - see AgtermSessions.runMacro.
        onRunMacro = { sessions.runMacro(it) },
        onPickFile = { runCatching { pickFiles.launch(arrayOf("*/*")) } },
        onPair = onPair,
        onOpenSettings = onOpenSettings,
        modifier = modifier,
        // The list's remembered position lives in the ViewModel beside the terminal's, so opening a
        // session and coming back finds it where they left it.
        listAnchor = model.sessionListAnchor,
        onListAnchor = { model.sessionListAnchor = it },
        // Folded workspaces live beside the anchor, for the same reason and with the same lifetime.
        // One field in AgtermSessions, read by the poll, the keystrokes and this control alike.
        recalibrated = recalibrated,
        paneShown = paneShown,
        onTogglePane = sessions::togglePane,
        onRefit = sessions::refit,
        closedWorkspaces = model.closedWorkspaces,
        onClosedWorkspaces = { model.closedWorkspaces = it },
        // Connection state; the typing state is already passed above. The surface merges them.
        link = link,
        onDismissNotice = { sessions.dismissNotice() },
        // Creating and renaming. The dialog's subject lives in AgtermSessions rather than in the
        // composable, because "creating opens the rename dialog on what was just made" is a rule about
        // the state machine - and there it can be checked on the JVM, where there is no device.
        onCreateWorkspace = { sessions.createWorkspace() },
        onCreateSession = { sessions.createSession(it) },
        renaming = renaming,
        onBeginRename = { sessions.beginRename(it) },
        // **The dialog is NOT closed here.** Whether a rename was dispatched at all is decided in
        // AgtermSessions, and closing from out here unconditionally would discard the owner's text on
        // a name it refused to send - see dispatchRename.
        onRename = { target, label ->
            when (target) {
                is RenameTarget.Workspace -> sessions.renameWorkspace(target.id, label)
                is RenameTarget.Session -> sessions.renameSession(target.id, label)
            }
        },
        onCancelRename = { sessions.cancelRename() },
        // Destroys their work, reached only from the modal a long press opened. The when is exhaustive
        // so a third kind of target cannot ship with no destructive path behind it.
        onDelete = { target ->
            when (target) {
                is RenameTarget.Workspace -> sessions.deleteWorkspace(target.id)
                is RenameTarget.Session -> sessions.closeSession(target.id)
            }
        },
        mutation = mutation,
        onDismissMutation = { sessions.dismissMutationNote() },
        terminalVertical = model.terminalVertical,
        terminalHorizontal = model.terminalHorizontal,
        opened = opened,
        limits = limits,
        onRefreshLimits = { sessions.loadLimits(force = true) },
    )
}

/**
 * One connection, or null when there is no paired laptop.
 *
 * Null rather than an exception for the unpaired case: it is not a failure, it is the state the app
 * starts in, and the remedy is a screen rather than a retry.
 */
internal fun connect(context: Context): BridgeConnection? {
    val profile = PairedLaptop(context).read() ?: return null
    return BridgeConnection.open(profile, PhoneIdentity.keyManager())
}

/**
 * The picked file's display name and bytes, or null if it cannot be read.
 *
 * **Bounded before it is read, not after.** A four-megabyte cap that is enforced by checking the length
 * of a buffer already in memory is not a cap on memory. The size comes from the provider first, and a
 * file over the bound is never loaded.
 *
 * The name is the provider's display name, which is a caller-supplied string as far as the bridge is
 * concerned - it sanitises it there and refuses anything that could be a path. Nothing is checked twice
 * here, because a second check in a second place is a second thing to get wrong.
 */
private fun readPicked(context: Context, uri: Uri): Pair<String, ByteArray>? = runCatching {
    val resolver = context.contentResolver
    var name = "file"
    var size = -1L
    resolver.query(uri, null, null, null, null)?.use { c ->
        if (c.moveToFirst()) {
            c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }
                ?.let { if (!c.isNull(it)) name = c.getString(it) }
            c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 }
                ?.let { if (!c.isNull(it)) size = c.getLong(it) }
        }
    }
    if (size > MAX_FILE_BYTES) return null
    val bytes = resolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
    // A provider that reported no size, or lied about it, is caught here - readBytes is bounded by the
    // stream and this is the check that the bridge's own limit is not reached by surprise.
    if (bytes.size > MAX_FILE_BYTES) return null
    name to bytes
}.getOrNull()

/**
 * Mirrors `dropoff.MaxFileBytes`. The bridge enforces it; this avoids reading a file that will be
 * refused, because a cap checked against a buffer already in memory is not a cap on memory.
 *
 * Sixteen megabytes: a Pixel photograph is routinely five to ten, and the first thing anyone picks with
 * a file picker on a phone is a photograph.
 */
private const val MAX_FILE_BYTES = 16L shl 20
