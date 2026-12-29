"""Fake Telegram API for testing the debug build on an emulator. Usage: mock_server.py CERT KEY LOGFILE

Token GOOD is accepted and BAD gets a 401. Creating LOGFILE.429 or LOGFILE.500 makes the server return that status.
"""
import json, os, ssl, sys, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs

cert, key, log = sys.argv[1:4]

class H(BaseHTTPRequestHandler):
    def reply(self, code, **body):
        data = json.dumps({"ok": code == 200, **body}).encode()
        self.send_response(code)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        self.reply(200, result=[{"update_id": 1, "message": {"text": "/start", "chat": {
            "id": 4242, "type": "private", "first_name": "Test", "last_name": "User"}}}])

    def do_POST(self):
        form = parse_qs(self.rfile.read(int(self.headers["Content-Length"])).decode())
        code = 401 if "botBAD" in self.path else next((c for c in (429, 500) if os.path.exists(f"{log}.{c}")), 200)
        with open(log, "a") as f:
            f.write(json.dumps({"t": time.strftime("%H:%M:%S"), "code": code, "path": self.path, "chat": form["chat_id"][0],
                                "text": form["text"][0]}, ensure_ascii=False) + "\n")
        if code == 429:
            self.reply(429, description="Too Many Requests", parameters={"retry_after": 5})
        else:
            self.reply(code, **({} if code == 200 else {"description": "mock error"}))

    def log_message(self, *a): pass

srv = ThreadingHTTPServer(("127.0.0.1", 8443), H)
ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
ctx.load_cert_chain(cert, key)
srv.socket = ctx.wrap_socket(srv.socket, server_side=True)
srv.serve_forever()
