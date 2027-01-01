package dev.isachivka.agtermremote.pages

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.isachivka.agtermremote.agterm.BridgeConnection
import dev.isachivka.agtermremote.agterm.Pane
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
 * It is not saved with the screen's state: taking a pane covers it on the Mac, and that is the owner's tap
 * to make, not something an app brought back from the dead does by itself.
 */
class PaneVisitViewModel(private val app: Context, private val connect: () -> BridgeConnection?) : ViewModel() {

    var visit by mutableStateOf<PaneVisit?>(null)
        private set

    /** The web pages of [visit]. */
    var live: LivePages? = null
        private set

    /** What a visit that was already left turned out to have missed. The owner has not seen it. */
    var notices by mutableStateOf<List<Int>>(emptyList())
        private set
    private val drafts = mutableMapOf<String, Draft>()
    private var asked: Pair<String, Pane>? = null
    private var last: Job? = null
    private var absence: Job? = null
    private var errand = false

    fun open(sessionId: String, pane: Pane) {
        close()
        asked = sessionId to pane
        // Its own scope and not this ViewModel's: what was typed last still has to reach the Mac after both are gone.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val next = PaneVisit(sessionId, pane, connect, scope, after = last, drafts = drafts)
        last = next.job
        live = LivePages(app, next, scope)
        visit = next
    }

    fun again() = asked?.let { (session, pane) -> open(session, pane) }

    fun close() {
        val going = visit ?: return
        visit = null
        live = null
        val over = going.state.value.over
        going.leave()
        // An end that stayed on the screen was read there.
        if (over != null && over !is VisitEnd.Done && over !is VisitEnd.Closed) return
        viewModelScope.launch { notices = (notices + missedBy(going.state.first { it.over != null })).distinct() }
    }

    fun read() { notices = emptyList() }

    /** The page itself sent the owner to another app, to confirm a sign-in for example, and waits for them here. */
    fun sentAway() { errand = true }

    /**
     * The app went out of sight. A glance at another app keeps the page; a longer absence gives it back,
     * because the owner may be at the Mac by then. An errand of the page's own may take longer.
     */
    fun hidden() {
        absence?.cancel()
        absence = viewModelScope.launch {
            delay(if (errand) ERRAND_MS else ABSENCE_MS)
            visit?.leave()
        }
    }

    fun visible() {
        absence?.cancel()
        errand = false
    }

    override fun onCleared() = close()

    private companion object {
        const val ABSENCE_MS = 15_000L
        const val ERRAND_MS = 120_000L
    }
}
