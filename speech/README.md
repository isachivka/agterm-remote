# Voice in Agterm Remote

Open **Voice** in the Android session list. Pick a session, enable the microphone, then hold **Hold to talk** and release to send. Stay on this screen to listen. Backgrounding the app cancels capture. The screen stays awake while visible. The phone remembers its own selection. On the Mac, use **Voice → Session** and **Turn On Mac Mic** for independent local speech. Changing the phone's target never changes the Mac's selection.

## Data flow

1. Android uses its existing paired connection. The bridge launches the bundled Python worker on demand via private pipes. There is no voice listener or additional pairing step.
2. `voice-list` returns only sessions with a reachable Mailbox peer in the left pane. `voice-send` carries the selected tab ID, peer ID and mono signed 16-bit PCM at 16 kHz, between 0.25 and 120 seconds. The Mac checks the mapping again after transcription. A replaced peer or empty transcript stops delivery.
3. The worker registers its own virtual Mailbox session. Local Parakeet transcribes the recording. Mailbox routes the text to the existing agent, which retains its tools and permissions. With a progress-capable Mailbox and the [voice-coordinator skill](skills/voice-coordinator/SKILL.md), plans, timed updates and the final reply all use that return address.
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
