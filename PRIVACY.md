# Privacy policy

**Agterm Remote connects your devices directly or through your configured proxy. The project runs no hosted service.**

This is the privacy policy for the Android application `dev.isachivka.agtermremote` and for the macOS
application it pairs with. Both are open source under Apache-2.0; the whole of their source is at
<https://github.com/isachivka/agterm-remote>, and anything stated here can be checked against it.

## What the app collects

Nothing. There is no analytics, no crash reporting, no advertising identifier, no telemetry and no
account. The project receives no app telemetry. Your chosen agents and speech tools may use external services under their own policies.

## Where data goes instead

Apart from the pages described below, the Android app talks to **one** machine: the computer the person using it chooses, running the
macOS half of this same project, at an address that person supplies. That connection is mutually
authenticated with certificates the two devices exchange once, during pairing, and nothing else can
read it. The author has no access to that machine, to that connection, or to anything carried over
it.

## Pages opened from the Mac

When you open a review or a page from agterm on the phone, its contents come over the same paired connection.
Two kinds of page can reach other servers, and only while you have them open. A web address opened in agterm
with `--url` is loaded by the phone directly, so that site sees the phone's network address as it would in a
browser. An HTML file may refer to pictures, styles or scripts on other servers, and the phone loads those the
same way. The app sends such servers nothing of its own.

A page's cookies and data are erased when the page leaves the phone. If the app is stopped while a page is open,
they are erased the next time it opens one. Pages opened with `--persistent` keep theirs in the app's private
storage until you clear the app's data or uninstall it. On a phone with an old Android System WebView all pages
share one store, and closing any page erases all of it.

## Optional voice

Holding the talk button records audio in memory. On release the app sends the recording through the paired connection to the Mac. Its configured transcription tool processes a temporary WAV. The resulting text is sent to the selected agent through Mailbox and may be retained in session history. Spoken replies travel back as audio. The phone uses a temporary private playback file and deletes it after playback. The chosen microphone is stored locally. The Mac microphone is a separate, optional input.

Agterm reads new public assistant messages from the selected local session log for spoken progress. Optional Codex Luna summaries send filtered task text, recent spoken updates and new assistant messages to OpenAI using the Mac owner's ChatGPT subscription, including when Claude is selected. Filtering cannot guarantee removal of sensitive content. Audio, tool results and private reasoning are excluded from this summary request. Omit the narrator setting to disable these requests.

**Headset mode** starts only when enabled from the voice panel of an open session. A visible foreground service listens for media buttons while the screen is locked. It uses the phone or headset microphone you chose on that panel. The first press starts microphone capture and the next sends that recording. In AirPods mode the app interprets the end of Bluetooth voice input while the headset stays connected as the second press. An unexpected end to that audio stream can also send the recording. Stopping the service or disconnecting the headset discards a recording in progress. The service keeps the phone awake temporarily after a press to receive replies. It does not restart itself after the process is killed.

## What is stored on the phone, and only on the phone

- **A private key**, generated inside the phone's hardware-backed Android Keystore during pairing.
  It cannot be extracted from the device — not by this app, and not by anyone with the file.
- **The paired computer's certificate fingerprint and address**, so the phone knows which machine it
  is allowed to talk to.
- **A small amount of interface state**, such as which workspaces are collapsed.
- **Cookies and data of web pages** opened from the Mac with `--persistent`.

All of it lives in the app's private storage. Uninstalling the app destroys all of it, including the
key, which is why an uninstall means pairing again.

## Permissions, and why each exists

- **Nearby devices (Bluetooth connect)** — requested only for AirPods mic to control voice input on a connected headset. The app does not scan for nearby devices.
- **Microphone** — to capture speech in the voice panel or in user-enabled headset mode while locked. Terminal features work without microphone access.
- **Foreground service for microphone and playback** — to keep headset controls and voice replies available with the screen off.
- **Foreground service, for up to three minutes** — to keep a page of the Mac connected while you choose files for it in the system's picker.
- **Modify audio settings** — to select the headset for communication and release it when the mode stops.
- **Wake lock** — to keep the CPU running for up to ten minutes after a press without turning on the screen.
- **Camera** — to read the pairing QR code, and for nothing else. Frames are analysed in memory as
  they arrive and are never written to storage or transmitted. The permission is optional: the same
  code can be pasted as text instead, and the app works without ever being granted the camera.
- **Internet** — to reach the computer the person paired with, at the address they supplied, and to load a web
  page opened from that computer. No other destination is ever contacted.

## Children

The application is not directed at children and collects no data from anyone, including children.

## Changes

This policy is versioned in the repository along with the code it describes. Its history is public:
<https://github.com/isachivka/agterm-remote/commits/main/PRIVACY.md>.

## Contact

Open an issue at <https://github.com/isachivka/agterm-remote/issues>.
