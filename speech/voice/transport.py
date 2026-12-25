"""Address agents without writing keystrokes to the foreground terminal."""
import json
from pathlib import Path
import shlex
import socket
import subprocess as sp
import sys
import tempfile


def reply(path, text):
    data = text.strip().encode()
    if not data or len(data) > 4096:
        raise ValueError("Expected a short reply (1–4096 bytes)")
    with socket.socket(socket.AF_UNIX) as client:
        client.settimeout(5)
        client.connect(path)
        client.sendall(data)


def receive(server, timeout):
    server.settimeout(timeout)
    with server.accept()[0] as client:
        client.settimeout(5)
        with client.makefile("rb") as stream:
            data = stream.read(4097)
        if not data.strip() or len(data) > 4096:
            raise ValueError("Invalid voice reply")
        return data.decode().strip()


class Base:
    def __init__(self, options, notify):
        self.options = options

    def close(self):
        pass


class Echo(Base):
    def ask(self, address, text, timeout):
        return text


class Command(Base):
    def ask(self, address, text, timeout):
        result = sp.run(address, input=text, capture_output=True, text=True, check=True, timeout=timeout)
        if not result.stdout.strip():
            raise ValueError("Empty agent response")
        return result.stdout.strip()


class Terminal(Base):
    """Write one line to a configured terminal bridge and receive its one-shot callback."""
    def ask(self, address, text, timeout):
        target, = address
        with tempfile.TemporaryDirectory(dir="/tmp", prefix="av-") as tmp, socket.socket(socket.AF_UNIX) as server:
            path = str(Path(tmp) / "reply")
            server.bind(path)
            server.listen(1)
            helper = Path(__file__).resolve().parent.parent / "talk.py"
            command = shlex.join([sys.executable, str(helper), "reply", path])
            prompt = (
                "Voice turn. Follow session permissions. Send a brief reply without secrets or code "
                "via stdin to this command using a quoted heredoc: " + command +
                " . Transcript (JSON): " + json.dumps(text, ensure_ascii=False))
            argv = [target if x == "{target}" else x for x in self.options["argv"]]
            sp.run(argv, input=prompt + "\n", text=True, check=True, timeout=10)
            return receive(server, timeout)
