import re
import time

from .language import COMMANDS, PROMPTS


def words(text):
    return " ".join(re.findall(r"\w+", text.casefold()))


class Dialog:
    def __init__(self, cfg, target, send):
        self.commands = COMMANDS | cfg.get("commands", {})
        self.prompts = PROMPTS | cfg.get("prompts", {})
        self.routes = {words(k): v for k, v in cfg["sessions"].items()}
        self.target = words(target)
        self.wakes = [words(cfg["wake"]), *map(words, cfg.get("wake_aliases", []))]
        if not all(self.wakes) or self.target not in self.routes or len(self.routes) != len(cfg["sessions"]):
            raise ValueError("Check wake word and session aliases")
        self.confirm = cfg.get("confirm", True)
        self.conversation = cfg.get("conversation", False)
        self.paused = False
        self.pending = None
        self.send = send
        self.closed = False

    def hear(self, text):
        cmd, prompt = self.commands, self.prompts
        key = words(text)
        wake = next((w for w in self.wakes if key == w or key.startswith(w + " ")), None)
        if not key:
            return None
        action = key[len(wake)+1:] if wake else key
        if self.paused:
            if action in cmd["resume"]:
                self.paused = False
                return prompt["resumed"]
            return None
        if self.pending:
            deadline, message = self.pending
            if time.monotonic() >= deadline:
                self.pending = None
            elif action in cmd["send"]:
                self.pending = None
                return self.send(self.routes[self.target], message)
            elif action in cmd["cancel"]:
                self.pending = None
                return prompt["cancelled"]
            elif not wake and not self.conversation:
                return None
        if not wake and not self.conversation:
            return None
        self.pending = None
        if action in cmd["pause"]:
            self.paused = True
            return prompt["paused"]
        if key == wake:
            return prompt["resumed"] if self.conversation else prompt["ready"].format(
                target=self.target, wake=self.wakes[0])
        if action in cmd["exit"]:
            self.closed = True
            return prompt["bye"]
        if action == cmd["list"]:
            return prompt["list"].format(names=", ".join(self.routes), target=self.target)
        prefix = cmd["select"] + " "
        if action.startswith(prefix):
            target = action[len(prefix):]
            if target not in self.routes and target in map(str, range(1, len(cmd["numbers"]) + 1)):
                target = cmd["numbers"][int(target)-1]
            if target not in self.routes:
                return prompt["unknown"]
            self.target = target
            return prompt["selected"].format(target=target)
        if action in cmd["cancel"]:
            return prompt["cancelled"]
        message = text.strip()
        if wake:
            matches = list(re.finditer(r"\w+", text))
            message = text[matches[len(wake.split())].start():].strip()
        if self.confirm:
            self.pending = (time.monotonic() + 30, message)
            return prompt["confirm"].format(target=self.target, message=message)
        return self.send(self.routes[self.target], message)
