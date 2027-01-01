package dev.isachivka.agtermremote.agterm

/**
 * Which page is over a pane, as on the Mac: one opened for a pane covers that pane, and one opened for the
 * whole session covers both.
 *
 * Returns the pane to take from the Mac for it, or null when the terminal of [shown] is free. That pane is
 * not always [shown]: agterm hands a page over the whole session to whoever holds the left one.
 *
 * [passed] are the pages the owner went past to the terminal, by id.
 */
fun BridgeSession.coverOf(shown: Pane, passed: Set<String> = emptySet()): Pane? = pageOver(shown, passed)?.pane

/** The page [coverOf] is about. */
fun BridgeSession.pageOver(shown: Pane, passed: Set<String> = emptySet()): SessionPage? {
    val open = pages.filter { !it.hidden && it.id !in passed }
    // agterm draws a pane's own page above one over the whole session.
    return open.firstOrNull { !it.wide && it.pane == shown } ?: open.firstOrNull { it.wide }
}

/** The pages that are over the other pane alone. The left pane comes with them even when it is taken for a page over both. */
fun BridgeSession.pagesBeside(shown: Pane): Set<String> = pages.filter { !it.wide && it.pane != shown }.map { it.id }.toSet()

/** Whether the pane toggle leads to a page that is not the one over [shown]. */
fun BridgeSession.waitsBeside(shown: Pane, passed: Set<String> = emptySet()): Boolean =
    pageOver(shown.other, passed).let { it != null && it.id != pageOver(shown, passed)?.id }

/** What is taken from the Mac together with [pane]: its own pages, and with the left one those over the session. */
fun BridgeSession.pagesWith(pane: Pane): Set<String> = pages.filter { it.pane == pane && !it.hidden }.map { it.id }.toSet()

val Pane.other: Pane get() = if (this == Pane.Left) Pane.Right else Pane.Left
