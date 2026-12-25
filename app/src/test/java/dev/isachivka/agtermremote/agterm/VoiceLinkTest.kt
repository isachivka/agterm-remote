package dev.isachivka.agtermremote.agterm

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream

class VoiceLinkTest {
    @Test fun refreshesBeforeServerLimit() {
        val streams = mutableListOf<ByteArrayOutputStream>()
        VoiceLink {
            val output = ByteArrayOutputStream()
            streams.add(output)
            BridgeConnection.ofStreams("{\"ok\":true}\n".repeat(600).byteInputStream(), output)
        }.use { link ->
            repeat(1201) { link.pollVoice("previous") }
        }
        assertEquals(listOf(500, 500, 201), streams.map { it.toString().count { c -> c == '\n' } })
    }

    @Test fun retriesAnInterruptedPollWithTheSameAcknowledgement() {
        val streams = mutableListOf<ByteArrayOutputStream>()
        VoiceLink {
            val reply = if (streams.isEmpty()) "" else "{\"ok\":true}\n"
            val output = ByteArrayOutputStream()
            streams.add(output)
            BridgeConnection.ofStreams(reply.byteInputStream(), output)
        }.use { it.pollVoice("last-played") }
        assertEquals(2, streams.size)
        assertEquals(streams[0].toString(), streams[1].toString())
    }
}
