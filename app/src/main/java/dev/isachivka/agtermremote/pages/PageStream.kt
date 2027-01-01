package dev.isachivka.agtermremote.pages

import dev.isachivka.agtermremote.wire.WireException
import dev.isachivka.agtermremote.wire.WireFailure
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedReader
import java.io.OutputStream

/** A page agterm handed to this phone: a review or an HTML page. */
data class OfferedPage(
    val id: String,
    /** Numbers this hand-over. The bridge drops whatever is sent under an older one. */
    val offer: Int,
    /** agterm's own description, without the token that claims the page: the bridge keeps that. */
    val body: JSONObject,
)

/** Why a view ended, in the bridge's words. */
enum class ViewEnd(val wire: String) {
    /** This phone gave the pane back, or its connection went. */
    Returned("returned"),

    /** The owner, or another viewer, took the pane. */
    Taken("taken"),

    /** The session is gone. */
    Session("ended"),

    /** This agterm cannot hand a page to a phone. */
    Unsupported("unsupported"),

    /** agterm stopped answering the bridge. */
    Lost("lost"),

    /** Nothing is left to show on this pane. */
    Empty("empty"),

    /** This phone could not take the page as fast as agterm requires. */
    Slow("slow"),

    /** A newer bridge's reason, which this app has no word for. */
    Other(""),
    ;

    companion object {
        fun of(wire: String): ViewEnd = entries.firstOrNull { it.wire == wire } ?: Other
    }
}

sealed interface PageEvent {
    data class Offered(val page: OfferedPage) : PageEvent
    data class Closed(val page: String) : PageEvent

    /** agterm asks the page to do something: reload, go back, scroll. */
    data class Command(val body: JSONObject) : PageEvent

    /** One frame of the page's own channel, as agterm wrote it: a piece of a file, an answer, a push. */
    data class Served(val page: String, val offer: Int, val body: String) : PageEvent

    /** The page's channel broke. agterm offers the page again if it still wants it here. */
    data class ChannelLost(val page: String, val offer: Int) : PageEvent
    data class Asked(val question: Question) : PageEvent
    data class AskGone(val id: String) : PageEvent
    data class Ended(val why: ViewEnd) : PageEvent

    /** A beat, or something a newer bridge says that this app does not know. */
    data object Nothing : PageEvent
}

/**
 * The connection while it carries a pane's pages: newline-delimited JSON both ways, until either side
 * ends it. [dev.isachivka.agtermremote.agterm.BridgeConnection.viewPages] makes one, and the connection
 * takes no other request afterwards.
 *
 * Unlike a request and its reply, both directions run at once: [next] is called in a loop by one reader,
 * and everything else may be called from any thread.
 */
class PageStream internal constructor(
    private val reader: BufferedReader,
    private val writer: OutputStream,
    private val connection: AutoCloseable,
) : AutoCloseable {

    /** Waits for the next event. The bridge beats every few seconds, so silence ends in a [WireException]. */
    fun next(): PageEvent {
        val line = reader.readLine() ?: throw WireException(WireFailure.CannotReach)
        return try {
            served(line) ?: event(JSONObject(line))
        } catch (e: JSONException) {
            throw WireException(WireFailure.Malformed, e)
        }
    }

    /** Says this phone is still here. The bridge gives the page back to the Mac after 20 s without a line. */
    fun beat() = send(JSONObject().put("type", "beat"))

    /** Gives the pane and everything on it back to the Mac. */
    fun giveBack() = send(JSONObject().put("type", "return"))

    /**
     * Sends one request on the page's own channel. [frame] is a JSON object, and it goes as it is:
     * agterm limits a frame's length, and org.json would lengthen it by escaping every slash.
     */
    fun serve(page: OfferedPage, frame: String) = send(about(page, "serve").toString().dropLast(1) + ",\"body\":" + frame + "}")

    /** Reports what became of the page here, such as `page.state`. */
    fun report(page: OfferedPage, kind: String, body: JSONObject = JSONObject()) =
        send(about(page, "page").put("kind", kind).put("body", body))

    fun answer(question: Question, answer: Answer) {
        val body = JSONObject().put("id", question.id)
        answer.button?.let { body.put("button", it) }
        answer.text?.let { body.put("text", it) }
        answer.selected?.let { body.put("selected", JSONArray(it)) }
        send(JSONObject().put("type", "ask").put("body", body))
    }

    override fun close() = connection.close()

    private fun about(page: OfferedPage, type: String) =
        JSONObject().put("type", type).put("page", page.id).put("offer", page.offer)

    private fun send(message: JSONObject) = send(message.toString())

    private fun send(line: String) = synchronized(writer) {
        writer.write((line + "\n").toByteArray(Charsets.UTF_8))
        writer.flush()
    }

    /** A frame of a page's channel, read without org.json for the reason [serve] gives; null for any other line. */
    private fun served(line: String): PageEvent? {
        if (!line.startsWith(SERVED)) return null
        val m = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return null
        val body = m["body"] as? JsonObject ?: return null
        val head = JSONObject(JsonObject(m - "body").toString())
        return PageEvent.Served(head.optString("page"), head.optInt("offer"), body.toString())
    }

    private fun event(m: JSONObject): PageEvent = when (m.optString("type")) {
        "present" -> presented(m.optString("kind"), m.optJSONObject("body") ?: JSONObject())
        "serve" -> m.optJSONObject("body")?.let { PageEvent.Served(m.optString("page"), m.optInt("offer"), it.toString()) }
            ?: PageEvent.Nothing
        "lost" -> PageEvent.ChannelLost(m.optString("page"), m.optInt("offer"))
        "end" -> PageEvent.Ended(ViewEnd.of(m.optString("reason")))
        else -> PageEvent.Nothing
    }

    private fun presented(kind: String, body: JSONObject): PageEvent = when (kind) {
        "page.request" -> PageEvent.Offered(OfferedPage(body.getString("page"), body.getInt("offer"), body))
        "page.close" -> PageEvent.Closed(body.getString("page"))
        "page.command" -> PageEvent.Command(body)
        "ask.request" -> PageEvent.Asked(question(body))
        "ask.dismiss" -> PageEvent.AskGone(body.getString("id"))
        else -> PageEvent.Nothing
    }

    private fun question(o: JSONObject) = Question(
        id = o.getString("id"),
        offer = if (o.has("offer")) o.getInt("offer") else null,
        title = o.optString("title"),
        message = o.optString("message"),
        buttons = o.optJSONArray("buttons").objects().map {
            Question.Button(it.getString("id"), it.text("label") ?: it.getString("id"))
        },
        defaultId = o.text("defaultID"),
        cancelId = o.text("cancelID"),
        destructiveId = o.text("destructiveID"),
        remaining = if (o.has("remaining")) o.getDouble("remaining") else null,
        input = o.optJSONObject("input")?.let {
            Question.Input(it.optString("mode") == "multiline", it.optString("value"), it.text("placeholder"))
        },
        choices = o.optJSONObject("choices")?.let { c ->
            Question.Choices(
                items = c.optJSONArray("choices").objects().map {
                    Question.Choice(it.getString("id"), it.text("label") ?: it.getString("id"), it.text("subtitle"))
                },
                multiple = c.optBoolean("multiple"),
                checked = c.optJSONArray("checked")?.let { a -> (0 until a.length()).map(a::getString) }.orEmpty(),
                other = c.text("other"),
            )
        },
    )

    private fun JSONObject.text(key: String): String? = if (has(key) && !isNull(key)) getString(key) else null

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).map(::getJSONObject)

    companion object {
        /** What this build can draw. agterm keeps on the Mac what is not named here. */
        val KINDS = listOf("ask.form", "ask.other", "page.content", "page.review", "page.links", "page.forward")

        /** How the bridge begins such a line. One that begins otherwise is read the slower way. */
        private const val SERVED = "{\"type\":\"serve\""

        /** A quarter of the bridge's patience, so that one late beat does not end a page. */
        const val BEAT_EVERY_MS = 5_000L
    }
}
