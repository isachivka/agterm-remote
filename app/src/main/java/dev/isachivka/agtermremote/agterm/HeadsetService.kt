package dev.isachivka.agtermremote.agterm

import android.app.*
import android.content.Context
import android.content.Intent
import android.media.*
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.*
import android.view.KeyEvent
import dev.isachivka.agtermremote.MainActivity
import dev.isachivka.agtermremote.ui.AppIcons
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

internal enum class MicSource(val label: String) {
    AIRPODS("AirPods mic"), PHONE("Phone mic"), HEADSET("Headset mic")
}

internal data class HeadsetState(
    val active: Boolean = false,
    val title: String = "",
    val status: String = "",
    val presses: Int = 0,
    val mic: MicSource = MicSource.HEADSET,
    val error: String? = null,
    val paused: Boolean = false,
    val missed: Boolean = false,
    /** A recording is being made or sent, so the microphone cannot be changed. */
    val busy: Boolean = false,
)

internal fun headsetAttributes(device: AudioDeviceInfo): AudioAttributes = AudioAttributes.Builder()
    .setUsage(if (device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA)
    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

/** A user-armed session. No boot receiver, implicit restart or background microphone startup. */
internal open class HeadsetService : Service() {
    companion object {
        private const val CHANNEL = "headset"
        private const val NOTIFICATION = 350
        internal const val RESUME = "resume"
        internal const val REPLAY = "replay"
        fun action(context: Context, action: String) {
            if (current.value.active) context.startService(Intent(context, HeadsetService::class.java).setAction(action))
        }

        /** Changes the microphone of the running session, from its next recording on. */
        fun use(context: Context, mic: MicSource) {
            if (current.value.active) context.startService(
                Intent(context, HeadsetService::class.java).setAction(MICROPHONE).putExtra("mic", mic.name))
        }

        internal const val MICROPHONE = "microphone"
        private const val STOP = "stop"
        private val current = MutableStateFlow(HeadsetState())
        val state = current.asStateFlow()

        fun start(context: Context, target: VoiceTarget, ack: String, mic: MicSource) {
            if (current.value.active) return
            val intent = Intent(context, HeadsetService::class.java)
                .putExtra("session", target.id).putExtra("peer", target.peer)
                .putExtra("mic", mic.name)
                .putExtra("title", target.title).putExtra("ack", ack)
            try {
                context.startForegroundService(intent)
            } catch (_: Exception) {
                current.value = HeadsetState(error = "Open Voice and allow microphone access")
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, HeadsetService::class.java))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val audio by lazy { getSystemService(AudioManager::class.java)!! }
    private val notices by lazy { getSystemService(NotificationManager::class.java)!! }
    private val wake by lazy {
        getSystemService(PowerManager::class.java)!!.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK, "AgtermRemote:Voice"
        ).apply { setReferenceCounted(false) }
    }
    private val io = Mutex()
    private val link = VoiceLink { openLink() }
    private lateinit var media: MediaSession
    private lateinit var destination: VoiceTarget
    private lateinit var output: AudioDeviceInfo
    private var mic = MicSource.HEADSET
    private val phoneMic get() = mic == MicSource.PHONE
    private var voiceInput: VoiceInput? = null

    protected open fun createVoiceInput(): VoiceInput {
        if (checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) throw SecurityException()
        return BluetoothVoiceInput(this)
    }
    private var armed = false
    private var sending = false
    private var lastPress = -1000L
    private var held: AtomicBoolean? = null
    private var playback: Job? = null
    private var ack = ""
    private var stopped = false
    private var routeRequested = false
    private var focused = false
    private var recordingJob: Job? = null
    private var tone: Job? = null
    private var draining = false
    private var missed: VoiceClip? = null
    private var replay = false
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setOnAudioFocusChangeListener { change ->
            if (!stopped && ::media.isInitialized) when (change) {
                AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> pauseHeadset()
                AudioManager.AUDIOFOCUS_GAIN -> if (current.value.paused) resumeHeadset(returned = true)
            }
        }.build()

    private fun pauseHeadset() {
        armed = false
        focused = false
        draining = true
        replay = false
        current.value = current.value.copy(paused = true)
        tone?.cancel()
        playback?.cancel()
        recordingJob?.cancel()
        report("Paused · another app has audio")
    }

    private fun resumeHeadset(returned: Boolean = false) {
        if (stopped || !current.value.paused || tone?.isActive == true) return
        if (audio.mode != AudioManager.MODE_NORMAL ||
            (!returned && audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED)) {
            report("Audio busy · resume when playback or call ends")
            return
        }
        focused = true
        current.value = current.value.copy(paused = false)
        startTone()
    }

    private fun startTone() {
        tone = scope.launch {
            try {
                recordingJob?.join()
                playback?.join()
                // Do not accept a new turn until the pre-resume queue has drained.
                while (draining) delay(50)
                report("Connecting headset…", true)
                readyTone()
                armed = true
                report("Ready · press to record")
            } catch (e: CancellationException) {
                if (isActive) finish("Headset audio unavailable")
            } catch (_: Exception) {
                finish("Headset audio unavailable")
            }
        }
    }

    private fun rememberMissed(clip: VoiceClip?) {
        missed = clip
        current.value = current.value.copy(missed = clip != null)
    }

    protected open fun openLink(): BridgeConnection? = connect(this)
    protected open fun accepts(type: Int) = isHeadset(type)

    // Android may withdraw SCO after a few quiet seconds. Only removal of the
    // selected device ends the session. Reacquire its audio route on demand.
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            if (removed.any { it.id == output.id }) finish("Headset disconnected")
        }
    }

    private val buttons = object : MediaSession.Callback() {
        override fun onMediaButtonEvent(intent: Intent): Boolean {
            val key = intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java) ?: return false
            when (key.keyCode) {
                KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                    if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) toggle()
                    return true
                }
            }
            return super.onMediaButtonEvent(intent)
        }
        override fun onPlay() = toggle()
        override fun onPause() = toggle()
        override fun onStop() = finish()
    }

    private fun notification(text: String): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val stop = PendingIntent.getService(this, 1, Intent(this, javaClass).setAction(STOP), flags)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), flags)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(AppIcons.HeadsetVoice)
            .setContentTitle("Agterm Remote · Headset")
            .setContentText(text).setContentIntent(open)
            .setOngoing(true).setOnlyAlertOnce(true)
            .setStyle(Notification.MediaStyle().setMediaSession(media.sessionToken))
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    private fun report(text: String, playing: Boolean = false) {
        if (stopped) return
        current.value = current.value.copy(status = text)
        media.setPlaybackState(PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_PLAY or
                PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_STOP)
            .setState(if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                PlaybackState.PLAYBACK_POSITION_UNKNOWN, if (playing) 1f else 0f).build())
        startForeground(NOTIFICATION, notification(text))
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == STOP) {
            finish()
            return START_NOT_STICKY
        }
        if (intent.action == RESUME || intent.action == REPLAY) {
            if (!::media.isInitialized) stopSelf()
            else if (intent.action == RESUME) resumeHeadset()
            else if (armed && held == null && !sending && missed != null) replay = true
            return START_NOT_STICKY
        }
        if (intent.action == MICROPHONE) {
            if (!::media.isInitialized) stopSelf()
            else if (held == null && !sending) {
                mic = MicSource.entries.firstOrNull { it.name == intent.getStringExtra("mic") } ?: mic
                current.value = current.value.copy(mic = mic)
            }
            return START_NOT_STICKY
        }
        if (::media.isInitialized) return START_NOT_STICKY
        destination = VoiceTarget(intent.getStringExtra("session").orEmpty(),
            intent.getStringExtra("peer").orEmpty(), "", intent.getStringExtra("title").orEmpty())
        ack = intent.getStringExtra("ack").orEmpty()
        mic = MicSource.entries.firstOrNull { it.name == intent.getStringExtra("mic") } ?: MicSource.HEADSET
        current.value = HeadsetState(true, destination.title, "Connecting headset…", mic = mic)
        notices.createNotificationChannel(NotificationChannel(CHANNEL, "Headset mode", NotificationManager.IMPORTANCE_LOW))
        media = MediaSession(this, "AgtermVoice").apply {
            setCallback(buttons)
            setMediaButtonBroadcastReceiver(null)
        }
        try {
            startForeground(NOTIFICATION, notification("Connecting headset…"))
            scope.launch {
                try {
                    if (!startRoute()) {
                        finish("Connect one Bluetooth headset with call audio enabled")
                        return@launch
                    }
                    val targets = withContext(Dispatchers.IO) { link.voiceTargets() }
                    if (targets.none { it.peer == destination.peer && it.id == destination.id }) {
                        finish("Session changed. Select it again")
                        return@launch
                    }
                    focused = audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                    if (!focused) {
                        finish("Audio busy. Try again after playback or calls end")
                        return@launch
                    }
                    media.isActive = true
                    startTone()
                    listen()
                } catch (e: CancellationException) {
                    if (isActive) finish("Headset audio unavailable")
                } catch (_: Exception) {
                    finish("Check headset and Mac connection")
                }
            }
        } catch (_: SecurityException) {
            finish("Microphone access required")
        }
        return START_NOT_STICKY
    }

    private suspend fun startRoute(): Boolean {
        val candidates = audio.availableCommunicationDevices.filter { accepts(it.type) }
        output = candidates.firstOrNull { it.id == audio.communicationDevice?.id }
            ?: candidates.singleOrNull() ?: return false
        audio.registerAudioDeviceCallback(devices, Handler(mainLooper))
        return true
    }

    private suspend fun acquireRoute() {
        if (audio.availableCommunicationDevices.none { it.id == output.id }) {
            finish("Headset disconnected")
            throw CancellationException()
        }
        check(audio.setCommunicationDevice(output))
        routeRequested = true
        withTimeout(8000) {
            while (audio.communicationDevice?.id != output.id) delay(80)
        }
    }

    private suspend fun headsetInput(): AudioDeviceInfo {
        if (voiceInput == null) acquireRoute()
        return headsetMicrophone(audio, output, ::accepts)
    }

    private fun releaseRoute() {
        voiceInput?.close()
        voiceInput = null
        if (routeRequested) {
            audio.clearCommunicationDevice()
            routeRequested = false
        }
    }

    // Recording needs SCO. Playback uses the matching stereo endpoint so a
    // pending hands-free disconnect cannot take a reply down with it.
    private suspend fun mediaOutput(): AudioDeviceInfo {
        if (output.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO) return output
        val paired = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
        val stereo = paired.singleOrNull { it.address.isNotEmpty() && it.address == output.address }
            ?: paired.singleOrNull { it.address.isEmpty() || output.address.isEmpty() }
        if (stereo != null) {
            withTimeout(4500) {
                while (audio.communicationDevice?.id == output.id) delay(50)
            }
            return stereo
        }
        check(!phoneMic) { "Phone microphone mode requires stereo playback" }
        acquireRoute()
        return output
    }

    // A real, finite ready cue makes the playback session eligible for headset controls.
    private suspend fun readyTone() {
        val pcm = ShortArray(4000) { i ->
            val envelope = minOf(i, 3999 - i, 200) / 200.0
            (4200 * envelope * kotlin.math.sin(2 * Math.PI * 660 * i / 16000)).toInt().toShort()
        }
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(16000)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(pcm.size * 2).setTransferMode(AudioTrack.MODE_STATIC).build()
        try {
            check(track.setPreferredDevice(mediaOutput()))
            check(track.write(pcm, 0, pcm.size) == pcm.size)
            track.play()
            delay(350)
        } finally {
            track.release()
        }
    }

    private fun cue(tone: Int) {
        scope.launch {
            val stream = if (phoneMic) AudioManager.STREAM_MUSIC else AudioManager.STREAM_VOICE_CALL
            val generator = runCatching { ToneGenerator(stream, 40) }.getOrNull()
                ?: return@launch
            try {
                generator.startTone(tone, 140)
                delay(200)
            } finally {
                generator.release()
            }
        }
    }

    private fun toggle() {
        val now = SystemClock.elapsedRealtime()
        if (!armed || stopped || sending || now - lastPress < 300) return
        lastPress = now
        current.value = current.value.copy(presses = current.value.presses + 1)
        held?.let {
            it.set(false)
            return
        }
        current.value = current.value.copy(busy = true)
        val gate = AtomicBoolean(true)
        held = gate
        wake.acquire(10 * 60_000L)
        val speaking = playback
        speaking?.cancel()
        replay = false
        recordingJob = scope.launch {
            try {
                speaking?.join()
                report("Starting microphone…")
                var confirmed = false
                var ended = false
                val voice = if (mic == MicSource.AIRPODS) createVoiceInput() else null
                voiceInput = voice
                voice?.start(output) {
                    // Ignore the brief SCO disconnect/reconnect during microphone startup.
                    if (confirmed && held === gate && voiceInput === voice) {
                        ended = true
                        gate.set(false)
                    }
                }
                val input = if (phoneMic) {
                    audio.getDevices(AudioManager.GET_DEVICES_INPUTS)
                        .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
                        ?: return@launch finish("Phone microphone unavailable")
                } else headsetInput()
                if (!gate.get()) {
                    report("Recording discarded · press to retry")
                    return@launch
                }
                val data = capture(gate, input, voice) {
                    scope.launch started@{
                        if (!armed || held !== gate || !gate.get()) return@started
                        confirmed = true
                        report("Recording · press again to send")
                        cue(ToneGenerator.TONE_PROP_BEEP)
                    }
                }
                sending = true
                // The recorder can lose its route before Android delivers the HFP event.
                if (voice != null && gate.get() && data.size in 8000 until MAX_RECORDING_BYTES) {
                    withTimeoutOrNull(1200) { while (!ended) delay(25) }
                }
                confirmed = false
                held = null
                if (gate.get() || data.size !in 8000 until MAX_RECORDING_BYTES) {
                    report("Recording discarded · press to retry")
                    cue(ToneGenerator.TONE_PROP_NACK)
                    return@launch
                }
                if (voice != null) {
                    // The second press normally ends voice input rather than sending a media key.
                    // A real headset loss, call or reconnect must discard the unfinished clip.
                    delay(450)
                    if (!voice.headsetConnected() || (ended && voice.audioConnected()) ||
                        audio.mode != AudioManager.MODE_NORMAL ||
                        audio.availableCommunicationDevices.none { it.id == output.id }) {
                        finish("Headset interrupted · recording discarded")
                        return@launch
                    }
                    releaseRoute()
                } else cue(ToneGenerator.TONE_PROP_BEEP2)
                report("Sending…")
                io.withLock { withContext(Dispatchers.IO) { link.sendVoice(destination, data) } }
                report("Sent · waiting for reply")
            } catch (_: SecurityException) {
                finish("Allow microphone and nearby device access")
            } catch (_: TimeoutCancellationException) {
                report("Microphone not ready · press to retry")
            } catch (e: BridgeRefused) {
                report(e.reason)
                cue(ToneGenerator.TONE_PROP_NACK)
            } catch (e: CancellationException) {
                if (isActive) finish("Headset microphone unavailable")
            } catch (_: Exception) {
                if (voiceInput != null) report("AirPods voice input unavailable · press to retry")
                else finish("Check headset and Mac connection")
            } finally {
                held = null
                releaseRoute()
                sending = false
                current.value = current.value.copy(busy = false)
            }
        }
    }

    private suspend fun listen() {
        while (currentCoroutineContext().isActive) {
            if ((armed || draining) && held == null && !sending) {
                // Keep acknowledging the bridge during focus loss. Drain through
                // the first empty poll, even if focus returns mid-request.
                val saved = if (replay && armed && !draining) missed else null
                val clip = saved ?: io.withLock { withContext(Dispatchers.IO) { link.pollVoice(ack) } }
                if (draining) {
                    if (clip == null) draining = !focused
                    else {
                        ack = clip.id
                        rememberMissed(clip)
                        continue
                    }
                } else if (!armed) {
                    delay(100)
                    continue
                }
                if (clip != null && held == null && !sending) {
                    if (saved != null) {
                        replay = false
                        rememberMissed(null)
                    }
                    val job = scope.launch {
                        report("Preparing reply…")
                        try {
                            play(this@HeadsetService, clip.wave, mediaOutput()) {
                                report("Speaking", true)
                            }
                            report("Ready · press to record")
                        } catch (_: TimeoutCancellationException) {
                            report("Headset audio unavailable")
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            report("Could not play reply")
                            cue(ToneGenerator.TONE_PROP_NACK)
                        } finally {
                            releaseRoute()
                            if (current.value.paused) rememberMissed(clip)
                            if (saved == null) ack = clip.id
                        }
                    }
                    playback = job
                    job.join()
                    playback = null
                }
            }
            delay(600)
        }
    }

    private fun finish(error: String? = null) {
        if (stopped) return
        stopped = true
        armed = false
        scope.cancel()
        current.value = HeadsetState(error = error)
        stopSelf()
    }

    override fun onDestroy() {
        finish()
        if (::media.isInitialized) media.release()
        if (::output.isInitialized) audio.unregisterAudioDeviceCallback(devices)
        releaseRoute()
        audio.abandonAudioFocusRequest(focus)
        if (wake.isHeld) wake.release()
        link.close()
        super.onDestroy()
    }
}
