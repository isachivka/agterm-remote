# Voice in Agterm Remote

Tap the microphone beside the keyboard to open Voice for the current session’s left pane. If it is unavailable, refresh or choose another session. Opening **Voice** from the session list still uses your last manual selection. Enable the microphone, then hold **Hold to talk** and release to send. Stay on this screen to listen. Backgrounding the app cancels a touchscreen recording. The screen stays awake while visible. The phone remembers its own selection. On the Mac, use **Voice → Session** and **Turn On Mac Mic** for independent local speech. Changing the phone's target never changes the Mac's selection.

## Headset mode on Android

Connect your headset with call and media audio enabled. Choose a session in **Voice**, allow microphone access and tap **Headset · screen off**. Choose an input before locking the screen.

- **AirPods mic** uses the Bluetooth voice input profile. Allow Nearby devices access when prompted. Press the stem once, wait for the recording beep, speak, then press again to send. Wait for the ready cue before locking the phone. Recording only begins after the app verifies a stable headset input. It never switches to phone capture on failure.
- **Phone mic** records on the phone and keeps both headset presses in media mode.
- **Headset mic** uses the standard call audio route for other headsets that deliver media buttons while recording.

In AirPods mode the second press normally ends the Bluetooth voice input session. Android reports this as an audio disconnection, so only the first press may appear in the media button count. The app ignores startup transitions and checks that the same headset remains connected, call audio has ended and the phone is outside a call before sending. An unexpected end to voice input while the headset stays connected can also finish a turn. Button behavior varies by headset and firmware.

Press during a reply to interrupt it and record again. A call or another player pauses headset mode and discards an unfinished recording. The selected session and microphone stay active in the panel. When playback ends, tap **Resume headset** if Android has not returned focus. Only the most recent missed audio clip is kept for optional playback. Stop from the screen or notification to discard an unfinished recording. Recordings that reach two minutes are discarded. Replies use stereo when available. Playback starts muted until Android confirms the selected output.

For an emulator-only smoke test, use a disposable Android emulator with the debug and instrumentation APKs and microphone access for the debug app. Run HeadsetScreenOffTest with the instrumentation argument headsetLab=yes. This uses a debug-only synthetic peer, the emulator microphone and speaker, and Android media events. It never sends a request to a paired Mac.

## Data flow

1. Android uses its existing paired connection. The bridge launches the bundled Python worker on demand via private pipes. There is no voice listener or additional pairing step.
2. `voice-list` returns only sessions with a reachable Mailbox peer in the left pane. `voice-send` carries the selected tab ID, peer ID and mono signed 16-bit PCM at 16 kHz, between 0.25 and 120 seconds. The Mac checks the mapping again after transcription. A replaced peer or empty transcript stops delivery.
3. The worker registers its own virtual Mailbox session. Local Parakeet transcribes the recording. Mailbox routes the text to the existing agent, which retains its tools and permissions. Mailbox carries the request and automatic final reply. Install the [voice-coordinator skill](skills/voice-coordinator/SKILL.md) for each harness to request a brief plan and public milestones.
4. The TTS adapter writes a WAV to a temporary file. The phone polls with `voice-poll` and acknowledges the last clip after playback. The queue belongs to the paired identity and lives in memory. Restarting the bridge drops pending audio. An interrupted send is never retried automatically.

## Mac prerequisites

Use Python 3.11 or newer, the existing agterm CLI, Mailbox CLI and daemon, an STT command and a speech renderer. The Mac bundle includes the Python code. It does not install models, virtual environments, Mailbox or agent skills. The optional Mac microphone path also needs ffmpeg. No separate voice app is needed.

The menu and bridge read `~/.config/agterm-voice/menu.json` for compatibility. Example:

```json
{"setup":"agterm","config":"airpods.toml","python":"/opt/homebrew/bin/python3"}
```

Use [example.toml](example.toml) as a starting point for the named profile. Set an absolute path for the STT executable. The bundled [Parakeet adapter source](asr) uses an existing FluidAudio v3 model cache. A custom adapter accepts one WAV path per line and returns a JSON object with a text field.

For phone playback, configure a TTS command that accepts text on stdin and supports `--out FILE`. The example's plain macOS say command is for local playback only. To use the bundled Silero adapter, set the top-level TTS array to `["/opt/homebrew/bin/python3", "-m", "voice.silero"]`. Put a JSON object with a trusted local model directory as `root` and speaker name as `speaker` in `~/.config/agterm-voice/speech/silero.json`. That directory must already contain model.pt and a Python virtual environment with torch, num2words and transliterate. Optional pronunciation overrides live alongside silero.json in pronunciation.json. Keep all personal configuration outside the source tree.

## Verification

Run `python3 -m unittest` from speech. Set `VOICE_TEST_MAILBOX=1` to include synthetic Mailbox clients. Run `go test ./...` in bridge, `swift test` in mac and `./gradlew assembleDebug testDebugUnitTest lintDebug assembleDebugAndroidTest` at the repository root. VoiceRoundTripTest requires an explicitly selected emulator fixture, a private PCM sample and an isolated paired bridge with a synthetic recipient. It skips normal installations.

## Spoken progress

Agterm watches new public assistant messages in the selected Claude Code or Codex session, starting at a unique voice marker. It speaks the initial short plan directly. Claude text is eligible once a tool follows it. A missing session log leaves final replies working.

To enable milestone summaries, set `narrator = "codex-luna"` under `[transports.mailbox]` in the active Mac TOML file. This opts into sending filtered text to OpenAI even for Claude turns. Install the Codex CLI and sign in with ChatGPT. Every 30 seconds at most, the worker sends the task, up to three prior lines and up to five new public updates to GPT-6 Luna in a temporary subscription session. Silence, repeated information and failed requests produce no announcement. The final reply cancels queued progress before playback handoff. Audio already handed to a player may finish.

## Optional local Alisa voice

For Russian synthesis, run [Pulsar TTS/STT](https://github.com/vevsvevs/pulsar-tts-stt) on the paired Mac. Use native 22,050 Hz mode and map the Wyoming port with `-p 127.0.0.1:19202:10200`. Keep STT disabled to retain your existing recognizer. The adapter was tested with Pulsar 1.0.1. Set the top-level TTS command in the active Mac profile to `["/opt/homebrew/bin/python3", "-m", "voice.alisa"]`. The adapter uses the optional pronunciation dictionary and falls back to the existing Silero adapter on connection failure or for English. Configure that adapter separately. No voice weights, containers or model downloads ship with the app.
