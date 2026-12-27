package dev.isachivka.agtermremote.agterm

import android.annotation.SuppressLint
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

internal data class VoiceTarget(val id: String, val peer: String, val group: String, val title: String)
internal data class VoiceClip(val id: String, val wave: ByteArray)
private data class Turn(val target: VoiceTarget, val bytes: ByteArray)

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

@Composable
internal fun VoiceScreen(open: () -> BridgeConnection?, back: () -> Unit, initialSession: String? = null) {
    BackHandler(onBack = back)
    val context = LocalContext.current
    val view = androidx.compose.ui.platform.LocalView.current
    DisposableEffect(view) {
        val previous = view.keepScreenOn
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = previous }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val prefs = remember { context.getSharedPreferences("voice", Context.MODE_PRIVATE) }
    var selected by rememberSaveable { mutableStateOf(initialSession ?: prefs.getString("session", null)) }
    var query by rememberSaveable { mutableStateOf("") }
    var rows by remember { mutableStateOf(emptyList<VoiceTarget>()) }
    var refresh by remember { mutableIntStateOf(0) }
    var ready by remember { mutableStateOf(false) }
    var recording by remember { mutableStateOf(false) }
    var playerJob by remember { mutableStateOf<Job?>(null) }
    var playing by remember { mutableStateOf(false) }
    var outgoing by remember { mutableStateOf<Turn?>(null) }
    var status by remember { mutableStateOf("Connecting…") }
    var ack by rememberSaveable { mutableStateOf("") }
    var granted by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
        status = if (it) "Ready" else "Microphone access required"
    }
    val target = rows.find { it.id == selected }
    val scope = rememberCoroutineScope()
    var recorder by remember { mutableStateOf<Job?>(null) }

    var chooseMic by remember { mutableStateOf(false) }
    var pendingTarget by remember { mutableStateOf<VoiceTarget?>(null) }
    var bluetoothDenied by remember { mutableStateOf(false) }
    val nearby = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        val requested = pendingTarget
        pendingTarget = null
        bluetoothDenied = !allowed
        if (allowed && requested != null && selected == requested.id && granted) {
            chooseMic = false
            HeadsetService.start(context, requested, ack, MicSource.AIRPODS)
        }
    }
    val headset by HeadsetService.state.collectAsState()
    if (headset.active) {
        HeadsetPanel(headset) { HeadsetService.stop(context) }
        return
    }

    LaunchedEffect(lifecycle, refresh) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            granted = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            status = "Connecting…"
            try {
                val link = VoiceLink(open)
                link.use {
                    rows = withContext(Dispatchers.IO) { link.voiceTargets() }
                    status = if (rows.isEmpty()) "No reachable left panes" else "Ready"
                    ready = true
                    while (isActive) {
                        val turn = outgoing
                        if (turn != null) {
                            status = "Transcribing on Mac…"
                            try {
                                withContext(Dispatchers.IO) { link.sendVoice(turn.target, turn.bytes) }
                                status = "Sent · waiting for reply"
                            } catch (e: BridgeRefused) {
                                status = e.reason
                            } finally {
                                outgoing = null
                            }
                        }
                        if (!recording && !chooseMic) {
                            val clip = withContext(Dispatchers.IO) { link.pollVoice(ack) }
                            if (clip != null && !recording && !chooseMic && outgoing == null) {
                                playing = true
                                status = "Speaking"
                                try {
                                    coroutineScope {
                                        val job = launch { play(context, clip.wave) }
                                        playerJob = job
                                        job.join()
                                    }
                                    status = "Ready"
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    status = "Could not play reply"
                                }
                                playerJob = null
                                ack = clip.id
                                playing = false
                            }
                        }
                        delay(600)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: BridgeRefused) {
                status = e.reason
            } catch (_: Exception) {
                status = "Connection lost · refresh to reconnect"
            } finally {
                ready = false
                recorder?.cancel()
                recording = false
                playing = false
                outgoing = null
            }
        }
    }

    val colors = MaterialTheme.colorScheme
    val enabled = ready && target != null && outgoing == null && !playing
    val idle = !recording && outgoing == null && !playing
    Surface(modifier = Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding().padding(horizontal = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = back) { Text("Back") }
                Text("Voice", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                TextButton(enabled = idle, onClick = { refresh++ }) { Text("Refresh") }
            }
            Text("SESSION  /  LEFT PANE", Modifier.fillMaxWidth().padding(vertical = 12.dp),
                style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
            if (rows.size > 5) {
                OutlinedTextField(value = query, onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                    placeholder = { Text("Find session or workspace") }, singleLine = true)
            }
            val listState = androidx.compose.foundation.lazy.rememberLazyListState()
            LaunchedEffect(rows, initialSession) {
                if (initialSession != null && selected == initialSession && query.isEmpty()) {
                    val index = rows.indexOfFirst { it.id == initialSession }
                    if (index >= 0) listState.scrollToItem(index)
                }
            }
            LazyColumn(Modifier.weight(1f), state = listState, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(rows.filter { rows.size <= 5 || it.title.contains(query, true) || it.group.contains(query, true) }, key = { it.id }) { row ->
                    val active = target == row
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                        .background(if (active) colors.primaryContainer else colors.surfaceContainer)
                        .clickable(enabled = idle) {
                            selected = row.id
                            prefs.edit().putString("session", row.id).apply()
                        }.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(row.group, style = MaterialTheme.typography.labelSmall)
                            Text(row.title, fontWeight = FontWeight.Medium)
                        }
                        if (active) Text("Selected", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
            val unavailable = ready && initialSession != null && initialSession == selected && target == null
            Text(target?.title ?: if (unavailable) "Session unavailable · check left pane" else "Choose a session",
                Modifier.padding(top = 16.dp),
                fontWeight = FontWeight.Bold, maxLines = 1)
            if (chooseMic && target != null) {
                AlertDialog(
                    onDismissRequest = { chooseMic = false },
                    title = { Text("Headset microphone source") },
                    text = {
                        Column {
                            Text("Use the headset button to start and send. Replies play in your headphones.")
                            Text("AirPods mic uses Bluetooth voice input. Ending voice input sends your recording.",
                                Modifier.padding(vertical = 8.dp))
                            if (bluetoothDenied) Text("AirPods mic needs Nearby devices access.", color = colors.error)
                            for (mic in MicSource.entries) {
                                OutlinedButton(modifier = Modifier.fillMaxWidth(), enabled = idle && enabled, onClick = {
                                    if (mic == MicSource.AIRPODS && context.checkSelfPermission(
                                            Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                                        pendingTarget = target
                                        nearby.launch(Manifest.permission.BLUETOOTH_CONNECT)
                                    } else {
                                        chooseMic = false
                                        HeadsetService.start(context, target, ack, mic)
                                    }
                                }) { Text(mic.label) }
                            }
                        }
                    },
                    confirmButton = { TextButton(onClick = { chooseMic = false }) { Text("Cancel") } }
                )
            }
            headset.error?.let { Text(it, color = colors.error) }
            OutlinedButton(enabled = ready && target != null && !recording && outgoing == null, onClick = {
                playerJob?.cancel()
                if (!granted) permission.launch(Manifest.permission.RECORD_AUDIO)
                else if (target != null) chooseMic = true
            }) { Text(if (granted) "Headset · screen off" else "Enable microphone") }
            Text(if (recording) "Recording · release to send" else status,
                Modifier.padding(vertical = 10.dp), style = MaterialTheme.typography.bodyMedium)
            val color = when {
                recording -> colors.error
                enabled -> colors.primary
                else -> colors.surfaceVariant
            }
            Box(Modifier.padding(bottom = 20.dp).size(142.dp).clip(CircleShape).background(color)
                .pointerInput(enabled, target, granted) {
                    if (!enabled) return@pointerInput
                    detectTapGestures(onPress = {
                        if (!granted) {
                            permission.launch(Manifest.permission.RECORD_AUDIO)
                            return@detectTapGestures
                        }
                        val held = AtomicBoolean(true)
                        recording = true
                        val audio = scope.async {
                            try { capture(held) }
                            catch (e: CancellationException) { throw e }
                            catch (_: Exception) { byteArrayOf() }
                        }
                        recorder = audio
                        try {
                            val released = tryAwaitRelease()
                            held.set(false)
                            val bytes = audio.await()
                            if (released && ready && bytes.size >= 8000) outgoing = Turn(target, bytes)
                            else status = if (released) "Hold longer or check microphone" else "Cancelled"
                        } finally {
                            held.set(false)
                            audio.cancel()
                            recording = false
                        }
                    })
                }, contentAlignment = Alignment.Center) {
                Text(when {
                    recording -> "Release"
                    enabled && !granted -> "Enable mic"
                    else -> "Hold to talk"
                }, fontWeight = FontWeight.Bold, color = when {
                    recording -> colors.onError
                    enabled -> colors.onPrimary
                    else -> colors.onSurfaceVariant
                })
            }
        }
    }
}

@Composable
private fun HeadsetPanel(state: HeadsetState, stop: () -> Unit) {
    val context = LocalContext.current
    BackHandler(onBack = stop)
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding().padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterVertically)) {
            Icon(androidx.compose.ui.res.painterResource(dev.isachivka.agtermremote.ui.AppIcons.HeadsetVoice),
                contentDescription = null, modifier = Modifier.size(64.dp), tint = MaterialTheme.colorScheme.primary)
            Text("Headset", style = MaterialTheme.typography.headlineMedium)
            Text(state.mic.label)
            Text(state.title, style = MaterialTheme.typography.titleMedium)
            Text(state.status, color = MaterialTheme.colorScheme.primary)
            if (state.paused) {
                Button(onClick = { HeadsetService.action(context, HeadsetService.RESUME) }) {
                    Text("Resume headset")
                }
                Text("Only the latest missed reply is kept. It won't play automatically.")
            } else {
                if (state.missed) {
                    OutlinedButton(onClick = { HeadsetService.action(context, HeadsetService.REPLAY) }) {
                        Text("Play latest missed reply")
                    }
                }
                Text("After the ready tone, lock your phone. Press once to record, speak after the beep, then press again to send.")
            }
            Text("Media button events · ${state.presses}", style = MaterialTheme.typography.labelMedium)
            OutlinedButton(onClick = stop) { Text("Stop headset mode") }
        }
    }
}
