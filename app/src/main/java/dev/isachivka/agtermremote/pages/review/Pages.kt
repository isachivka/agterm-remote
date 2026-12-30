// Adapted from agdroid (MIT, Copyright (c) 2026 Viktor Usachev). See THIRD_PARTY.md, entry "agdroid: the review core".
package dev.isachivka.agtermremote.pages.review

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.util.Base64

/** Frames of the `page-serve` channel: NDJSON, multiplexed by `id`. */
sealed interface PageServeFrame {
    val id: Int
    data class Head(override val id: Int, val mimeType: String) : PageServeFrame
    data class Chunk(override val id: Int, val data: ByteArray) : PageServeFrame
    data class End(override val id: Int) : PageServeFrame
    data class Failure(override val id: Int, val error: String) : PageServeFrame
    /** The Mac's answer to `bridge`: a JSON string `{ok, result?, error?}`. */
    data class Reply(override val id: Int, val response: String) : PageServeFrame
    /** The origin's word about a review; it answers no request ([id] is always 0). */
    data class Review(override val id: Int, val push: ReviewPush) : PageServeFrame
    /** Unknown ones: the phone does not ask for them and skips them. */
    data class Other(override val id: Int, val kind: String) : PageServeFrame

    companion object {
        /** The limit of a line, the same as the Mac's (`maxFrameBytes`): anything longer means a broken channel. */
        const val MAX_LINE = 256 * 1024

        fun resource(id: Int, path: String) = buildJsonObject { put("id", id); put("kind", "resource"); put("path", path) }.toString()
        fun bridge(id: Int, request: String) = buildJsonObject { put("id", id); put("kind", "bridge"); put("request", request) }.toString()
        fun review(id: Int, request: String) =
            buildJsonObject { put("id", id); put("kind", "review"); put("data", Base64.getEncoder().encodeToString(request.toByteArray())) }.toString()
        fun cancel(id: Int) = buildJsonObject { put("id", id); put("kind", "cancel") }.toString()

        /** null: the line is not a frame (broken), and the channel closes. */
        fun parse(line: String): PageServeFrame? {
            val o = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return null
            val id = (o["id"] as? JsonPrimitive)?.intOrNull ?: return null
            fun s(k: String) = (o[k] as? JsonPrimitive)?.contentOrNull
            return when (val kind = s("kind")) {
                "head" -> Head(id, s("mimeType") ?: "application/octet-stream")
                "chunk" -> runCatching { Chunk(id, Base64.getDecoder().decode(s("data").orEmpty())) }.getOrNull()
                "end" -> End(id)
                "failure" -> Failure(id, s("error").orEmpty())
                "reply" -> Reply(id, s("response") ?: return null)
                // a push a newer agterm added says nothing here; it is no reason to end the channel
                "review.push" -> runCatching { ReviewJson.push(Base64.getDecoder().decode(s("data").orEmpty())) }.getOrNull()?.let { Review(id, it) } ?: Other(id, kind)
                null -> null
                else -> Other(id, kind)
            }
        }
    }
}

/** Addresses of pages in WebView: a made-up https origin per page; the path is the absolute path on the Mac. */
object PageOrigin {
    /** `.invalid` never resolves on a network: the phone serves everything under this host from the channel. */
    fun host(page: String) = page.lowercase() + ".agterm-page.invalid"
    fun url(page: String, path: String) = "https://" + host(page) + encodePath(path)
    private fun encodePath(path: String) = path.split('/').joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
}
