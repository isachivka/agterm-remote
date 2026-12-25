"""English defaults. A local config can override any command or prompt."""

COMMANDS = {
    "default_target": "test",
    "agent": "agent",
    "numbers": ["one", "two", "three", "four", "five"],
    "send": ["send", "send it", "confirm"],
    "pause": ["pause"],
    "resume": ["resume"],
    "exit": ["exit", "shut down"],
    "list": "sessions",
    "select": "session",
    "cancel": ["cancel", "stop"],
}

PROMPTS = {
    "pick": "Enter up to five session numbers separated by spaces: ",
    "queued": "Queued.",
    "timeout": "No reply yet. Check the session before trying again.",
    "error": "Connection failed. Check the session.",
    "cancelled": "Cancelled.",
    "ready": "Current session is {target}. Say {wake} followed by a command.",
    "paused": "Paused.",
    "resumed": "Listening.",
    "bye": "Goodbye.",
    "list": "Available sessions are {names}. Current session is {target}.",
    "unknown": "Unknown session.",
    "selected": "Selected session {target}.",
    "confirm": "To {target}. {message} Say send or cancel.",
}
