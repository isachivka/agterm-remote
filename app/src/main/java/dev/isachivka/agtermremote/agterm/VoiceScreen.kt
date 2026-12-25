package dev.isachivka.agtermremote.agterm

import android.annotation.SuppressLint
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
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

@SuppressLint("MissingPermission") // Checked on resume and requested on the first press.
private suspend fun capture(held: AtomicBoolean): ByteArray = withContext(Dispatchers.IO) {
    val format = AudioFormat.ENCODING_PCM_16BIT
    val mono = AudioFormat.CHANNEL_IN_MONO
    val mic = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000, mono, format,
        maxOf(8192, AudioRecord.getMinBufferSize(16000, mono, format)))
    try {
        mic.startRecording()
        check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1600)
        while (held.get() && isActive && out.size() < 120 * 32000) {
            val n = mic.read(buf, 0, buf.size)
            check(n > 0)
            out.write(buf, 0, n)
        }
        out.toByteArray()
    } finally {
        mic.release()
    }
}

private suspend fun play(context: Context, data: ByteArray) {
    val file = File.createTempFile("voice", ".wav", context.cacheDir)
    val player = MediaPlayer()
    try {
        withContext(Dispatchers.IO) {
            file.writeBytes(data)
            player.setDataSource(file.absolutePath)
            player.prepare()
        }
        player.start()
        while (player.isPlaying) delay(80)
    } finally {
        player.release()
        file.delete()
    }
}

@Composable
internal fun VoiceScreen(open: () -> BridgeConnection?, back: () -> Unit) {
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
    var selected by rememberSaveable { mutableStateOf(prefs.getString("session", null)) }
    var query by rememberSaveable { mutableStateOf("") }
    var rows by remember { mutableStateOf(emptyList<VoiceTarget>()) }
    var refresh by remember { mutableIntStateOf(0) }
    var ready by remember { mutableStateOf(false) }
    var recording by remember { mutableStateOf(false) }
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
                        if (!recording) {
                            val clip = withContext(Dispatchers.IO) { link.pollVoice(ack) }
                            if (clip != null && !recording && outgoing == null) {
                                playing = true
                                status = "Speaking"
                                try {
                                    play(context, clip.wave)
                                    status = "Ready"
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    status = "Could not play reply"
                                }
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
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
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
            Text(target?.title ?: "Choose a session", Modifier.padding(top = 16.dp),
                fontWeight = FontWeight.Bold, maxLines = 1)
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
