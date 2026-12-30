// Adapted from agdroid (MIT, Copyright (c) 2026 Viktor Usachev). See THIRD_PARTY.md, entry "agdroid: the review core".
package dev.isachivka.agtermremote.pages.review

import android.content.Context
import dev.isachivka.agtermremote.R

/**
 * Text for a person from the core: a string resource with parameters, translated to the app's language,
 * or a ready string, which is what the Mac or the network sent. The core runs in JVM tests, so the interface
 * is what turns it into a string ([get]).
 */
data class UiText(val id: Int, val args: List<Any> = emptyList()) {
    /** For logs and tests: a ready string as it is, a resource as its number with parameters. */
    override fun toString(): String = if (id == 0) args.firstOrNull()?.toString().orEmpty() else "R#$id$args"

    fun get(c: Context): String = if (id == 0) args.firstOrNull()?.toString().orEmpty()
        else c.getString(id, *args.map { if (it is UiText) it.get(c) else it }.toTypedArray())

    companion object {
        fun raw(s: String) = UiText(0, listOf(s))
        fun of(id: Int, vararg args: Any) = UiText(id, args.toList())
        /** The text of an error: its own if it has one, the reason of a lost connection in words (iOS `LinkFailure.words`), else the first line of the message. */
        fun from(e: Throwable): UiText {
            val chain = generateSequence(e) { it.cause }.take(10).toList()
            chain.firstNotNullOfOrNull { (it as? HasUiText)?.text }?.let { return it }
            network(chain)?.let { return of(it) }
            // a library can hide the reason under a general "There was a problem while connecting…": take the deepest one
            val line = chain.mapNotNull { it.message?.lineSequence()?.firstOrNull { l -> l.isNotBlank() } }.lastOrNull()
                ?: return raw(e.javaClass.simpleName)
            return raw(if (line.length > MAX_REASON) line.take(MAX_REASON) + "…" else line)
        }

        private const val MAX_REASON = 160

        private fun network(chain: List<Throwable>): Int? {
            // Android names the reason by a code inside ConnectException, the JVM by a class or in words
            fun says(vararg words: String) = chain.any { e -> words.any { it in e.message.orEmpty() } }
            return when {
                chain.any { it is java.net.UnknownHostException } -> R.string.net_unknown_host
                says("ECONNREFUSED", "Connection refused") -> R.string.net_refused
                chain.any { it is java.net.SocketTimeoutException } || says("ETIMEDOUT") -> R.string.net_timeout
                chain.any { it is java.net.NoRouteToHostException } || says("EHOSTUNREACH", "ENETUNREACH") -> R.string.net_no_route
                chain.any { it is java.net.SocketException || it is java.io.EOFException } ||
                    says("Premature connection close", "onnection is closed") -> R.string.net_lost
                else -> null
            }
        }
    }
}

/** An error with text for a person: the interface shows [text] in the app's language, not the message. */
interface HasUiText { val text: UiText }
