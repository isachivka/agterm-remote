# Security policy

## Reporting a vulnerability

Report privately, through GitHub's private security advisories:

**<https://github.com/isachivka/agterm-remote/security/advisories/new>**

That opens a report only the maintainer can see, and it is the only private route into this project.
Please do not open a public issue, and please do not post the details in a pull request or a
discussion. Nothing on GitHub outside that advisory form is private, so start there even if all you
have is a suspicion.

Include, as far as you can: what an attacker gains, the steps to reproduce it, and the versions of
the Mac app, the Android app and agterm you saw it on.

The project is maintained by one person in his spare time, so expect an acknowledgement in days
rather than hours. Fixes ship in the next release; advisories are published once a fix is available.

## Supported versions

Only the latest release. There is no back-porting.

## Threat model

What the design is meant to withstand, and what it is not:

| Adversary | Outcome |
|---|---|
| Anyone on the internet who finds the port | TLS handshake failure; bounded work; no log line per attempt; no disk write |
| A proxy or router in the path | Moves bytes it cannot read; mTLS runs inside the upgraded stream |
| A man in the middle during pairing | Fails when the server certificate does not match the fingerprint carried in the QR code |
| Someone who photographs the QR code | Has five minutes and one attempt at a single-use token, and must also reach the address |
| A stolen phone | Holds a hardware-backed key it cannot export; the owner unpairs from the Mac |
| A stolen laptop | Holds everything. Out of scope, as it is for any terminal on that machine |

### What a page may do once pages are on

The bridge can hand the reviews and HTML pages open in agterm to a paired phone. That is off unless the
bridge is started with `-pages`, and nothing in the released apps starts it that way yet.

While it is on, a page agterm hands over keeps the powers it has on the Mac. An HTML page can ask agterm
to create sessions and type into them, and a page opened with `--js` can do so without a tap. That is
wider than the bridge's own closed list of verbs, and it is deliberate: the page is the same page, from
the same person. What the bridge holds is that such a request is passed on only for a page agterm is
handing to that phone at that moment, over the pinned connection. The phone never receives the token
that claims a page, and agterm applies its own limits to what a page may ask. A page stays open for as
long as the phone shows it, so the pairing is checked for all of that time: unpairing a phone ends the
page it has within seconds.

### A stolen laptop is explicitly out of scope

Someone with the unlocked Mac already has the terminal, the shell and every key on the machine. This
project does not defend against that, and no design of it could: it is a client of a terminal that
is already there. Full-disk encryption and a locked screen are the defence, and they are the
operating system's job, not this project's.
