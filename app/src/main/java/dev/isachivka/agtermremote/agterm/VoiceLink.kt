package dev.isachivka.agtermremote.agterm

import dev.isachivka.agtermremote.wire.WireException

/** Used serially by the foreground screen. Rotate before the bridge's 600-request cap. */
internal class VoiceLink(private val open: () -> BridgeConnection?) : AutoCloseable {
    private var connection: BridgeConnection? = null
    private var sent = 0

    private fun next(): BridgeConnection {
        if (sent >= 500) close()
        val active = connection ?: checkNotNull(open()).also { connection = it }
        sent++
        return active
    }

    fun voiceTargets() = next().voiceTargets()

    // An interrupted upload can already be in the mailbox. Never retry it.
    fun sendVoice(target: VoiceTarget, bytes: ByteArray) = next().sendVoice(target, bytes)

    fun pollVoice(ack: String): VoiceClip? {
        val link = next()
        return try {
            link.pollVoice(ack)
        } catch (_: WireException) {
            close()
            next().pollVoice(ack)
        }
    }

    override fun close() {
        connection?.close()
        connection = null
        sent = 0
    }
}
