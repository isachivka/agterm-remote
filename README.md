# agterm-remote

Your [agterm](https://github.com/umputun/agterm) sessions on your phone. Pair by scanning one QR
code.

> **Early.** The first release exists and installs. The Android half ships to Play's internal
> testing track rather than to the store, and the QR code has never been read by a real camera on
> real hardware — [docs/pairing.md](docs/pairing.md) says what was proved and how to close it.

## What it is

Two programs that put a Mac's agterm sessions on an Android phone:

- a **macOS menu-bar app**, installed on the machine agterm runs on, which carries the bridge;
- an **Android app**, which shows the same sessions and workspaces, scrollback, typing, resizing and
  pane splits.

A review or a page open over a session (`agtermctl review open`, `session overlay open --html`, `--url`,
`--markdown`, `--text`, `--image`) can be opened and answered on the phone too, with agterm 0.50.0 or later. It covers its
pane there as it does on the Mac, and back leaves it open. What such a
page may do there is in [SECURITY.md](SECURITY.md).

Pairing is one QR code shown by the Mac app and scanned by the phone. After that the two hold each
other's keys and talk over a mutually authenticated TLS connection.

The scanner has been run end to end against a real bridge on an emulator's virtual scene. It has
**not** been run against a real camera on real hardware, which is an acceptance criterion rather than
a nicety — [docs/pairing.md](docs/pairing.md) records what was proved, what was not, and exactly how
to close it.

## Voice

Tap the microphone beside the keyboard in an open Android session: a panel under the terminal talks to its left pane, with the microphone you pick on it. The paired Mac runs the speech adapters. Its menu also offers an independent local microphone and session selector. See [voice setup and architecture](speech/README.md) for prerequisites.

## agterm is a prerequisite

[agterm](https://github.com/umputun/agterm) is a separate macOS terminal, by a different author.
This project is a client of its local control socket: it has no terminal of its own, spawns no shell,
and shows nothing that is not an agterm session. You install and run agterm yourself; this project
cannot bundle it.

Because the socket belongs to agterm, its shape is not under this project's control. Releases here
name the agterm versions they were verified against.

## Install

**The Mac app** — download `AgtermRemote-<version>.dmg` from
[Releases](https://github.com/isachivka/agterm-remote/releases), open it, and drag the app to
Applications. The Go bridge is inside the bundle; there is nothing else to install, no `go install`
first and no launchd plist afterwards. The bridge is a child process of the app and dies with it.

The bundle is **ad-hoc signed**, not signed with a paid Apple Developer ID and not notarised. macOS
will therefore refuse the first launch and offer the app in System Settings → Privacy & Security
instead, where **Open Anyway** allows it. The exact wording changes between macOS versions, so this
paragraph describes the shape of it rather than pretending to a transcript nobody recorded.

Building it yourself gets you the same bundle and the same signature:

```
cd mac && ./scripts/bundle.sh
```

**The phone app** — Play's internal testing track, which needs an invitation from the developer
account. There is no public listing yet.

```
./gradlew installDebug   # or build it yourself
```

## Arrange an address

The phone dials the Mac directly. How it gets there is yours to arrange and this project integrates
with none of it: a port forward with a fixed address, a port forward with a dynamic-DNS name, a
Tailscale or WireGuard address, or a reverse proxy in front. Whatever you choose, the Mac app asks
for one thing: the address the phone should dial. It does not ask what is in between — the bridge
answers TLS and plain HTTP alike on its one port, and the phone works out which to speak and
remembers.

## Pair

Open the Mac app. It opens its one window on first run; save the address, and the code appears
beneath it. On the phone, scan it. That is the whole of it: one code, one direction, no file to move
across and no second scan. The code carries the address, the bridge's certificate fingerprint and a
single-use token that expires in five minutes.

[docs/pairing.md](docs/pairing.md) records what has and has not been proved about the camera — the
read on real hardware is still outstanding. The payload format is in [wire/README.md](wire/README.md),
and the ALPN split that keeps a certificate-less connection away from the API is argued in
`bridge/internal/enroll/alpn.go`.

## Fitting the terminal to the phone

The phone's **Fit** button makes the Mac's agterm window as many columns wide as the phone can show,
so vim, htop and Claude Code lay themselves out for the phone rather than being reflowed by it. The
window goes back to its own width when Fit is pressed again.

### Tall through zmx

With colours through zmx switched on in the phone app, Fit also holds the pane 500 rows tall, and the empty rows a fresh session leaves between its banner and its composer are squeezed out of what the phone reads.
agterm's window cannot be made that tall, so the height is set through the zmx daemon behind the
pane: the bridge connects to it as a second client and states the size, and programs that draw their
own scroller - Claude Code above all - render 500 rows for the phone to read. This works only for
panes agterm runs under zmx ("Live sessions").

While it is on, the pane on the Mac shows the same 500-row stream squeezed into its own viewport, and
typing in it on the Mac hands the pane back to agterm's size until the phone's next poll takes it
again. There are two ways off: press Fit on the phone, or run **Undo phone fit** from agterm's
command palette on the Mac - the bridge installs that command in `keymap.conf`, inside a fenced
block it maintains, and touches nothing else in the file.

## The agent door (optional, off by default)

Besides the phone, the bridge can serve a second, separate door for programs: an MCP server over
streamable HTTP, authorised by API keys, so an assistant running on another machine can open a
session on this Mac, start a coding agent in it with a task, read its screen and answer it.

**This is remote code execution as you, by design.** It exists only when you give the bridge
`--agent-listen host:port` (the Mac app passes it when `agentListenAddress` is set with
`defaults write dev.isachivka.agtermremote agentListenAddress <host:port>`), and it accepts only keys
you issue on this Mac:

```
agterm-remote-bridge agent-key add assistant --state-dir <state dir>     # prints the key once
agterm-remote-bridge agent-key list --state-dir <state dir>
agterm-remote-bridge agent-key revoke assistant --state-dir <state dir>  # effective immediately
```

It is for your own network only. `--agent-listen` must be a literal loopback or private address
(not the wildcard, not a public one), and connections are accepted only from loopback and the RFC 1918
ranges, or from the narrower set given with `--agent-allow <cidr,...>` (the Mac app passes the
`agentAllow` default). Anything else is dropped without an answer. Do not publish the port through a
router or a proxy.

It is its own port, never the phone's: the phone's pinned mTLS path is unchanged and unreachable
with a key. Tools: `list_sessions`, `start_agent`, `create_session`, `send_text`, `read_screen`,
`close_session`. A key sees only the sessions it created unless issued with `--scope all`, never
closes anything it did not create, starts sessions only under its `--cwd-root`, and runs only the
`--agent-command` you chose when issuing it. Every call is logged with the key's name; typed text,
prompts and screens are not. The reasoning is in `bridge/internal/agentdoor`.

## Build and test

```
cd bridge && go test ./...          # the Go bridge, no third-party dependencies
./gradlew testDebugUnitTest         # Android unit tests, from the root
cd mac    && swift test             # the Mac app, including bridge integration tests
./scripts/check-*.sh                # the guards CI requires on every pull request
```

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md), [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md) and
[SECURITY.md](SECURITY.md).

## Licence

[Apache-2.0](LICENSE).
