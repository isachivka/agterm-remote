package dev.isachivka.agtermremote.agterm

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.isachivka.agtermremote.R
import dev.isachivka.agtermremote.ui.AppIcons
import dev.isachivka.agtermremote.ui.theme.AppTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** What voice draws under the open terminal. The two panels differ in height, so a change between them counts. */
enum class VoiceChrome { Closed, Talk, Headset }

const val TAG_VOICE_PANEL = "voice-panel"
const val TAG_VOICE_TALK = "voice-talk"

/**
 * Voice for the session on the screen, under its terminal.
 *
 * There is nothing to choose but the microphone: the panel speaks to the left pane of [session].
 * A running headset session replaces it, and names its own session, which may be another one.
 */
@Composable
internal fun VoicePanel(
    session: BridgeSession,
    open: () -> BridgeConnection?,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    /** The talk button is held, or is no longer. */
    onRecording: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("voice", Context.MODE_PRIVATE) }
    var mic by remember {
        mutableStateOf(MicSource.entries.firstOrNull { it.name == prefs.getString("mic", null) } ?: MicSource.PHONE)
    }
    val headset by HeadsetService.state.collectAsState()
    var notice by remember { mutableStateOf<String?>(null) }

    val use: (MicSource) -> Unit = {
        mic = it
        prefs.edit().putString("mic", it.name).apply()
        if (HeadsetService.state.value.active) HeadsetService.use(context, it)
    }
    val nearby = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) use(MicSource.AIRPODS)
        else notice = "AirPods mic needs Nearby devices access."
    }
    val choose: (MicSource) -> Unit = {
        notice = null
        if (it == MicSource.AIRPODS && !context.allows(Manifest.permission.BLUETOOTH_CONNECT))
            nearby.launch(Manifest.permission.BLUETOOTH_CONNECT)
        else use(it)
    }

    Column(modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow).testTag(TAG_VOICE_PANEL)) {
        HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val problem = notice ?: headset.error
            if (headset.active) HeadsetSection(headset, problem, choose)
            else TalkSection(session, open, mic, problem, choose, onClose, onRecording)
        }
    }
}

@Composable
private fun TalkSection(
    session: BridgeSession,
    open: () -> BridgeConnection?,
    mic: MicSource,
    problem: String?,
    onMic: (MicSource) -> Unit,
    onClose: () -> Unit,
    onRecording: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    DisposableEffect(view) {
        val previous = view.keepScreenOn
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = previous }
    }
    val scope = rememberCoroutineScope()
    val ack = rememberSaveable { mutableStateOf("") }
    val talk = remember { VoiceTalk(scope, ack).apply { play = { play(context, it) } } }
    val recordingChanged by rememberUpdatedState(onRecording)
    DisposableEffect(talk.recording) {
        recordingChanged(talk.recording)
        onDispose { recordingChanged(false) }
    }
    var granted by remember { mutableStateOf(context.allows(Manifest.permission.RECORD_AUDIO)) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
        if (!it) talk.say("Microphone access required")
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, session.id) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            granted = context.allows(Manifest.permission.RECORD_AUDIO)
            talk.say("Connecting…")
            while (isActive) {
                talk.run(open, lost = "Connection lost · reconnecting…", wanted = session.id)
                delay(RETRY_MS)
            }
        }
    }

    val colors = MaterialTheme.colorScheme
    val target = talk.targets.find { it.id == session.id }
    val enabled = talk.canTalk && target != null
    PanelHeader(
        title = if (talk.ready && target == null) "Session unavailable · check left pane" else talk.status,
        subtitle = session.name,
        lead = { if (talk.recording) Box(Modifier.size(8.dp).background(colors.error, CircleShape)) },
    ) {
        MicButton(mic, enabled = !talk.recording, onMic)
        IconButton(onClick = onClose, modifier = Modifier.size(44.dp)) {
            Icon(painterResource(AppIcons.Close), stringResource(R.string.voice_close),
                Modifier.size(20.dp), tint = colors.onSurfaceVariant)
        }
    }
    if (problem != null) Problem(problem)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        val headsetEnabled = talk.ready && target != null && !talk.recording && !talk.sending
        OutlinedButton(
            enabled = headsetEnabled,
            onClick = {
                talk.stopPlaying()
                when {
                    !granted -> permission.launch(Manifest.permission.RECORD_AUDIO)
                    // The permission may have been taken back since the microphone was chosen.
                    mic == MicSource.AIRPODS && !context.allows(Manifest.permission.BLUETOOTH_CONNECT) -> onMic(mic)
                    target != null -> HeadsetService.start(context, target, talk.ack, mic)
                }
            },
            modifier = Modifier.height(56.dp),
            contentPadding = PaddingValues(horizontal = 18.dp),
            border = outline(headsetEnabled),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.onSurfaceVariant),
        ) { Text("Headset · screen off", maxLines = 1) }
        Box(
            Modifier.weight(1f).height(56.dp).clip(CircleShape)
                .background(when {
                    talk.recording -> colors.error
                    enabled -> colors.primary
                    else -> colors.surfaceVariant
                })
                .testTag(TAG_VOICE_TALK)
                .pointerInput(enabled, target, granted, mic) {
                    if (!enabled || target == null) return@pointerInput
                    detectTapGestures(onPress = {
                        if (granted) with(talk) { hold(target, context, mic) }
                        else permission.launch(Manifest.permission.RECORD_AUDIO)
                    })
                },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                when {
                    talk.recording -> "Release"
                    enabled && !granted -> "Enable mic"
                    else -> "Hold to talk"
                },
                color = when {
                    talk.recording -> colors.onError
                    enabled -> colors.onPrimary
                    else -> colors.onSurfaceVariant
                },
                fontWeight = FontWeight.Bold,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun HeadsetSection(state: HeadsetState, problem: String?, onMic: (MicSource) -> Unit) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    PanelHeader("Headset", state.title, lead = {
        Icon(painterResource(AppIcons.HeadsetVoice), null, Modifier.size(24.dp), tint = colors.primary)
    }) { MicButton(state.mic, enabled = !state.busy, onMic) }
    if (problem != null) Problem(problem)
    Text(state.status, color = colors.primary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
    HeadsetNotes(state)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Media button events · ${state.presses}", Modifier.weight(1f),
            style = MaterialTheme.typography.labelMedium, color = AppTheme.colors.onSurfaceSubtle)
        OutlinedButton(
            onClick = { HeadsetService.stop(context) },
            border = outline(true),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.onSurfaceVariant),
        ) { Text("Stop headset mode") }
    }
}

/** What the headset session needs said, and the two things that can be done about a missed reply. */
@Composable
private fun HeadsetNotes(state: HeadsetState) {
    val context = LocalContext.current
    val note: @Composable (String) -> Unit = {
        Text(it, fontSize = 14.sp, lineHeight = 21.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (state.paused) {
        Button(onClick = { HeadsetService.action(context, HeadsetService.RESUME) }) { Text("Resume headset") }
        note("Only the latest missed reply is kept. It won't play automatically.")
    } else {
        if (state.missed) {
            OutlinedButton(onClick = { HeadsetService.action(context, HeadsetService.REPLAY) }) {
                Text("Play latest missed reply")
            }
        }
        note("After the ready tone, lock your phone. Press once to record, speak after the beep, then press again to send.")
    }
}

@Composable
private fun PanelHeader(
    title: String,
    subtitle: String,
    lead: @Composable RowScope.() -> Unit,
    controls: @Composable RowScope.() -> Unit,
) {
    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        lead()
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            // Two lines: a refusal from the Mac is a sentence, and the end of it is the useful half.
            Text(title, fontSize = 15.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Row {
                Text(subtitle, Modifier.weight(1f, fill = false), fontSize = 13.sp, lineHeight = 16.sp,
                    color = AppTheme.colors.onSurfaceSubtle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(" · left pane", fontSize = 13.sp, lineHeight = 16.sp,
                    color = AppTheme.colors.onSurfaceSubtle, maxLines = 1)
            }
        }
        controls()
    }
}

@Composable
private fun MicButton(mic: MicSource, enabled: Boolean, onMic: (MicSource) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val label = stringResource(R.string.voice_microphone, mic.label)
    Box {
        OutlinedButton(
            enabled = enabled,
            onClick = { open = true },
            modifier = Modifier.height(36.dp).semantics { contentDescription = label },
            contentPadding = PaddingValues(start = 14.dp, end = 10.dp),
            border = outline(enabled),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant),
        ) {
            Text(mic.label, maxLines = 1)
            Icon(painterResource(AppIcons.ExpandMore), null, Modifier.padding(start = 4.dp).size(18.dp))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (source in MicSource.entries) {
                DropdownMenuItem(
                    text = { Text(source.label) },
                    trailingIcon = if (source == mic) {
                        { Icon(painterResource(AppIcons.Check), null, Modifier.size(18.dp)) }
                    } else null,
                    onClick = {
                        open = false
                        onMic(source)
                    },
                )
            }
        }
    }
}

@Composable
private fun Problem(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
}

@Composable
private fun outline(enabled: Boolean) =
    BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (enabled) 1f else 0.3f))

internal fun Context.allows(permission: String) =
    checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

private const val RETRY_MS = 3_000L
