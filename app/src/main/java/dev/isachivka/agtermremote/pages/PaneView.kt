package dev.isachivka.agtermremote.pages

import dev.isachivka.agtermremote.wire.WireException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.IOException

/** A question on this phone, and whether its answer is on its way. */
data class Asked(val question: Question, val sent: Boolean = false)

data class PaneViewState(
    /** The pages agterm handed over, the newest last. */
    val pages: List<OfferedPage> = emptyList(),
    /** The questions waiting, the oldest first. */
    val questions: List<Asked> = emptyList(),
)

/**
 * One pane's pages and questions while this phone holds the pane.
 *
 * **While it holds the pane, every question for that pane comes here and nowhere else**, so whatever
 * shows this must show the questions too: one left undrawn is a command on the Mac waiting for nobody.
 */
class PaneView(
    private val stream: PageStream,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** The frames of a page's own channel, for whoever draws that page. Called on the reading thread. */
    private val onPage: (PageEvent) -> Unit = {},
) {
    private val _state = MutableStateFlow(PaneViewState())
    val state: StateFlow<PaneViewState> = _state.asStateFlow()

    /**
     * Follows the pane until it ends, and says why. Cancelling it gives the pane back.
     *
     * A connection that breaks is a [WireException], as everywhere: the pages are back on the Mac within
     * the bridge's patience, and this phone only knows that it cannot reach them.
     */
    suspend fun run(): ViewEnd = try {
        coroutineScope {
            val beats = launch(io) {
                while (isActive) {
                    delay(PageStream.BEAT_EVERY_MS)
                    // The reader reports a broken connection, with its reason.
                    runCatching { stream.beat() }
                }
            }
            // Interruptible, because a read waiting for the bridge does not hear a cancellation.
            runInterruptible(io) { read() }.also { beats.cancel() }
        }
    } catch (e: IOException) {
        // What a stream says when the cancellation interrupts it is not a failure to report.
        currentCoroutineContext().ensureActive()
        throw e
    } finally {
        _state.value = PaneViewState()
        stream.close()
    }

    /** Sends the answer. The question goes when agterm takes it down, not before. */
    suspend fun answer(question: Question, answer: Answer) {
        _state.update { s ->
            s.copy(questions = s.questions.map { if (it.question == question) it.copy(sent = true) else it })
        }
        withContext(io) { stream.answer(question, answer) }
    }

    suspend fun giveBack() = withContext(io) { stream.giveBack() }

    private fun read(): ViewEnd {
        while (true) {
            val event = stream.next()
            if (event is PageEvent.Ended) return event.why
            take(event)
            onPage(event)
        }
    }

    private fun take(event: PageEvent) = when (event) {
        is PageEvent.Offered -> _state.update { s ->
            s.copy(pages = s.pages.filterNot { it.id == event.page.id } + event.page)
        }
        is PageEvent.Closed -> _state.update { s -> s.copy(pages = s.pages.filterNot { it.id == event.page }) }
        is PageEvent.Asked -> _state.update { s ->
            s.copy(questions = s.questions.filterNot { it.question.id == event.question.id } + Asked(event.question))
        }
        is PageEvent.AskGone -> _state.update { s ->
            s.copy(questions = s.questions.filterNot { it.question.id == event.id })
        }
        else -> Unit
    }
}
