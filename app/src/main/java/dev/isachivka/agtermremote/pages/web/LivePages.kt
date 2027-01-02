package dev.isachivka.agtermremote.pages.web

import android.content.Context
import dev.isachivka.agtermremote.pages.PaneVisit
import dev.isachivka.agtermremote.pages.VisitPage
import dev.isachivka.agtermremote.pages.review.PageColors
import dev.isachivka.agtermremote.pages.review.PageServeClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The web views of one visit, kept outside the screen so that turning the phone over loses nothing. A page that
 * leaves the visit takes its web view and what it stored with it.
 */
class LivePages(private val app: Context, private val visit: PaneVisit, scope: CoroutineScope) {
    private val live = mutableMapOf<Pair<String, Int>, LivePage>()

    init {
        visit.onCommand = { page, action ->
            live[page.id to page.offer]?.let {
                when (action) {
                    "reloadOriginal" -> it.load()
                    "reloadCurrent" -> it.reload()
                    "back" -> it.back()
                    "forward" -> it.forward()
                }
            }
        }
        scope.launch {
            visit.state.first { s ->
                val here = s.pages.map { it.offered.id to it.offered.offer }
                (live.keys - here.toSet()).forEach { live.remove(it)?.close() }
                s.over != null
            }
        }
    }

    /** The owner is choosing files for one of them. */
    val choosing get() = live.values.any { it.choosing != null }

    /** The web view of [page], made and loading if there is none yet. */
    fun of(page: VisitPage, colors: PageColors): LivePage = live.getOrPut(page.offered.id to page.offered.offer) {
        val client = page.client
        LivePage(
            app = app,
            page = page.offered.id,
            spec = requireNotNull(page.spec),
            fetch = { path -> client?.fetch(path) ?: throw PageServeClient.Lost("no channel") },
            bridge = { visit.request(page, it) },
            dial = { visit.dial(page) },
            colors = colors,
            onLoad = { visit.loaded(page.offered, it) },
        )
    }
}
