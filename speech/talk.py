#!/usr/bin/env python3
"""Run from the repository root with Python 3.11+."""
import argparse
from contextlib import ExitStack
from pathlib import Path
import subprocess
import sys
import tomllib

import queue
import select
from voice.audio import recognize
from voice.ports import Router, load
from voice.dialog import Dialog
from voice.language import COMMANDS, PROMPTS
from voice.display import PROFILES
from voice.transport import reply


class SessionSpeaker:
    """Announce a change of speaker once, even across menu toggles."""

    def __init__(self, profile=None, fixed=None):
        self.path = profile.with_suffix(".speaker") if profile else None
        self.last = fixed
        if self.path:
            try:
                self.last = self.path.read_text(encoding="utf-8")
            except (OSError, UnicodeError):
                pass

    def announce(self, sender, note, say):
        if sender == "mailbox" or sender == self.last:
            say(note)
            return
        say(f"{sender}. {note}")
        self.last = sender
        if self.path:
            try:
                self.path.write_text(sender, encoding="utf-8")
            except OSError:
                pass  # Keep deduplicating in memory for read-only profiles.


def pick(cfg, commands, prompts):
    rows = subprocess.check_output(["mailbox", "ls"], text=True).splitlines()[1:]
    choices = []
    for row in rows:
        fields = row.split()
        if len(fields) == 3 and fields[1] in {"claude-code", "codex"} and fields[2] != "offline":
            choices.append(fields[0])
            print(len(choices), *fields)
    if not choices:
        raise ValueError("No reachable sessions reported by mailbox ls")
    indices = input(prompts["pick"]).split()
    aliases = commands["numbers"]
    if not 1 <= len(indices) <= len(aliases):
        raise ValueError("Select between one and five sessions")
    for alias, index in zip(aliases, indices):
        if not index.isdecimal() or not 1 <= int(index) <= len(choices):
            raise ValueError("Invalid session number")
        target = choices[int(index)-1]
        cfg["sessions"][alias] = ["mailbox", target]
        print(alias, "→", target)
    return aliases[0]


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("mode", choices=["listen", "text", "transcribe", "panel", "reply"])
    cli.add_argument("arg", nargs="?")
    cli.add_argument("-c", "--config", type=Path)
    cli.add_argument("--target")
    route = cli.add_mutually_exclusive_group()
    route.add_argument("--pick", action="store_true")
    route.add_argument("--mailbox")
    route.add_argument("--agterm")
    route.add_argument("--agterm-profile", type=Path)
    cli.add_argument("--profile", choices=PROFILES, default="amoled18")
    cli.add_argument("--events", type=Path)
    cli.add_argument("--speak", action="store_true")
    args = cli.parse_args()
    if args.mode == "reply":
        if not args.arg:
            cli.error("Missing reply socket")
        reply(args.arg, sys.stdin.read())
        return
    local = Path.home() / ".config/agterm-voice/config.toml"
    config = args.config or (local if local.exists() else Path("example.toml"))
    cfg = tomllib.loads(config.read_text())
    commands = COMMANDS | cfg.get("commands", {})
    prompts = PROMPTS | cfg.get("prompts", {})
    args.target = args.target or commands["default_target"]
    if args.pick:
        args.target = pick(cfg, commands, prompts)
    if args.agterm_profile:
        cfg["transports"]["mailbox"].update(
            factory="voice.agterm:AgtermMailbox", profile=str(args.agterm_profile))
        args.target = commands["agent"]
        cfg["sessions"] = {args.target: ["mailbox", "left"]}
    if args.mailbox or args.agterm:
        dest = ["mailbox", args.mailbox] if args.mailbox else ["agterm", args.agterm]
        args.target = commands["agent"]
        cfg["sessions"][args.target] = dest

    with ExitStack() as stack:
        plugins = cfg["plugins"]
        stt = load(plugins["stt"])(cfg["stt"])
        stack.callback(stt.close)
        if args.mode == "transcribe":
            if not args.arg:
                cli.error("Specify a WAV file")
            print(stt.file(args.arg))
            return
        output = sys.stdout if args.mode == "panel" else None
        if args.events:
            output = stack.enter_context(args.events.open("w", encoding="utf-8"))
        panel = load(plugins["panel"])(args.profile, output) if output else None

        def status(value):
            if panel:
                panel.emit("state", value=value)

        def send(route, text):
            status("waiting")
            try:
                answer = router.ask(route, text, cfg["timeout"])
                if answer is None:
                    print("[queued]", flush=True)
                    return prompts["queued"]
                return answer
            except (TimeoutError, subprocess.TimeoutExpired):
                return prompts["timeout"]
            except (OSError, ValueError, RuntimeError, subprocess.CalledProcessError) as exc:
                print(type(exc).__name__, file=sys.stderr)
                return prompts["error"]

        dialog = Dialog(cfg, args.target, send)
        if panel:
            panel.menu(dialog.routes, dialog.target)
        if args.mode == "panel":
            status("idle")
            if args.arg:
                panel.image(args.arg)
            return
        announcements = SessionSpeaker(args.agterm_profile, args.mailbox)
        notices = queue.Queue()
        def notify(sender, text):
            notices.put((sender, text))

        router = Router(cfg, notify)
        stack.callback(router.close)
        speaker = load(plugins["tts"])(cfg["tts"])
        stack.callback(speaker.close)
        listen = load(plugins["input"])
        if args.mode == "listen" and isinstance(listen, type):
            listen = listen(cfg)
            stack.callback(listen.close)

        def say(text):
            if args.mode == "listen":
                print("[speaking]", flush=True)
            status("speaking")
            print("◀", text, flush=True)
            if args.mode == "listen" or args.speak:
                speaker.speak(text)

        print("Session:", dialog.target, "·", dialog.routes[dialog.target][0], flush=True)
        try:
            while not dialog.closed:
                state = "paused" if dialog.paused else "confirm" if dialog.pending else "listening"
                status(state)
                if args.mode == "listen":
                    print(f"[{state}]", flush=True)
                if not notices.empty():
                    sender, note = notices.get()
                    if getattr(note, "cancelled", False):
                        continue
                    dialog.pending = None
                    announcements.announce(sender, note, say)
                    continue
                if args.mode == "text":
                    if sys.stdin.isatty() and not select.select([sys.stdin], [], [], .2)[0]:
                        continue
                    text = input()
                else:
                    pcm = listen(cfg, lambda: not notices.empty())
                    if pcm is None:
                        continue
                    text = recognize(stt, pcm)
                    if not text:
                        continue
                old = dialog.target
                result = dialog.hear(text)
                if args.mode == "listen" and not dialog.paused:
                    print(f"[recognized {len(text)} characters]", flush=True)
                if panel and old != dialog.target:
                    panel.menu(dialog.routes, dialog.target)
                if result:
                    say(result)
        finally:
            status("idle")


if __name__ == "__main__":
    try:
        main()
    except (KeyboardInterrupt, EOFError):
        pass
    except (OSError, ValueError, RuntimeError, subprocess.SubprocessError, ImportError) as exc:
        sys.exit(str(exc))
