"""Translate new successful airpods-mute watcher entries into explicit gate events."""
import os
from pathlib import Path
import re
import sys
import time


def event(line):
    if " press@" not in line or "airpods" not in line.casefold():
        return None
    match = re.search(r" muted (0->1|1->0) status=0$", line.rstrip())
    if match:
        return "down" if match[1] == "1->0" else "up"


def follow(path):
    while True:
        with path.open("rb") as log:
            log.seek(0, os.SEEK_END)
            while True:
                position = log.tell()
                line = log.readline()
                if line.endswith(b"\n"):
                    action = event(line.decode(errors="replace"))
                    if action:
                        print(action, flush=True)
                    continue
                log.seek(position)
                time.sleep(.025)
                if not os.path.samestat(path.stat(), os.fstat(log.fileno())) or path.stat().st_size < position:
                    print("cancel", flush=True)
                    break


if __name__ == "__main__":
    default = Path.home() / "Library/Logs/airpods-mute-watch.log"
    follow(Path(sys.argv[1]) if len(sys.argv) > 1 else default)
