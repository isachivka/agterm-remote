package dev.isachivka.agtermremote.pages

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.isachivka.agtermremote.agterm.BridgeConnection
import dev.isachivka.agtermremote.agterm.BridgeSession
import dev.isachivka.agtermremote.agterm.Pane
import dev.isachivka.agtermremote.agterm.coverOf
import dev.isachivka.agtermremote.pages.web.LivePages
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The visit on the screen, if there is one.
 *
 * It is not saved with the screen's state: taking a pane covers it on the Mac, and that follows from the owner
 * opening a session here, not from an app brought back from the dead.
 */
class PaneVisitViewModel(
    private val app: Context,
    private val absenceMs: Long = ABSENCE_MS,
    private val choosingMs: Long = CHOOSING_MS,
    private val connect: () -> BridgeConnection?,
) : ViewModel() {

    var visit by mutableStateOf<PaneVisit?>(null)
        private set

    /** The session [visit] belongs to. */
    var session by mutableStateOf<BridgeSession?>(null)
        private set

    /** The pane that was on the screen when its page was brought here, which is not always the pane taken: see [coverOf]. */
    private var shown: Pane? = null

    /** The pages that cover nothing here until the session is opened anew: over, or gone past to the terminal. */
    var passed by mutableStateOf<Set<String>>(emptySet())
        private set

    /** The web pages of [visit]. */
    var live: LivePages? = null
        private set

    /** What a visit that was already left turned out to have missed. The owner has not seen it. */
    var notices by mutableStateOf<List<Int>>(emptyList())
        private set
    private val drafts = mutableMapOf<String, Draft>()
    private var taken: Pane? = null
    private var last: Job? = null
    private var absence: Job? = null

    /** The page went back because the app was out of sight, and comes here again with the owner. */
    private var absent = false

    /** The owner opens a session from the list: whatever is open over it covers it. */
    fun anew() { passed = emptySet() }

    /** A link leads the owner away from whatever is here. */
    fun away() {
        close()
        anew()
    }

    /**
     * Brings the page over [now] here, or lets go of the one that is no longer over it.
     *
     * [cover] is the pane to take for [now], or null for none. A page that is here stays when the list no longer has it:
     * the page itself knows first when it is over. False: a page here is sending its answer, so ask again soon.
     */
    fun follow(session: BridgeSession, now: Pane, cover: Pane?): Boolean {
        val here = visit != null && this.session?.id == session.id
        val waits = here && taken != cover && cover != null && shown == now && visit?.answering == true
        if (here && (taken == cover || shown == now && cover == null)) shown = now
        else if (waits) return false
        else if (cover != null) open(session, cover, now)
        else close()
        return true
    }

    /**
     * The owner goes on to the terminal under [page], or under what this visit showed and is over. One that showed
     * nothing was for [listed].
     */
    fun pass(listed: Set<String>, page: String? = null) {
        val seen = visit?.seen.orEmpty()
        val here = visit?.state?.value?.pages.orEmpty().map { it.offered.id }.toSet()
        passed = passed + (page?.let(::setOf) ?: (seen - here).ifEmpty { seen }.ifEmpty { listed })
        close()
    }

    /** The pane [visit] holds. */
    fun holds(): Pane? = taken.takeIf { visit != null }

    fun open(session: BridgeSession, pane: Pane, shown: Pane = pane) {
        close()
        this.session = session
        this.shown = shown
        taken = pane
        absent = false
        // Its own scope and not this ViewModel's: what was typed last still has to reach the Mac after both are gone.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val next = PaneVisit(session.id, pane, connect, scope, after = last, drafts = drafts)
        last = next.job
        live = LivePages(app, next, scope)
        visit = next
    }

    fun again() {
        open(session ?: return, taken ?: return, shown ?: return)
    }

    fun close() {
        val going = visit ?: return
        visit = null
        live = null
        val over = going.state.value.over
        going.leave()
        // An end that stayed on the screen was read there.
        if (over != null && !over.leadsOn && !absent) return
        viewModelScope.launch { notices = (notices + missedBy(going.state.first { it.over != null })).distinct() }
    }

    fun read() { notices = emptyList() }

    /**
     * The app went out of sight. A glance at another app keeps the page; a longer absence gives it back,
     * because the owner may be at the Mac by then. It is here again when they are. The system's picker is another app too.
     */
    fun hidden() {
        absence?.cancel()
        val patience = if (live?.choosing == true) choosingMs else absenceMs
        absence = viewModelScope.launch {
            delay(patience)
            visit?.takeIf { it.state.value.over == null }?.let {
                absent = true
                it.leave()
            }
        }
    }

    fun visible() {
        absence?.cancel()
        if (absent && visit != null) again()
        absent = false
    }

    override fun onCleared() = close()

    private companion object {
        const val ABSENCE_MS = 15_000L

        /**
         * Finding a file takes longer than a glance, and the page waits for it with what was typed there. Less than the
         * three minutes Android gives [dev.isachivka.agtermremote.pages.web.ChoosingService].
         */
        const val CHOOSING_MS = 170_000L
    }
}
