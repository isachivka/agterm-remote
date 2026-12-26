# Voice in Agterm Remote

Open **Voice** in the Android session list. Pick a session, enable the microphone, then hold **Hold to talk** and release to send. Stay on this screen to listen. Backgrounding the app cancels a touchscreen recording. The screen stays awake while visible. The phone remembers its own selection. On the Mac, use **Voice → Session** and **Turn On Mac Mic** for independent local speech. Changing the phone's target never changes the Mac's selection.

## Headset mode on Android

Connect a Bluetooth headset with call audio enabled. Choose a session, allow microphone access and tap **Headset · screen off** while the app is open. Choose **Phone mic** for AirPods to keep both presses in media mode, or **Headset mic** to capture directly on the headset. Some headsets repurpose their button during call audio. Wait for the ready cue before locking the phone. Press Play/Pause once, wait for the beep, speak, and press again to send. Press during a spoken answer to interrupt it and start a new recording. Stop from the screen or media notification. A disconnected headset ends the mode. An unfinished recording is discarded on stop or after two minutes.

Headset mode requests audio focus and may pause your music or video. In Headset mic mode it requests the call audio route for recording and releases it afterwards. Replies use the same headset’s stereo media output when available. Playback starts muted until Android confirms the selected output. Android can release that route during silence without ending the session. A call or another player can take over audio focus and media buttons. The press counter on the Headset panel shows which presses reached this app. Close the other player and restart headset mode to reacquire control. The app does not use accessibility services or a continuous silent track. Bluetooth routing and button mapping depend on the physical headset.

For an emulator-only smoke test, use a disposable Android emulator with the debug and instrumentation APKs and microphone access for the debug app. Run HeadsetScreenOffTest with the instrumentation argument headsetLab=yes. This uses a debug-only synthetic peer, the emulator microphone and speaker, and Android media events. It never sends a request to a paired Mac.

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
