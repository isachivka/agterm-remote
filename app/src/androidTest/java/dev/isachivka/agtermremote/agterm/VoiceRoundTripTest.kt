package dev.isachivka.agtermremote.agterm

import androidx.test.platform.app.InstrumentationRegistry
import dev.isachivka.agtermremote.pairing.PairedLaptop
import dev.isachivka.agtermremote.pairing.PhoneIdentity
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Opt-in only. Never address a production session from instrumentation. */
class VoiceRoundTripTest {
    @Test fun pairedAudio() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.filesDir, "voice-test.pcm")
        assumeTrue(InstrumentationRegistry.getArguments().getString("voiceLab") == "yes" && file.exists())
        val profile = requireNotNull(PairedLaptop(context).read())
        BridgeConnection.open(profile, PhoneIdentity.keyManager()).use { link ->
            val target = link.voiceTargets().single()
            check(target.id == "aaaaaaaa-bbbb-cccc-dddd-000000000000" && target.group == "Emulator")
            link.sendVoice(target, file.readBytes())
            repeat(60) {
                val clip = link.pollVoice("")
                if (clip != null) {
                    assertTrue(clip.wave.size > 44 && String(clip.wave, 0, 4) == "RIFF")
                    check(link.pollVoice("")?.id == clip.id)
                    check(link.pollVoice(clip.id) == null)
                    return
                }
                Thread.sleep(250)
            }
            error("No spoken reply")
        }
    }
}
