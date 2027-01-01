#!/usr/bin/env bash
#
# Answer a real agterm review from the app on an emulator, and read what the waiting command got.
#
# Needs agterm 0.50.0 or later running on this Mac with Live sessions, and a booted emulator. It works in
# agterm sessions of its own, created in the background and closed at the end, and starts a bridge from
# this tree on loopback with a scratch state directory; the installed bridge is not touched.
#
# The app pairs through its own screens and answers two pages and three reviews from their rows:
#   - an HTML page with a form, opened without --js: its button sends the answer. The command waiting on the
#     Mac must print it;
#   - a page served on the Mac's own loopback: its button sends a POST, and the event that answers it comes after the
#     stream has been silent for longer than any reply may take. The server must have the press, and no cookie of ours;
#   - a Markdown file whose links work: drawn, then ended on the phone. agterm must have closed it;
#   - a document with a question: the second choice, the phone turned over, back to the Mac, again on the
#     phone, submitted. The command waiting on the Mac must have that choice, by the user;
#   - a diff over the left pane alone: a note left unsaved in its editor by going to the right pane, which is free, and
#     back. agterm must have the note, and the review open;
#   - a rendered HTML file over the whole session: a note, closed and kept open, opened again by its session, seen from
#     both panes, then ended. agterm must say so.
# The verdict is the instrumentation's own AND what agterm says about each.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
PORT="${PORT:-8460}"
STATE="${STATE:-/tmp/agtr-review}"
PACKAGE=dev.isachivka.agtermremote
TITLE="Phone review $$"
DIFF="Phone diff $$"
HTML="Phone page $$"
PAGE="Phone form $$"
NOTES="Phone notes $$"
ROW="Phone row $$"
LOCAL="Phone loopback $$"

(cd "$ROOT/bridge" && go build -o "$STATE.bridge" ./cmd/agterm-remote-bridge)
rm -rf "$STATE" && mkdir -p "$STATE" && chmod 700 "$STATE"

new_session() { agtermctl session new --no-select --name "${1:-review-end-to-end}" --cwd "$STATE"; }
SESSION="$(new_session)"
DIFF_SESSION="$(new_session)"
HTML_SESSION="$(new_session "$ROW")"
PAGE_SESSION="$(new_session)"
NOTES_SESSION="$(new_session)"
LOCAL_SESSION="$(new_session)"
BRIDGE=""
SERVER=""
. "$ROOT/scripts/lib/keep-keymap.sh"
keep_keymap "$STATE/keymap.before"

finish() {
    [ -z "$BRIDGE" ] || { kill "$BRIDGE" 2>/dev/null; wait "$BRIDGE" 2>/dev/null; } || true
    [ -z "$SERVER" ] || kill "$SERVER" 2>/dev/null || true
    restore_keymap
    for s in "$SESSION" "$DIFF_SESSION" "$HTML_SESSION" "$PAGE_SESSION" "$NOTES_SESSION" "$LOCAL_SESSION"; do agtermctl session close --target "$s" >/dev/null 2>&1 || true; done
}
trap finish EXIT

printf '# Where the cache lives\n\nThe cache keeps the last answers.\n\nIt is read on every start.\n' > "$STATE/plan.md"
cat > "$STATE/cards.json" <<'JSON'
[{"kind": "question", "lines": "3", "text": "Where should the cache live?",
  "options": [{"label": "sqlite", "description": "one more file to back up"}, {"label": "memory"}]}]
JSON
printf '<!doctype html><title>Page</title><h1>Rendered heading</h1><p>A paragraph.</p>\n' > "$STATE/page.html"
cat > "$STATE/$PAGE.html" <<EOF
<!doctype html><title>$PAGE</title><h1>A question</h1>
<form data-agterm="session.overlay.submit"><input name="value"> <button>Send</button></form>
EOF
printf '# Rendered notes\n\n[more](more.md)\n' > "$STATE/$NOTES.md"
python3 "$ROOT/scripts/lib/loopback-page.py" "$LOCAL" "$STATE/loopback.port" > "$STATE/loopback.log" 2>&1 &
SERVER=$!
mkdir "$STATE/repo"
(
    cd "$STATE/repo"
    git init -q .
    printf 'one\ntwo\nthree\n' > a.txt
    git add a.txt
    git -c user.name=test -c user.email=test@example.invalid commit -q --no-verify -m first
    printf 'one\ntwo and a half\nthree\n' > a.txt
)
agtermctl session split on --target "$DIFF_SESSION" >/dev/null
# The sessions' shells have to be up before a page can cover them.
sleep 3
agtermctl review open "$STATE/plan.md" --cards "$STATE/cards.json" --title "$TITLE" --target "$SESSION" --wait --json \
    > "$STATE/answer.json" 2> "$STATE/review.err" &
WAITING=$!
DIFF_ID="$(cd "$STATE/repo" && agtermctl review open --diff HEAD --title "$DIFF" --pane left --target "$DIFF_SESSION")"
agtermctl session overlay open --html "$STATE/$PAGE.html" --block --target "$PAGE_SESSION" > "$STATE/page.json" 2> "$STATE/page.err" &
PAGE_WAITING=$!
agtermctl session overlay open --markdown "$STATE/$NOTES.md" --navigation --target "$NOTES_SESSION" >/dev/null
agtermctl session overlay open --url "http://127.0.0.1:$(cat "$STATE/loopback.port")/" --js --target "$LOCAL_SESSION" >/dev/null
HTML_ID="$(agtermctl review open "$STATE/page.html" --render --title "$HTML" --target "$HTML_SESSION")"

"$STATE.bridge" --pages --listen "127.0.0.1:$PORT" --advertise "127.0.0.1:$PORT" --state-dir "$STATE" --log "$STATE/bridge.log" &
BRIDGE=$!
for _ in $(seq 1 50); do grep -q "ready" "$STATE/bridge.log" 2>/dev/null && break; sleep 0.1; done

cd "$ROOT"
./gradlew -q assembleDebug assembleDebugAndroidTest
"$ADB" install -r app/build/outputs/apk/debug/app-debug.apk >/dev/null
"$ADB" install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk >/dev/null
"$ADB" shell pm clear "$PACKAGE" >/dev/null
"$ADB" shell pm grant "$PACKAGE" android.permission.CAMERA
"$ADB" reverse "tcp:$PORT" "tcp:$PORT" >/dev/null

CODE="$(python3 - "$STATE/control.sock" "127.0.0.1:$PORT" <<'PY'
import json, socket, sys
s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM); s.settimeout(5); s.connect(sys.argv[1])
s.sendall(json.dumps({"verb": "pair-open", "ttl_seconds": 300, "advertise": sys.argv[2], "scheme": "tls"}).encode() + b"\n")
d = b""
while not d.endswith(b"\n"):
    d += s.recv(65536)
print(json.loads(d)["payload"])
PY
)"

OUT="$STATE/instrument.txt"
"$ADB" shell am instrument -w -r \
    -e class "$PACKAGE.pages.ReviewEndToEndTest" \
    -e pairingCode "$CODE" \
    -e review "'$TITLE'" -e diff "'$DIFF'" -e html "'$HTML'" -e page "'$PAGE'" -e notes "'$NOTES'" -e row "'$ROW'" -e local "'$LOCAL'" \
    "$PACKAGE.test/androidx.test.runner.AndroidJUnitRunner" > "$OUT" 2>&1 || true
"$ROOT/scripts/lib/instrumentation-verdict.sh" "$OUT" 1 reviewsAreNotedReturnedCancelledAndSubmitted

wait "$PAGE_WAITING" || { echo "the command that opened the page says it was not answered" >&2; cat "$STATE/page.json" "$STATE/page.err" >&2; exit 1; }
grep -q "from the phone" "$STATE/page.json" || { echo "the page's answer is not what the phone sent" >&2; cat "$STATE/page.json" >&2; exit 1; }
echo "the command that opened the page got the answer typed on the phone"
grep -q '^POST /press .*"from":"the phone"' "$STATE/loopback.log" || { echo "the loopback page's server did not get the press" >&2; cat "$STATE/loopback.log" >&2; exit 1; }
if grep -q "agterm-door" "$STATE/loopback.log"; then echo "the phone's own cookie reached the page's server" >&2; exit 1; fi
echo "the page on the Mac's loopback got the press from the phone, and no cookie of the app"
if agtermctl tree --json | grep -q "$NOTES.md"; then echo "the Markdown page closed on the phone is still open in agterm" >&2; exit 1; fi
echo "the Markdown page closed on the phone is closed in agterm"

wait "$WAITING" || { echo "the waiting command says the review was not submitted" >&2; exit 1; }
python3 - "$STATE/answer.json" <<'PY'
import json, sys
def find(o):
    if isinstance(o, dict):
        if "outcome" in o:
            return o
        o = list(o.values())
    for v in o if isinstance(o, list) else []:
        if (r := find(v)):
            return r
a = find(json.load(open(sys.argv[1])))
assert a and a["outcome"] == "submitted" and a["by"] == "user", a
assert a["replies"][0]["picks"] == ["memory"], a
print("the command on the Mac got the answer:", a["replies"][0]["picks"], "by", a["by"])
PY

agtermctl review show "$DIFF_ID" --json | grep -q "typed on the phone" ||
    { echo "the note typed over the diff did not reach agterm, or its review is over" >&2; exit 1; }
echo "agterm has the note typed over the diff, and its review is still open"
# It exits 2 for a cancelled review, so its words are what is read.
RESULT="$(agtermctl review result "$HTML_ID" --json 2>&1 || true)"
[[ "$RESULT" == *'"cancelled"'* ]] ||
    { echo "agterm does not say that the rendered page's review was cancelled" >&2; exit 1; }
echo "the review of the rendered page was cancelled"
