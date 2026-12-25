package dev.isachivka.agtermremote.debug

import android.media.AudioDeviceInfo
import android.util.Base64
import dev.isachivka.agtermremote.agterm.BridgeConnection
import dev.isachivka.agtermremote.agterm.HeadsetService
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Debug-only audio and a fixed local peer. Never opens a socket to a paired computer. */
internal class EmulatorHeadset : HeadsetService() {
    companion object { val wire = ByteArrayOutputStream() }

    override fun accepts(type: Int) = type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ||
        type == AudioDeviceInfo.TYPE_BUILTIN_MIC

    private fun wave(): String {
        val bytes = 32000
        val buffer = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVEfmt ".toByteArray())
        buffer.putInt(16).putShort(1).putShort(1).putInt(16000).putInt(32000)
        buffer.putShort(2).putShort(16).put("data".toByteArray()).putInt(bytes)
        return Base64.encodeToString(buffer.array(), Base64.NO_WRAP)
    }

    override fun openLink(): BridgeConnection {
        val targets = """{"ok":true,"targets":[{"id":"tab","peer":"lab","title":"Test","group":"Lab"}]}"""
        val replies = object : InputStream() {
            var pending = false
            var bytes = byteArrayOf().inputStream()
            override fun read(): Int = error("Use buffered read")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (bytes.available() == 0) {
                    val req = JSONObject(wire.toString().trimEnd().substringAfterLast('\n'))
                    val response = when (req.getString("verb")) {
                        "voice-list" -> targets
                        "voice-send" -> {
                            pending = true
                            """{"ok":true}"""
                        }
                        else -> if (pending && req.optString("clip") != "lab-clip") {
                            """{"ok":true,"clip":"lab-clip","audio":"${wave()}"}"""
                        } else """{"ok":true}"""
                    }
                    bytes = (response + "\n").byteInputStream()
                }
                return bytes.read(b, off, len)
            }
        }
        return BridgeConnection.ofStreams(replies, wire)
    }
}
