"""A page on this Mac's loopback for review-end-to-end.sh: a button, a POST and a stream of events.

Usage: loopback-page.py TITLE PORT_FILE. Every request is printed with its cookies and body.
"""
import http.server
import pathlib
import sys
import threading
import time

TITLE, PORT_FILE = sys.argv[1], pathlib.Path(sys.argv[2])
# longer than the phone waits for an ordinary reply, and than flows is silent between two keep-alives
SILENCE = 26
PAGE = """<!doctype html><meta name="viewport" content="width=device-width"><title>%s</title><button>Press</button><p></p>
<script>
const say = document.querySelector('p')
const events = new EventSource('/events')
events.onerror = () => { say.textContent += ' broken' }
events.onmessage = e => { say.textContent += e.data }
document.querySelector('button').onclick = () => fetch('/press', {method: 'POST',
  headers: {'content-type': 'application/json'}, body: JSON.stringify({from: 'the phone'})})
</script>""" % TITLE
pressed = threading.Event()


class Page(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def note(self, body=""):
        print(self.command, self.path, "cookie:", self.headers.get("cookie"), body, flush=True)

    def answer(self, kind, body):
        self.send_response(200)
        self.send_header("Content-Type", kind)
        if body is not None:
            self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body or b"")

    def do_GET(self):
        self.note()
        if self.path != "/events":
            return self.answer("text/html", PAGE.encode())
        self.close_connection = True
        self.answer("text/event-stream", None)
        # the Mac's own view may hold a stream too: every one of them hears
        pressed.wait()
        time.sleep(SILENCE)
        self.wfile.write(b"data: heard\n\n")
        threading.Event().wait()

    def do_POST(self):
        self.note(self.rfile.read(int(self.headers["content-length"])).decode())
        pressed.set()
        self.answer("text/plain", b"ok")

    def log_message(self, *args):
        pass


server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Page)
server.daemon_threads = True
PORT_FILE.write_text(str(server.server_port))
server.serve_forever()
