"""Agterm local Wyoming TTS command. Read UTF-8 stdin and play or write WAV."""
import argparse
import io
import json
from pathlib import Path
import re
import socket
import subprocess
import sys
import tempfile
import wave

BASE = Path.home() / ".config/agterm-voice/speech"
SILERO = Path(__file__).with_name("silero.py")


def render(text, port=19202):
    request = {"type": "synthesize", "data": {"text": text}}
    audio = bytearray()
    fmt = None
    with socket.create_connection(("127.0.0.1", port), timeout=1) as sock:
        sock.settimeout(18)
        sock.sendall((json.dumps(request, ensure_ascii=False) + "\n").encode())
        with sock.makefile("rb") as stream:
            for _ in range(4096):
                event = json.loads(stream.readline(65536))
                kind = event["type"]
                meta = event.get("data") or {}
                n = int(event.get("data_length") or 0)
                size = int(event.get("payload_length") or 0)
                if not 0 <= n <= 65536 or not 0 <= size <= (12 << 20) - len(audio) - 44:
                    raise ValueError("Invalid Wyoming packet size")
                if n:
                    meta.update(json.loads(stream.read(n)))
                raw = stream.read(size)
                if len(raw) != size:
                    raise ValueError("Truncated Wyoming packet")
                if kind in ("audio-start", "audio-chunk"):
                    current = (meta["channels"], meta["width"], meta["rate"])
                    if current != (1, 2, 22050):
                        raise ValueError("Unexpected Alisa audio format")
                    fmt = current
                    audio.extend(raw)
                elif kind == "audio-stop":
                    break
                elif kind == "error":
                    raise ValueError("Pulsar failed")
            else:
                raise ValueError("Too many packets")
    if not fmt or not audio or len(audio) % 2:
        raise ValueError("Empty or invalid Alisa response")
    buf = io.BytesIO()
    with wave.open(buf, "wb") as w:
        w.setparams((*fmt, 0, "NONE", ""))
        w.writeframes(audio)
    return buf.getvalue()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--out", type=Path)
    args = parser.parse_args()
    text = re.sub(r"```.*?```|https?://\S+", " ", sys.stdin.read(), flags=re.S).strip()
    if not text:
        return
    result = None
    if re.search(r"[\u0400-\u04ff]", text):
        try:
            dictionary = BASE / "pronunciation.json"
            names = json.loads(dictionary.read_text()) if dictionary.exists() else {}
            phrase = re.sub(r"[a-zA-Z]+", lambda m: names.get(m[0].lower(), m[0]), text)
            result = render(phrase)
        except (OSError, ValueError, TypeError, KeyError) as error:
            print("Alisa unavailable, using previous voice:", type(error).__name__, file=sys.stderr)
    if result is None:
        subprocess.run([sys.executable, SILERO, *sys.argv[1:]], input=text, text=True, check=True)
    elif args.out:
        args.out.write_bytes(result)
    else:
        with tempfile.NamedTemporaryFile(suffix=".wav") as tmp:
            tmp.write(result)
            tmp.flush()
            subprocess.run(["/usr/bin/afplay", tmp.name], check=True)


if __name__ == "__main__":
    main()
