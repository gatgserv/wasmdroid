# SPDX-License-Identifier: Apache-2.0
"""The web worker has no database mount. Only the fixed db peer receives requests."""
import json
import socket
import select
import time
from http.server import BaseHTTPRequestHandler


class Page(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def send(self, code, body=b"", content_type="application/json"):
        self.send_response(code)
        self.send_header("Content-Type", content_type + "; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Content-Security-Policy", "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'")
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def query(self, payload):
        try:
            with socket.create_connection(("db", 9090), timeout=5) as conn:
                conn.sendall(payload + b"\n")
                with conn.makefile("rb") as stream:
                    answer = stream.readline(160000)
                if not answer.endswith(b"\n"):
                    return self.send(503)
        except OSError:
            return self.send(503)
        self.send(422 if answer == b"null\n" else 200, answer)

    def do_GET(self):
        if self.path == "/":
            self.send(200, PAGE.encode(), "text/html")
        elif self.path == "/tasks":
            self.query(b'{"op":"list"}')
        else:
            self.send(404)

    do_HEAD = do_GET

    def do_PUT(self):
        if self.path != "/tasks" or self.headers.get("X-WasmDroid-Task") != "1":
            return self.send(403)
        size = self.headers.get("Content-Length", "")
        if not size.isascii() or not size.isdecimal() or len(size) > 4 or not 0 < int(size) < 2048:
            return self.send(400)
        payload = self.rfile.read(int(size))
        if b"\n" in payload or len(payload) != int(size):
            return self.send(400)
        self.query(payload)


# A browser can open a speculative connection without sending a request.
# Wait for the first readable peer so an idle socket cannot block the page.
with socket.socket() as listener:
    listener.bind(("0.0.0.0", 8080))
    listener.listen(8)
    print("Task board ready", flush=True)
    pending = {}
    while True:
        ready, _, _ = select.select([listener, *pending], [], [], 1 if pending else None)
        for peer in ready:
            if peer is listener:
                conn, address = listener.accept()
                if len(pending) >= 8:
                    conn.close()
                else:
                    pending[conn] = (address, time.monotonic() + 5)
                continue
            address, _ = pending.pop(peer)
            with peer:
                try:
                    peer.settimeout(5)
                    Page(peer, address, None)
                except OSError:
                    continue
        for peer, (_, limit) in list(pending.items()):
            if time.monotonic() >= limit:
                del pending[peer]
                peer.close()
