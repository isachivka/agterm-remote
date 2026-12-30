# Leave the owner's agterm keymap as an end-to-end run found it. Sourced, not executed.
#
# Every bridge writes the owner's "Undo phone fit" command into agterm's keymap when it starts, naming its own
# binary and state directory. A scratch bridge is gone in a minute, and a dead path there leaves a squeezed
# pane with no way out. Only that block is put back, so an edit the owner made meanwhile stays.
#
#   keep_keymap <scratch file>   before the bridge starts
#   restore_keymap               after it has ended; does nothing when nothing was kept

keymap_path=""
keymap_before=""

keep_keymap() {
    command -v agtermctl >/dev/null || return 0
    local listed
    # No agterm answering means a bridge has no keymap to write to either.
    listed="$(agtermctl keymap list --json 2>/dev/null)" || return 0
    keymap_path="$(printf '%s' "$listed" | python3 -c 'import json, sys
def find(o):
    if isinstance(o, dict):
        if isinstance(o.get("path"), str): return o["path"]
        o = list(o.values())
    return next((r for v in o if (r := find(v))), "") if isinstance(o, list) else ""
print(find(json.load(sys.stdin)))')"
    [ -n "$keymap_path" ] || { echo "agterm did not name its keymap, so it could not be put back" >&2; return 1; }
    keymap_before="$1"
    if [ -f "$keymap_path" ]; then cp -p "$keymap_path" "$keymap_before"; fi
}

restore_keymap() {
    [ -n "$keymap_path" ] || return 0
    python3 - "$keymap_path" "$keymap_before" <<'PY' && agtermctl keymap reload >/dev/null && return 0
import os, re, sys
path, before = sys.argv[1:]
block = re.compile(r"# >>> agterm-remote >>>\n.*?# <<< agterm-remote <<<\n?", re.S)
if not os.path.exists(path):
    sys.exit()
now = open(path).read()
was = block.search(open(before).read()) if os.path.exists(before) else None
put = block.sub(lambda _: was.group(0) if was else "", now, count=1)
if put != now:
    # In place, so the file keeps its mode.
    open(path, "w").write(put)
PY
    echo "look at the agterm-remote block in $keymap_path: it may name a bridge that is gone" >&2
}
