package dev.isachivka.agtermremote.agterm

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

internal data class VoiceTarget(val id: String, val peer: String, val group: String, val title: String)
internal data class VoiceClip(val id: String, val wave: ByteArray)

internal const val MAX_RECORDING_BYTES = 120 * 32000

@SuppressLint("MissingPermission") // Checked on resume and requested on the first press.
internal suspend fun capture(
    held: AtomicBoolean,
    input: android.media.AudioDeviceInfo? = null,
    voice: VoiceInput? = null,
    started: () -> Unit = {},
): ByteArray = withContext(Dispatchers.IO) {
    val format = AudioFormat.ENCODING_PCM_16BIT
    val mono = AudioFormat.CHANNEL_IN_MONO
    val source = if (voice != null || input == null || input.type == AudioDeviceInfo.TYPE_BUILTIN_MIC)
        MediaRecorder.AudioSource.VOICE_RECOGNITION
        else MediaRecorder.AudioSource.VOICE_COMMUNICATION
    val mic = AudioRecord(source, 16000, mono, format,
        maxOf(8192, AudioRecord.getMinBufferSize(16000, mono, format)))
    try {
        if (input != null) check(mic.setPreferredDevice(input))
        mic.startRecording()
        check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        if (input != null && voice != null) {
            // Discard all warm-up frames, including any from a temporary phone route.
            val scratch = ByteArray(3200)
            var stableSince = 0L
            withTimeout(5000) {
                while (held.get()) {
                    val now = android.os.SystemClock.elapsedRealtime()
                    val count = mic.read(scratch, 0, scratch.size, AudioRecord.READ_NON_BLOCKING)
                    check(count >= 0)
                    if (mic.routedDevice?.id != input.id || !voice.audioConnected()) {
                        stableSince = 0L
                    } else if (count > 0) {
                        if (stableSince == 0L) stableSince = now
                        if (now - stableSince >= 550) break
                    }
                    delay(30)
                }
            }
            scratch.fill(0)
            if (!held.get()) return@withContext ByteArray(0)
        } else if (input != null) {
            withTimeout(2500) {
                while (mic.routedDevice?.id != input.id) delay(25)
            }
        }
        started()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1600)
        while (held.get() && isActive && out.size() < MAX_RECORDING_BYTES) {
            if (input != null && mic.routedDevice?.id != input.id) break
            val n = mic.read(buf, 0, buf.size)
            if (input != null && mic.routedDevice?.id != input.id) break
            check(n > 0)
            out.write(buf, 0, n)
        }
        out.toByteArray()
    } finally {
        mic.release()
    }
}

internal suspend fun play(
    context: Context,
    data: ByteArray,
    device: android.media.AudioDeviceInfo? = null,
    started: () -> Unit = {},
) {
    val file = File.createTempFile("voice", ".wav", context.cacheDir)
    val player = MediaPlayer()
    try {
        if (device != null) {
            player.setAudioAttributes(headsetAttributes(device))
        }
        withContext(Dispatchers.IO) {
            file.writeBytes(data)
            player.setDataSource(file.absolutePath)
            player.prepare()
        }
        if (device != null) check(player.setPreferredDevice(device))
        if (device != null) player.setVolume(0f, 0f)
        player.start()
        if (device != null) {
            withTimeout(3500) {
                while (player.routedDevice?.id != device.id) {
                    check(player.isPlaying)
                    delay(20)
                }
            }
            player.seekTo(0)
            player.setVolume(1f, 1f)
        }
        started()
        while (player.isPlaying) {
            if (device != null) check(player.routedDevice?.id == device.id || !player.isPlaying)
            delay(50)
        }
    } finally {
        player.release()
        file.delete()
    }
}
