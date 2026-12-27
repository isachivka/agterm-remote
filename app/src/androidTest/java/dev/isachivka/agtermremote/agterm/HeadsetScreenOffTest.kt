package dev.isachivka.agtermremote.agterm

import android.content.Intent
import android.os.Build
import android.os.PowerManager
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.isachivka.agtermremote.debug.ComposeHostActivity
import dev.isachivka.agtermremote.debug.EmulatorHeadset
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

class HeadsetScreenOffTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private fun shell(command: String) {
        android.os.ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)
        ).use { it.readBytes() }
    }

    private fun await(condition: () -> Boolean) {
        repeat(100) {
            if (condition()) return
            Thread.sleep(100)
        }
        error("Timed out: ${HeadsetService.state.value}")
    }

    @Test fun refusesBuiltInAudioWithoutBluetooth() {
        assumeTrue(Build.MODEL.contains("sdk_gphone") &&
            InstrumentationRegistry.getArguments().getString("headsetLab") == "yes")
        val context = instrumentation.targetContext
        val intent = Intent(context, HeadsetService::class.java)
        ActivityScenario.launch(ComposeHostActivity::class.java).use { scenario ->
            try {
                scenario.onActivity { it.startForegroundService(intent) }
                await { HeadsetService.state.value.error?.contains("Bluetooth") == true }
                check(!HeadsetService.state.value.active)
            } finally {
                context.stopService(intent)
            }
        }
    }

    @Test fun toggleWhileAsleep() = exerciseHeadset(MicSource.HEADSET)

    @Test fun phoneMicWhileAsleep() = exerciseHeadset(MicSource.PHONE)

    @Test fun repeatedVoiceInputWhileAsleep() = exerciseHeadset(MicSource.AIRPODS)

    @Test fun transientFocusLossDuringReplyWhileLocked() {
        assumeTrue(Build.MODEL.contains("sdk_gphone") &&
            InstrumentationRegistry.getArguments().getString("headsetLab") == "yes")
        val context = instrumentation.targetContext
        val power = context.getSystemService(PowerManager::class.java)!!
        val audio = context.getSystemService(android.media.AudioManager::class.java)!!
        val other = android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setOnAudioFocusChangeListener { }.build()
        val intent = Intent(context, EmulatorHeadset::class.java)
            .putExtra("mic", MicSource.AIRPODS.name)
            .putExtra("session", "tab").putExtra("peer", "lab").putExtra("title", "Test")
        val state = HeadsetService.state
        EmulatorHeadset.wire.reset()
        EmulatorHeadset.queued.clear()
        ActivityScenario.launch(ComposeHostActivity::class.java).use { scenario ->
            try {
                scenario.onActivity { it.startForegroundService(intent) }
                await { state.value.status.startsWith("Ready") }
                shell("input keyevent KEYCODE_SLEEP")
                await { !power.isInteractive }
                EmulatorHeadset.queued.add("interrupted")
                await { state.value.status == "Speaking" }
                check(audio.requestAudioFocus(other) == android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
                await { state.value.paused && state.value.missed }
                audio.abandonAudioFocusRequest(other)
                await { state.value.status.startsWith("Ready") }
                check(state.value.active && !state.value.paused && state.value.missed && !power.isInteractive)
                EmulatorHeadset.queued.add("fresh")
                await { state.value.status == "Speaking" }
                await { EmulatorHeadset.wire.toString().contains("fresh") }
            } finally {
                audio.abandonAudioFocusRequest(other)
                context.stopService(intent)
                EmulatorHeadset.queued.clear()
                shell("input keyevent KEYCODE_WAKEUP")
                shell("wm dismiss-keyguard")
            }
        }
    }

    @Test fun browserTakesFocus() {
        assumeTrue(Build.MODEL.contains("sdk_gphone") &&
            InstrumentationRegistry.getArguments().getString("headsetLab") == "yes")
        val context = instrumentation.targetContext
        val audio = context.getSystemService(android.media.AudioManager::class.java)!!
        val browser = android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN)
            .setOnAudioFocusChangeListener { }.build()
        val intent = Intent(context, EmulatorHeadset::class.java)
            .putExtra("mic", MicSource.AIRPODS.name)
            .putExtra("session", "tab").putExtra("peer", "lab").putExtra("title", "Test")
        val state = HeadsetService.state
        EmulatorHeadset.wire.reset()
        EmulatorHeadset.queued.clear()
        ActivityScenario.launch(ComposeHostActivity::class.java).use { scenario ->
            try {
                scenario.onActivity { it.startForegroundService(intent) }
                await { state.value.status.startsWith("Ready") }
                shell("cmd media_session dispatch play-pause")
                await { state.value.status.startsWith("Recording") }
                Thread.sleep(500)
                check(audio.requestAudioFocus(browser) == android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
                await { state.value.paused }
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
                EmulatorHeadset.queued.addAll(listOf("first", "second", "third"))
                await { EmulatorHeadset.wire.toString().contains("third") }
                check(state.value.active && state.value.missed && state.value.paused)
                check("voice-send" !in EmulatorHeadset.wire.toString())
                audio.abandonAudioFocusRequest(browser)
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
                scenario.onActivity { it.startService(Intent(intent).setAction(HeadsetService.RESUME)) }
                await { state.value.status.startsWith("Ready") }
                repeat(15) {
                    Thread.sleep(100)
                    check(state.value.status.startsWith("Ready") && state.value.missed)
                }
                check(state.value.mic == MicSource.AIRPODS && state.value.title == "Test")
                scenario.onActivity { it.startService(Intent(intent).setAction(HeadsetService.REPLAY)) }
                await { state.value.status == "Speaking" }
                await { state.value.status.startsWith("Ready") && !state.value.missed }
                shell("cmd media_session dispatch play-pause")
                await { state.value.status.startsWith("Recording") }
            } finally {
                audio.abandonAudioFocusRequest(browser)
                context.stopService(intent)
                EmulatorHeadset.queued.clear()
            }
        }
    }

    private fun exerciseHeadset(mic: MicSource) {
        assumeTrue(Build.MODEL.contains("sdk_gphone") &&
            InstrumentationRegistry.getArguments().getString("headsetLab") == "yes")
        val context = instrumentation.targetContext
        val power = context.getSystemService(PowerManager::class.java)!!
        val intent = Intent(context, EmulatorHeadset::class.java)
            .putExtra("mic", mic.name)
            .putExtra("session", "tab").putExtra("peer", "lab").putExtra("title", "Test")
        EmulatorHeadset.wire.reset()
        ActivityScenario.launch(ComposeHostActivity::class.java).use { scenario ->
            try {
                scenario.onActivity { it.startForegroundService(intent) }
                await { HeadsetService.state.value.status.startsWith("Ready") }
                check(HeadsetService.state.value.mic == mic)
                Thread.sleep(500)
                shell("input keyevent KEYCODE_SLEEP")
                await { !power.isInteractive }
                // Simulate the OS withdrawing the communication route while idle.
                val audio = context.getSystemService(android.media.AudioManager::class.java)!!
                audio.clearCommunicationDevice()
                Thread.sleep(8500)
                check(HeadsetService.state.value.active)
                val voice = mic == MicSource.AIRPODS
                val count = if (voice) 3 else 1
                repeat(count) { index ->
                    shell("cmd media_session dispatch play-pause")
                    await { HeadsetService.state.value.status.startsWith("Recording") }
                    Thread.sleep(900)
                    if (voice) instrumentation.runOnMainSync { EmulatorHeadset.finishVoice!!(true) }
                    else shell("cmd media_session dispatch play-pause")
                    await { HeadsetService.state.value.status == "Speaking" }
                    await { HeadsetService.state.value.status.startsWith("Ready") }
                    await { EmulatorHeadset.wire.toString().contains("lab-clip-${index + 1}") }
                    check(!power.isInteractive)
                }
                check(HeadsetService.state.value.presses == if (voice) count else 2)
                val sent = EmulatorHeadset.wire.toString().lineSequence()
                    .filter { it.isNotBlank() }.map { JSONObject(it) }
                    .filter { it.getString("verb") == "voice-send" }.toList()
                check(sent.size == count)
                sent.forEach {
                    check(it.getString("peer") == "lab" && it.getString("session") == "tab")
                    check(it.getString("content").length > 10668)
                }
                shell("cmd media_session dispatch headsethook")
                await { HeadsetService.state.value.status.startsWith("Recording") }
                Thread.sleep(600)
                if (voice) instrumentation.runOnMainSync { EmulatorHeadset.finishVoice!!(false) }
                else context.stopService(intent)
                await { !HeadsetService.state.value.active }
                Thread.sleep(400)
                check(EmulatorHeadset.wire.toString().lines().count { "voice-send" in it } == count)
            } finally {
                context.stopService(intent)
                shell("input keyevent KEYCODE_WAKEUP")
                shell("wm dismiss-keyguard")
            }
        }
    }
}
