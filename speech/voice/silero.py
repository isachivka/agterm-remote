"""Local speech command for Agterm Remote. No network or runtime downloads."""
from pathlib import Path
import fcntl
import json
import os
import re
import socket
import subprocess as sp
import sys
import tempfile
import time
import wave

BASE = Path.home() / ".config/agterm-voice/speech"
SETTINGS = json.loads((BASE / "silero.json").read_text())
ROOT = Path(SETTINGS["root"]).expanduser()
SOCK = str(BASE / "engine.sock")


def serve():
    import torch
    from num2words import num2words
    from transliterate import translit
    import textwrap
    torch.set_num_threads(4)
    model = torch.package.PackageImporter(str(ROOT / "model.pt")).load_pickle("tts_models", "model")
    dictionary = BASE / "pronunciation.json"
    names = json.loads(dictionary.read_text()) if dictionary.exists() else {}
    def render(text, path):
        text = re.sub(r"[a-zA-Z]+", lambda m: names.get(m[0].lower(), m[0]), text)
        text = translit(text, "ru")
        text = re.sub(r"\d{1,15}(?:[.,]\d{1,6})?", lambda m: num2words(m[0].replace(",", "."),lang="ru"), text)
        text = re.sub(r"[^\u0400-\u04ff.,!?;: —–-]+", " ", text)
        with torch.inference_mode(), wave.open(path, "wb") as output:
            output.setparams((1,2,48000,0,"NONE",""))
            for part in textwrap.wrap(text, width=380):
                if not re.search("[\u0400-\u04ff]", part, re.I):
                    continue
                samples = model.apply_tts(text=part, speaker=SETTINGS.get("speaker","eugene"), sample_rate=48000)
                output.writeframes((samples.clamp(-1,1)*32767).short().numpy().tobytes())
    with socket.socket(socket.AF_UNIX) as server:
        Path(SOCK).unlink(missing_ok=True)
        server.bind(SOCK)
        os.chmod(SOCK,0o600)
        server.listen(5)
        server.settimeout(600)
        try:
            while True:
                try:
                    conn,_=server.accept()
                except TimeoutError:
                    return
                with conn:
                    conn.settimeout(60)
                    try:
                        with conn.makefile("rb") as reader:
                            text=json.loads(reader.readline(65536))
                        with tempfile.NamedTemporaryFile(suffix=".wav") as clip:
                            render(text,clip.name)
                            conn.sendfile(clip)
                    except (OSError, ValueError, RuntimeError):
                        continue
        finally:
            Path(SOCK).unlink(missing_ok=True)


def connect():
    with (BASE/"start.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        worker=None
        for _ in range(200):
            conn=socket.socket(socket.AF_UNIX)
            conn.settimeout(60)
            try:
                conn.connect(SOCK)
                return conn
            except (FileNotFoundError, ConnectionRefusedError):
                conn.close()
                if worker is None:
                    worker=sp.Popen([ROOT/".venv/bin/python",__file__,"--serve"],cwd=BASE,
                        stdin=sp.DEVNULL,stdout=sp.DEVNULL,stderr=sp.DEVNULL,start_new_session=True)
                if worker.poll() is not None:
                    break
                time.sleep(.05)
        raise RuntimeError("Silero unavailable")


if __name__ == "__main__":
    if "--serve" in sys.argv:
        serve()
    else:
        text=sys.stdin.read().strip()
        text=re.sub(r"```.*?(?:```|$)|https?://\S+", " ", text, flags=re.S).strip()
        if not text:
            sys.exit()
        if not re.search(r"[\u0400-\u04ff]",text,re.I):
            args = ["/usr/bin/say", "-v", "Daniel"]
            if "--out" in sys.argv:
                args += ["-o", sys.argv[2], "--file-format=WAVE", "--data-format=LEI16@24000"]
            sys.exit(sp.run(args, input=text, text=True).returncode)
        try:
            with connect() as client:
                client.sendall((json.dumps(text,ensure_ascii=False)+"\n").encode())
                with client.makefile("rb") as stream:
                    data=stream.read()
            if not data.startswith(b"RIFF") or len(data)<=44:
                raise RuntimeError("No audio")
        except (RuntimeError,OSError):
            if "--out" in sys.argv:
                raise
            sys.exit(sp.run(["/usr/bin/say","-v","Milena"],input=text,text=True).returncode)
        if "--out" in sys.argv:
            Path(sys.argv[2]).write_bytes(data)
        else:
            with tempfile.NamedTemporaryFile(suffix=".wav") as clip:
                clip.write(data)
                clip.flush()
                sp.run(["/usr/bin/afplay",clip.name],check=True)
