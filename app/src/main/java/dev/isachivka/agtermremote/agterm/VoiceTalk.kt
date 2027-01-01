package dev.isachivka.agtermremote.agterm

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.compose.foundation.gestures.PressGestureScope
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One foreground voice conversation with the Mac: whom it can reach, the turn on its way there and the
 * reply being played. The panel under the terminal and the full screen both draw this.
 */
internal class VoiceTalk(private val scope: CoroutineScope, ack: MutableState<String>) {
    private class Turn(val target: VoiceTarget, val bytes: ByteArray)

    var targets by mutableStateOf(emptyList<VoiceTarget>())
        private set
    var ready by mutableStateOf(false)
        private set
    /** The button is held down. */
    var recording by mutableStateOf(false)
        private set
    /** The microphone is open. A headset takes a second or more to get here after the press. */
    private var listening by mutableStateOf(false)
    private var playing by mutableStateOf(false)
    private var outgoing by mutableStateOf<Turn?>(null)
    private var note by mutableStateOf("Connecting…")
    /** The last reply that was played; the Mac drops it once it hears this back. */
    var ack by ack
        private set
    /** No reply starts playing while the person is choosing something. */
    var paused = false

    private var player: Job? = null
    private var recorder: Job? = null

    val sending get() = outgoing != null
    val idle get() = !recording && !sending && !playing
    val canTalk get() = ready && !sending && !playing
    val status get() = when {
        recording && listening -> "Recording · release to send"
        recording -> "Starting microphone…"
        else -> note
    }

    fun say(text: String) { note = text }

    fun stopPlaying() { player?.cancel() }

    /**
     * Talks to the Mac until the link fails, then says why and returns.
     *
     * With [wanted], the list of targets is asked for again while that session is not in it: its agent
     * may still be starting.
     */
    suspend fun run(open: () -> BridgeConnection?, lost: String, wanted: String? = null) {
        try {
            VoiceLink(open).use { link ->
                targets = withContext(Dispatchers.IO) { link.voiceTargets() }
                note = if (targets.isEmpty()) "No reachable left panes" else "Ready"
                ready = true
                var ticks = 0
                try {
                    while (currentCoroutineContext().isActive) {
                        outgoing?.let { send(link, it) }
                        if (wanted != null && ++ticks % 5 == 0 && targets.none { it.id == wanted }) {
                            targets = withContext(Dispatchers.IO) { link.voiceTargets() }
                            if (targets.any { it.id == wanted }) note = "Ready"
                        }
                        if (!recording && !paused) {
                            val clip = withContext(Dispatchers.IO) { link.pollVoice(ack) }
                            if (clip != null && !recording && !paused && outgoing == null) speak(clip)
                        }
                        delay(600)
                    }
                } catch (e: CancellationException) {
                    // The button was released, so the turn is the Mac's, even if the panel closed right after.
                    outgoing?.let { turn -> withContext(NonCancellable) { runCatching { send(link, turn) } } }
                    throw e
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: BridgeRefused) {
            note = e.reason
        } catch (_: Exception) {
            note = lost
        } finally {
            ready = false
            recorder?.cancel()
            recording = false
            playing = false
            outgoing = null
        }
    }

    private suspend fun send(link: VoiceLink, turn: Turn) {
        note = "Transcribing on Mac…"
        try {
            withContext(Dispatchers.IO) { link.sendVoice(turn.target, turn.bytes) }
            note = "Sent · waiting for reply"
        } catch (e: BridgeRefused) {
            note = e.reason
            // A restarted agent keeps its session and changes its address. The next turn needs the new one.
            targets = withContext(Dispatchers.IO) { link.voiceTargets() }
        } finally {
            outgoing = null
        }
    }

    /** Set by the screen: replies are played with its context. */
    lateinit var play: suspend (ByteArray) -> Unit

    private suspend fun speak(clip: VoiceClip) {
        playing = true
        note = "Speaking"
        try {
            coroutineScope {
                val job = launch { play(clip.wave) }
                player = job
                job.join()
            }
            note = "Ready"
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            note = "Could not play reply"
        }
        player = null
        ack = clip.id
        playing = false
    }

    /** One press of the talk button: records until the finger lifts, then hands the turn to [run]. */
    suspend fun PressGestureScope.hold(target: VoiceTarget, context: Context, mic: MicSource) {
        // A headset may still be letting go of the previous press.
        if (recording) return
        val held = AtomicBoolean(true)
        var problem = "Hold longer or check microphone"
        // The phone's own microphone opens at once; saying "starting" would only flicker.
        listening = mic == MicSource.PHONE
        recording = true
        val audio = scope.async {
            try {
                record(context, mic, held) { listening = true }
            } catch (_: TimeoutCancellationException) {
                problem = "Microphone not ready · try again"
                byteArrayOf()
            } catch (e: CancellationException) {
                throw e
            } catch (_: MicLostException) {
                problem = "Microphone interrupted · recording discarded"
                byteArrayOf()
            } catch (_: NoHeadsetException) {
                problem = "Connect one Bluetooth headset with call audio enabled"
                byteArrayOf()
            } catch (_: Exception) {
                byteArrayOf()
            }
        }
        recorder = audio
        try {
            val released = tryAwaitRelease()
            held.set(false)
            val bytes = audio.await()
            if (released && ready && bytes.size >= 8000) outgoing = Turn(target, bytes)
            else note = if (released) problem else "Cancelled"
        } finally {
            held.set(false)
            audio.cancel()
            recording = false
        }
    }
}

private class NoHeadsetException : Exception()
private class MicLostException : Exception()

/** Records through the chosen microphone while [held] is true, and gives the headset back afterwards. */
private suspend fun record(
    context: Context,
    mic: MicSource,
    held: AtomicBoolean,
    started: () -> Unit,
): ByteArray {
    val audio = context.getSystemService(AudioManager::class.java)!!
    // Set on the recording thread, read on the main one.
    val live = AtomicBoolean()
    var lost = false
    suspend fun take(input: AudioDeviceInfo?, voice: VoiceInput? = null): ByteArray {
        val data = capture(held, input, voice) {
            live.set(true)
            started()
        }
        // It ends by itself when the microphone goes away or the longest recording is reached.
        if (lost || (held.get() && data.size < MAX_RECORDING_BYTES)) throw MicLostException()
        return data
    }
    if (mic == MicSource.PHONE) return take(
        audio.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC })
    val headsets = audio.availableCommunicationDevices.filter { isHeadset(it.type) }
    val output = headsets.firstOrNull { it.id == audio.communicationDevice?.id }
        ?: headsets.singleOrNull() ?: throw NoHeadsetException()
    val voice = if (mic == MicSource.AIRPODS) BluetoothVoiceInput(context) else null
    try {
        if (voice != null) voice.start(output) {
            // The link drops and returns while it starts; only a live recording can be cut short.
            if (live.get() && held.getAndSet(false)) lost = true
        } else {
            check(audio.setCommunicationDevice(output))
            withTimeout(8000) {
                while (held.get() && audio.communicationDevice?.id != output.id) delay(80)
            }
        }
        if (!held.get()) return byteArrayOf()
        return take(headsetMicrophone(audio, output), voice)
    } finally {
        voice?.close()
        if (voice == null) audio.clearCommunicationDevice()
    }
}

internal fun isHeadset(type: Int) =
    type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || type == AudioDeviceInfo.TYPE_BLE_HEADSET

/** The input that belongs to [output]. It appears only once the call audio link is up. */
internal suspend fun headsetMicrophone(
    audio: AudioManager,
    output: AudioDeviceInfo,
    accepts: (Int) -> Boolean = ::isHeadset,
): AudioDeviceInfo = withTimeout(8000) {
    var source: AudioDeviceInfo? = null
    while (source == null) {
        val sources = audio.getDevices(AudioManager.GET_DEVICES_INPUTS).filter { accepts(it.type) }
        source = sources.singleOrNull { it.address.isNotEmpty() && it.address == output.address }
            ?: sources.singleOrNull()
        if (source == null) delay(80)
    }
    source
}
