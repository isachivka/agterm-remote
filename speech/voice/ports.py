"""Public plugin API v1. Only the composition root knows concrete implementations."""
from collections.abc import Callable, Sequence
from pathlib import Path
from typing import Protocol
import importlib

Notify = Callable[[str, str], None]


class Transport(Protocol):
    def ask(self, address: Sequence[str], text: str, timeout: float) -> str | None: ...
    def close(self) -> None: ...


class Input(Protocol):
    def __call__(self, cfg: dict, interrupted: Callable[[], bool]) -> bytes | None: ...


class Recognizer(Protocol):
    def file(self, path: Path) -> str: ...
    def close(self) -> None: ...


class Speaker(Protocol):
    def speak(self, text: str) -> None: ...
    def close(self) -> None: ...


class Display(Protocol):
    def menu(self, aliases: Sequence[str], selected: str) -> None: ...
    def emit(self, kind: str, **data) -> None: ...
    def image(self, source: Path) -> None: ...


def load(spec):
    module, name = spec.split(":", 1)
    return getattr(importlib.import_module(module), name)


class Router:
    def __init__(self, cfg, notify: Notify):
        self.instances: dict[str, Transport] = {}
        specs = cfg.get("transports", {})
        for kind, *address in cfg["sessions"].values():
            if kind in self.instances:
                continue
            if kind not in specs:
                self.close()
                raise ValueError("Missing transport plugin: " + kind)
            options = dict(specs[kind])
            options["addresses"] = [v[1:] for v in cfg["sessions"].values() if v[0] == kind]
            try:
                factory = load(options.pop("factory"))
                self.instances[kind] = factory(options, notify)
            except BaseException:
                self.close()
                raise

    def ask(self, route, text, timeout):
        kind, *address = route
        return self.instances[kind].ask(address, text, timeout)

    def close(self):
        for instance in self.instances.values():
            instance.close()
