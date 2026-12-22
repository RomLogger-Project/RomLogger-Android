#!/usr/bin/env python3
"""S7-D: synthetic HTTPS stand-in for RomRaiderServer (emulator update test only).

Implements just enough of device_enrollment_v1 and wire v1 for the app to register once, keep its
records un-ACKed ("hold" mode) and deliver them later ("ack" mode). It is not a contract test: the
strict wire checks are FakeAgentServer (core tests) and the isolated real Server tests.

Usage: fake_ingest_server.py <cert.pem> <key.pem> <state dir> [port]
  <state>/mode         "hold" = batches get 503, "ack" = batches are committed (read per request)
  <state>/server.json  counters and IDs; tokens and codes are never written
"""
import http.server
import json
import os
import ssl
import sys
import threading
import uuid

CERT, KEY, STATE = sys.argv[1:4]
PORT = int(sys.argv[4]) if len(sys.argv) > 4 else 8443
PREFIX = "/api/agent/v1"
CODE = "12345678"  # synthetic pairing code, single use
DEVICE, VEHICLE, TOKEN = str(uuid.uuid4()), str(uuid.uuid4()), "synthetic-" + uuid.uuid4().hex
lock = threading.Lock()
state = {"enrollments": 0, "bad_auth": 0, "held_batches": 0, "acked_records": [], "agent_versions": []}
acked = set()


def save():
    state["acked_records"] = sorted(acked)
    tmp = os.path.join(STATE, "server.json.tmp")
    with open(tmp, "w") as f:
        json.dump(state, f)
    os.replace(tmp, os.path.join(STATE, "server.json"))


def mode():
    with open(os.path.join(STATE, "mode")) as f:
        return f.read().strip()


class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        sys.stderr.write("%s %s\n" % (self.command, self.path))  # no headers, no bodies

    def reply(self, status, body, headers=()):
        data = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        for k, v in headers:
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(data)

    def error(self, status, code, headers=()):
        self.reply(status, {"request_id": str(uuid.uuid4()), "error": {
            "code": code, "message": "synthetic", "retryable": status >= 500, "details": {}}}, headers)

    def handle_request(self):
        body = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))) or b"{}")
        with lock:
            self.route(body)
            save()

    do_POST = do_PUT = handle_request

    def route(self, body):
        if self.path == PREFIX + "/enrollment/exchange":
            if body.get("code") != CODE or state["enrollments"]:
                return self.error(400, "ENROLLMENT_CODE_REJECTED")
            state["enrollments"] += 1
            return self.reply(201, {"device_id": DEVICE, "vehicle_id": VEHICLE,
                                    "vehicle_display_name": "SyntheticCar", "device_token": TOKEN})
        if self.headers.get("Authorization") != "Bearer " + TOKEN:
            state["bad_auth"] += 1
            return self.error(401, "UNAUTHORIZED")
        if body.get("device_id") != DEVICE or body.get("vehicle_id") != VEHICLE:
            return self.error(403, "DEVICE_SCOPE")
        if self.command == "PUT" and self.path.startswith(PREFIX + "/profile-revisions/"):
            return self.reply(201, {"status": "registered", "profile_revision_id": body["profile_revision_id"]})
        if self.path == PREFIX + "/status":
            if body.get("agent_version") not in state["agent_versions"]:
                state["agent_versions"].append(body.get("agent_version"))
            return self.reply(200, {"status": "recorded", "server_received_at": "2026-01-01T00:00:00Z"})
        if self.path == PREFIX + "/telemetry/batches":
            if mode() != "ack":
                state["held_batches"] += 1
                return self.error(503, "SYNTHETIC_HOLD", [("Retry-After", "5")])
            ids = [r["record_id"] for r in body["records"]]
            dup = sum(i in acked for i in ids)
            acked.update(ids)
            return self.reply(200, {"status": "committed", "batch_id": body["batch_id"], "record_count": len(ids),
                                    "inserted_count": len(ids) - dup, "duplicate_count": dup})
        return self.error(404, "NOT_FOUND")


save()
server = http.server.ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
context.load_cert_chain(CERT, KEY)
server.socket = context.wrap_socket(server.socket, server_side=True)
server.serve_forever()
