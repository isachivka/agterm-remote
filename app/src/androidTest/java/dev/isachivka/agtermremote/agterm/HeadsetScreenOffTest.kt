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

    @Test fun toggleWhileAsleep() = exerciseHeadset(false)

    @Test fun phoneMicWhileAsleep() = exerciseHeadset(true)

    private fun exerciseHeadset(phoneMic: Boolean) {
        assumeTrue(Build.MODEL.contains("sdk_gphone") &&
            InstrumentationRegistry.getArguments().getString("headsetLab") == "yes")
        val context = instrumentation.targetContext
        val power = context.getSystemService(PowerManager::class.java)!!
        val intent = Intent(context, EmulatorHeadset::class.java)
            .putExtra("phoneMic", phoneMic)
            .putExtra("session", "tab").putExtra("peer", "lab").putExtra("title", "Test")
        EmulatorHeadset.wire.reset()
        ActivityScenario.launch(ComposeHostActivity::class.java).use { scenario ->
            try {
                scenario.onActivity { it.startForegroundService(intent) }
                await { HeadsetService.state.value.status.startsWith("Ready") }
                check(HeadsetService.state.value.phoneMic == phoneMic)
                Thread.sleep(500)
                shell("input keyevent KEYCODE_SLEEP")
                await { !power.isInteractive }
                // Simulate the OS withdrawing the communication route while idle.
                val audio = context.getSystemService(android.media.AudioManager::class.java)!!
                audio.clearCommunicationDevice()
                Thread.sleep(8500)
                check(HeadsetService.state.value.active)
                shell("cmd media_session dispatch play-pause")
                await { HeadsetService.state.value.status.startsWith("Recording") }
                Thread.sleep(900)
                shell("cmd media_session dispatch play-pause")
                await { HeadsetService.state.value.status == "Speaking" }
                await { HeadsetService.state.value.status.startsWith("Ready") }
                await { EmulatorHeadset.wire.toString().contains("lab-clip") }
                check(!power.isInteractive)
                check(HeadsetService.state.value.presses == 2)
                val commands = EmulatorHeadset.wire.toString().lineSequence()
                    .filter { it.isNotBlank() }.map { JSONObject(it) }
                val sent = commands.single { it.getString("verb") == "voice-send" }
                check(sent.getString("peer") == "lab" && sent.getString("session") == "tab")
                check(sent.getString("content").length > 10668)
                shell("cmd media_session dispatch headsethook")
                await { HeadsetService.state.value.status.startsWith("Recording") }
                Thread.sleep(600)
                context.stopService(intent)
                await { !HeadsetService.state.value.active }
                Thread.sleep(400)
                check(EmulatorHeadset.wire.toString().lines().count { "voice-send" in it } == 1)
            } finally {
                context.stopService(intent)
                shell("input keyevent KEYCODE_WAKEUP")
                shell("wm dismiss-keyguard")
            }
        }
    }
}
