#!/usr/bin/env python3
"""S7-D: synthetic HTTPS stand-in for RomRaiderServer (emulator update test only).

Implements just enough of device_enrollment_v1 and wire v1 for the app to register once, keep its
records un-ACKed ("hold" mode) and deliver them later ("ack" mode). It is not a contract test: the
strict wire checks are FakeAgentServer (core tests) and the isolated real Server tests.

Usage: fake_ingest_server.py <cert.pem> <key.pem> <state dir> [port]
  <state>/mode         "hold" = batches get 503, "ack" = batches are committed (read per request)
  <state>/display.json display delivery v1 (S12, optional): {"preset", "source", "ttl_s", "after_plan"};
                       offered under a new ID each time the file changes; <state>/display_reports = "hold" -> 503
  <state>/server.json  counters and IDs; tokens and codes are never written
"""
import http.server
import json
import os
import ssl
import sys
import threading
import time
import uuid

CERT, KEY, STATE = sys.argv[1:4]
PORT = int(sys.argv[4]) if len(sys.argv) > 4 else 8443
PREFIX = "/api/agent/v1"
CODE = "12345678"  # synthetic pairing code, single use
DEVICE, VEHICLE, TOKEN = str(uuid.uuid4()), str(uuid.uuid4()), "synthetic-" + uuid.uuid4().hex
lock = threading.Lock()
state = {"enrollments": 0, "bad_auth": 0, "held_batches": 0, "acked_records": [], "agent_versions": [],
         "display_id": None, "display_claims": 0, "display_reports": [], "display_held_reports": 0, "segments": [], "profiles": []}
acked = set()


def save():
    state["acked_records"] = sorted(acked)
    tmp = os.path.join(STATE, "server.json.tmp")
    with open(tmp, "w") as f:
        json.dump(state, f)
    os.replace(tmp, os.path.join(STATE, "server.json"))


display = {"key": None, "offer": None, "until": 0.0}


def stamp(t):
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(t))


def current_display():
    path = os.path.join(STATE, "display.json")
    if not os.path.exists(path):
        return None
    with open(path) as f:
        text = f.read()
    if text != display["key"]:
        spec, now = json.loads(text), time.time()
        state["display_id"] = str(uuid.uuid4())
        display.update(key=text, until=now + spec.get("ttl_s", 3600), offer={
            "display_request_id": state["display_id"], "device_id": DEVICE, "vehicle_id": VEHICLE,
            "source": spec.get("source", "custom"), "after_plan_revision_id": spec.get("after_plan"),
            "issued_at": stamp(now), "expires_at": stamp(now + spec.get("ttl_s", 3600)),
            "content_hash": uuid.uuid4().hex, "preset": spec["preset"]})
    settled = any(r["id"] == state["display_id"] and r["state"] != "held" for r in state["display_reports"])
    return None if settled or time.time() >= display["until"] else display["offer"]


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
        if self.path == PREFIX + "/display/claim":
            state["display_claims"] += 1
            offer = current_display()
            return self.reply(200, {"status": "offered" if offer else "none", "display": offer})
        if self.path.startswith(PREFIX + "/display/") and self.path.endswith("/reports"):
            hold = os.path.join(STATE, "display_reports")
            if os.path.exists(hold) and open(hold).read().strip() == "hold":
                state["display_held_reports"] += 1
                return self.error(503, "SYNTHETIC_HOLD", [("Retry-After", "2")])
            if not any(r["report_id"] == body["report_id"] for r in state["display_reports"]):
                state["display_reports"].append({"id": body["display_request_id"], "report_id": body["report_id"],
                                                 "state": body["state"], "reason": body["result_reason"],
                                                 "shown": "%s/%s" % (body["displayed_preset_id"], body["displayed_preset_version"])})
            return self.reply(200, {"status": "recorded"})
        if self.command == "PUT" and self.path.startswith(PREFIX + "/profile-revisions/"):
            if body["profile_revision_id"] not in state["profiles"]:
                state["profiles"].append(body["profile_revision_id"])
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
            for r in body["records"]:
                key = "%s/%s" % (r.get("run_id"), r.get("segment_id"))
                if key not in state["segments"]:
                    state["segments"].append(key)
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
