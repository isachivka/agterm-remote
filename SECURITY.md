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

### What a page may do

The bridge hands the reviews and pages open in agterm to a paired phone when the owner opens them there.
The Mac app starts the bridge with `-pages`; without that flag the bridge carries none.

A page agterm hands over keeps the powers it has on the Mac. An HTML page can ask agterm
to create sessions and type into them, and a page opened with `--js` can do so without a tap. That is
wider than the bridge's own closed list of verbs, and it is deliberate: the page is the same page, from
the same person. What the bridge holds is that such a request is passed on only for a page agterm is
handing to that phone at that moment, over the pinned connection. The phone never receives the token
that claims a page, and agterm applies its own limits to what a page may ask. A page stays open for as
long as the phone shows it, so the pairing is checked for all of that time: unpairing a phone ends the
page it has within seconds.

On the phone a page is drawn by the system's WebView, and what it may do there depends on where it came from:

- An HTML file reaches agterm only from its main frame. Frames inside it are refused. Another HTML file it links
  to, inside the folder agterm lets it read, has the same way to agterm, as on the Mac. Without `--js` a
  content security policy lets nothing run but this app's own script behind the page's buttons.
- A link opened with `--url` is loaded by the phone itself, from the internet, and has no way to agterm. It
  stays on the server it was opened with unless it was opened with `--browse`, and the bar names the site.
- A page at plain `http` on the Mac's own loopback, opened with `--url`, comes through the bridge. See below.
- Markdown, text and pictures load nothing from a network. Their contents never become markup or script.
- No page can read the phone's files or use the camera, the microphone or the location. A page on the Mac's own loopback
  may ask for files, after a tap and while it is on its own server: the system's picker opens, and the page gets
  the files the owner chooses there and no others. The app cannot tell whether the page itself asked or a frame inside it.
- A link that leads out of a page opens in the browser, after a question. The app's own link to a session is the exception:
  tapped in a web page, it opens that session at once. Any page in the phone's browser and any app can open the same link. It
  names a session and a pane and can do no more than show them: nothing is typed, made or closed. Of two panes the one it
  names is also maximized on the Mac, as when the session is opened from the list.
- Cookies and stored data belong to one page and are erased with it, or when the next page is opened if the app
  was killed meanwhile. Pages opened with `--persistent` share a store that stays until the app's data is cleared.
  This takes an Android System WebView with profiles; an older one has one store, erased with every page.

### A page on the Mac's own loopback

Such a page is often a tool that asks for no password, because only programs on the Mac can reach it. The
paired phone now can too, while agterm shows it that page, and can do there whatever the page can.

What the bridge holds: the phone names a page and never a host or a port. The address is the one agterm gave for a
page this phone has open at that moment, and only plain `http` to `127.0.0.1`, `::1` or `localhost` is dialled.
What is connected is that whole server, not one path of it. The connections end with the page, the view and the pairing.

What the phone holds: the app listens on a free port of the phone's `127.0.0.1` while the page is open, and any other app
on the phone can connect to it. So every request must carry a random cookie, new for each opening, which only the page's
WebView is given and which its scripts cannot read. A request without it is answered 403 and nothing of it
reaches the Mac; the cookie is taken out of the others. Requests whose end cannot be told for certain are refused, and
WebSocket is not carried.

A cookie does not tell ports apart, so the WebView would show it to another app listening on the phone's loopback.
Each such page therefore has a store of its own, never shared with a page from another address, and what it asks of any
other port of the phone is blocked. A WebView without profiles opens no such page.

What remains: Android does not let an app stop a page's WebSocket, or the redirect of its picture or script, on the way to
another port of the phone. Only the page from the Mac could start one, and some app on the phone would have to
be listening there to gain the use of that page while it stays open.

### A stolen laptop is explicitly out of scope

Someone with the unlocked Mac already has the terminal, the shell and every key on the machine. This
project does not defend against that, and no design of it could: it is a client of a terminal that
is already there. Full-disk encryption and a locked screen are the defence, and they are the
operating system's job, not this project's.
