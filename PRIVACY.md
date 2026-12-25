# Privacy policy

**Agterm Remote connects your devices directly or through your configured proxy. The project runs no hosted service.**

This is the privacy policy for the Android application `dev.isachivka.agtermremote` and for the macOS
application it pairs with. Both are open source under Apache-2.0; the whole of their source is at
<https://github.com/isachivka/agterm-remote>, and anything stated here can be checked against it.

## What the app collects

Nothing. There is no analytics, no crash reporting, no advertising identifier, no telemetry and no
account. The project receives no app telemetry. Your chosen agents and speech tools may use external services under their own policies.

## Where data goes instead

The Android app talks to **one** machine: the computer the person using it chooses, running the
macOS half of this same project, at an address that person supplies. That connection is mutually
authenticated with certificates the two devices exchange once, during pairing, and nothing else can
read it. The author has no access to that machine, to that connection, or to anything carried over
it.

## Optional voice

Holding the talk button records audio in memory. On release the app sends the recording through the paired connection to the Mac. Its configured transcription tool processes a temporary WAV. The resulting text is sent to the selected agent through Mailbox and may be retained in session history. Spoken replies travel back as audio. The phone uses a temporary private playback file and deletes it after playback. The selected session ID is stored locally. The Mac microphone is a separate, optional input.

## What is stored on the phone, and only on the phone

- **A private key**, generated inside the phone's hardware-backed Android Keystore during pairing.
  It cannot be extracted from the device — not by this app, and not by anyone with the file.
- **The paired computer's certificate fingerprint and address**, so the phone knows which machine it
  is allowed to talk to.
- **A small amount of interface state**, such as which workspaces are collapsed.

All of it lives in the app's private storage. Uninstalling the app destroys all of it, including the
key, which is why an uninstall means pairing again.

## Permissions, and why each exists

- **Microphone** — to capture speech on the Voice screen. Terminal features work without microphone access.
- **Camera** — to read the pairing QR code, and for nothing else. Frames are analysed in memory as
  they arrive and are never written to storage or transmitted. The permission is optional: the same
  code can be pasted as text instead, and the app works without ever being granted the camera.
- **Internet** — to reach the computer the person paired with, at the address they supplied. No other
  destination is ever contacted.

## Children

The application is not directed at children and collects no data from anyone, including children.

## Changes

This policy is versioned in the repository along with the code it describes. Its history is public:
<https://github.com/isachivka/agterm-remote/commits/main/PRIVACY.md>.

## Contact

Open an issue at <https://github.com/isachivka/agterm-remote/issues>.
