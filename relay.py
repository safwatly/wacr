"""Outbound command relay. The phone dials in; commands are a method/path/query/body envelope."""
from __future__ import annotations

import argparse
import errno
import hashlib
import hmac
import json
import os
import re
import sys
import threading
import time
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

MAX_RAW = 24 * 1024 * 1024
MAX_RESULT = 2 * 1024 * 1024
RETAIN_MS = 24 * 60 * 60 * 1000
MAX_INFLIGHT = 20
TOKEN_MSG = "WACR_RELAY_TOKEN must be set and at least 16 characters"

ID_RE = re.compile(r"^[A-Za-z0-9_-]{8,80}$")
PATH_RE = re.compile(r"^/[A-Za-z0-9_/-]{1,200}$")
QKEY_RE = re.compile(r"^[A-Za-z0-9_-]{1,64}$")
WAIT_RE = re.compile(r"^-?\d{1,6}$")

LOG_LOCK = threading.Lock()
HEALTH = b'{"v":1,"ok":true}'

ERROR_STATUS = {
    "bad_json": 400,
    "bad_version": 400,
    "bad_id": 400,
    "bad_method": 400,
    "bad_path": 400,
    "bad_query": 400,
    "bad_body": 400,
    "body_too_large": 413,
    "bad_wait": 400,
    "queue_full": 429,
    "not_found": 404,
    "unauthorized": 401,
    "id_reused": 409,
}


def now_ms() -> int:
    """Lease clock. An optional WACR_RELAY_CLOCK_FILE holds integer epoch milliseconds.

    When that env var is unset, this is time.time. Production does not set it.
    """
    clock_file = os.environ.get("WACR_RELAY_CLOCK_FILE")
    if not clock_file:
        return int(time.time() * 1000)
    try:
        with open(clock_file, "r", encoding="utf-8") as fh:
            return int(fh.read().strip())
    except (OSError, ValueError):
        return int(time.time() * 1000)


def is_int(value) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def dumps(obj) -> str:
    return json.dumps(obj, ensure_ascii=False, separators=(",", ":"))


def canon(obj) -> str:
    return json.dumps(obj, sort_keys=True, separators=(",", ":"), ensure_ascii=False)


def spec_hash(method: str, path: str, query: dict, body) -> str:
    query_line = "&".join(f"{k}={query[k]}" for k in sorted(query))
    body_line = "" if body is None else canon(body)
    raw = f"{method}\n{path}\n{query_line}\n{body_line}"
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


def valid_path(path) -> bool:
    if not isinstance(path, str) or PATH_RE.fullmatch(path) is None:
        return False
    return ".." not in path and "//" not in path


def valid_query(query) -> bool:
    if not isinstance(query, dict) or len(query) > 20:
        return False
    for key, value in query.items():
        if not isinstance(key, str) or QKEY_RE.fullmatch(key) is None:
            return False
        if not isinstance(value, str) or len(value) > 200 or "\n" in value or "\r" in value:
            return False
    return True


def submit_error(data) -> str | None:
    if not isinstance(data, dict):
        return "bad_json"
    if "v" not in data or not is_int(data["v"]) or data["v"] != 1:
        return "bad_version"
    if "id" not in data or not isinstance(data["id"], str) or ID_RE.fullmatch(data["id"]) is None:
        return "bad_id"
    if data.get("method") not in ("GET", "POST"):
        return "bad_method"
    if not valid_path(data.get("path")):
        return "bad_path"
    if "query" not in data or not valid_query(data["query"]):
        return "bad_query"
    if "body" not in data:
        return "bad_body"
    body = data["body"]
    if data["method"] == "GET":
        if body is not None:
            return "bad_body"
    elif not isinstance(body, dict):
        return "bad_body"
    return None


def result_error(data, url_id: str) -> str | None:
    if not isinstance(data, dict):
        return "bad_json"
    if "v" not in data or not is_int(data["v"]) or data["v"] != 1:
        return "bad_version"
    if "id" not in data or not isinstance(data["id"], str) or data["id"] != url_id:
        return "bad_id"
    status = data.get("status")
    if not is_int(status) or status < 100 or status > 599:
        return "bad_body"
    body = data.get("body", None)
    if "body" not in data or not isinstance(body, dict):
        return "bad_body"
    if len(canon(body).encode("utf-8")) > MAX_RESULT:
        return "body_too_large"
    return None


def public_record(cmd: dict, duplicate: bool) -> dict:
    return {
        "v": 1,
        "id": cmd["id"],
        "state": cmd["state"],
        "duplicate": bool(duplicate),
        "status": cmd["status"],
        "body": cmd["result"],
    }


def poll_record(cmd: dict, lease_s: int) -> dict:
    return {
        "v": 1,
        "id": cmd["id"],
        "method": cmd["method"],
        "path": cmd["path"],
        "query": json.loads(canon(cmd["query"])),
        "body": None if cmd["body"] is None else json.loads(canon(cmd["body"])),
        "lease_s": lease_s,
        "attempt": cmd["attempt"],
    }


class CommandQueue:
    def __init__(self, path: str, lease_s: int):
        self.path = path
        self.lease_ms = lease_s * 1000
        self.commands: list[dict] = []
        self.load()

    def load(self) -> None:
        self.commands = []
        if not os.path.isfile(self.path):
            return
        try:
            with open(self.path, "r", encoding="utf-8") as fh:
                data = json.load(fh)
            if not isinstance(data, list):
                raise ValueError("root")
            parsed = [self._parse_entry(item) for item in data]
        except Exception:
            self._quarantine()
            self.commands = []
            return
        self.commands = parsed
        if self.drop_expired():
            self._write()

    def _quarantine(self) -> None:
        try:
            os.replace(self.path, self.path + ".bad")
        except OSError:
            pass

    def _parse_entry(self, item) -> dict:
        if not isinstance(item, dict):
            raise ValueError("entry")
        cid = item["id"]
        method = item["method"]
        path = item["path"]
        query = item["query"]
        if not isinstance(cid, str) or method not in ("GET", "POST") or not isinstance(path, str):
            raise ValueError("spec")
        if not isinstance(query, dict):
            raise ValueError("query")
        for key, value in query.items():
            if not isinstance(key, str) or not isinstance(value, str):
                raise ValueError("query")
        body = item["body"]
        if body is not None and not isinstance(body, dict):
            raise ValueError("body")
        state = item["state"]
        if state not in ("queued", "leased", "done"):
            raise ValueError("state")
        attempt = item["attempt"]
        created = item["created_ms"]
        if not is_int(attempt) or attempt < 0 or not is_int(created):
            raise ValueError("times")
        lease_until = item["lease_until_ms"] if item["lease_until_ms"] is not None else 0
        if not is_int(lease_until):
            raise ValueError("lease")
        done_ms = item["done_ms"]
        if done_ms is not None and not is_int(done_ms):
            raise ValueError("done")
        status = item["status"]
        if status is not None and not is_int(status):
            raise ValueError("status")
        result = item["result"]
        if result is not None and not isinstance(result, dict):
            raise ValueError("result")
        spec = item["spec_hash"]
        if not isinstance(spec, str):
            raise ValueError("hash")
        return {
            "id": cid,
            "method": method,
            "path": path,
            "query": dict(query),
            "body": body,
            "spec_hash": spec,
            "state": state,
            "attempt": attempt,
            "created_ms": created,
            "lease_until_ms": lease_until,
            "done_ms": done_ms,
            "status": status,
            "result": result,
        }

    def drop_expired(self) -> bool:
        now = now_ms()
        kept = []
        removed = False
        for cmd in self.commands:
            done_ms = cmd["done_ms"]
            if cmd["state"] == "done" and is_int(done_ms) and now - done_ms >= RETAIN_MS:
                removed = True
                continue
            kept.append(cmd)
        self.commands = kept
        return removed

    def persist(self) -> None:
        self.drop_expired()
        self._write()

    def _write(self) -> None:
        parent = os.path.dirname(self.path)
        if parent:
            os.makedirs(parent, exist_ok=True)
        payload = [
            {
                "id": c["id"],
                "method": c["method"],
                "path": c["path"],
                "query": c["query"],
                "body": c["body"],
                "spec_hash": c["spec_hash"],
                "state": c["state"],
                "attempt": c["attempt"],
                "created_ms": c["created_ms"],
                "lease_until_ms": c["lease_until_ms"],
                "done_ms": c["done_ms"],
                "status": c["status"],
                "result": c["result"],
            }
            for c in self.commands
        ]
        text = dumps(payload).encode("utf-8")
        tmp = self.path + ".tmp"
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        try:
            os.write(fd, text)
            os.fsync(fd)
        finally:
            os.close(fd)
        os.chmod(tmp, 0o600)
        os.replace(tmp, self.path)
        os.chmod(self.path, 0o600)

    def find(self, cid: str) -> dict | None:
        for cmd in self.commands:
            if cmd["id"] == cid:
                return cmd
        return None

    def inflight(self) -> int:
        return sum(1 for c in self.commands if c["state"] in ("queued", "leased"))

    def add(self, cmd: dict) -> None:
        self.commands.append(cmd)

    def take_for_poll(self) -> dict | None:
        now = now_ms()
        for cmd in self.commands:
            if cmd["state"] == "leased" and int(cmd["lease_until_ms"] or 0) > now:
                return None
        for cmd in self.commands:
            expired = cmd["state"] == "leased" and int(cmd["lease_until_ms"] or 0) <= now
            if cmd["state"] == "queued" or expired:
                cmd["state"] = "leased"
                cmd["attempt"] = int(cmd["attempt"]) + 1
                cmd["lease_until_ms"] = now + self.lease_ms
                return cmd
        return None

    def seconds_until_lease(self) -> float | None:
        now = now_ms()
        best = None
        for cmd in self.commands:
            if cmd["state"] != "leased":
                continue
            left_ms = int(cmd["lease_until_ms"] or 0) - now
            if left_ms > 0:
                left = left_ms / 1000.0
                best = left if best is None else min(best, left)
        return best

    def rollback(self, cid: str) -> None:
        for i, cmd in enumerate(self.commands):
            if cmd["id"] != cid:
                continue
            cmd["attempt"] = max(0, int(cmd["attempt"]) - 1)
            cmd["state"] = "queued"
            cmd["lease_until_ms"] = 0
            if i != 0:
                self.commands.insert(0, self.commands.pop(i))
            return

    def apply_result(self, cmd: dict, status: int, body: dict) -> str:
        if cmd["state"] == "done":
            if cmd["status"] == status and canon(cmd["result"]) == canon(body):
                return "duplicate"
            return "conflict"
        cmd["state"] = "done"
        cmd["status"] = status
        cmd["result"] = body
        cmd["done_ms"] = now_ms()
        cmd["lease_until_ms"] = 0
        return "stored"


class RelayHTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, addr, token: str, queue: CommandQueue, lease_s: int):
        self.token = token
        self.queue = queue
        self.lease_s = lease_s
        self.cond = threading.Condition()
        super().__init__(addr, RelayHandler)

    def handle_error(self, request, client_address):
        exc = sys.exc_info()[0]
        name = exc.__name__ if exc is not None else "Error"
        with LOG_LOCK:
            sys.stderr.write(f"relay handler {name}\n")
            sys.stderr.flush()


class RelayHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        return

    def handle(self):
        self.pending_lease_id = None
        try:
            super().handle()
        except ConnectionError:
            self._abort_pending_lease()
        except OSError as exc:
            if exc.errno in (errno.EPIPE, errno.ECONNRESET, errno.ECONNABORTED):
                self._abort_pending_lease()
            else:
                raise

    def _abort_pending_lease(self) -> None:
        cid = getattr(self, "pending_lease_id", None)
        if not cid:
            return
        self.pending_lease_id = None
        with self.server.cond:
            self.server.queue.rollback(cid)
            self.server.queue.persist()
            self.server.cond.notify_all()

    def do_GET(self):
        self._dispatch("GET")

    def do_POST(self):
        self._dispatch("POST")

    def _dispatch(self, method: str) -> None:
        self.pending_lease_id = None
        parsed = urllib.parse.urlsplit(self.path)
        path = parsed.path
        if method == "GET" and path == "/health":
            self._send(200, HEALTH, "-")
            return
        if not self._authorized():
            self._fail(401, "unauthorized", self._id_of(path))
            return
        if method == "POST" and path == "/v1/commands":
            self._submit()
            return
        if method == "GET" and path == "/v1/commands/poll":
            self._poll()
            return
        result_id = self._result_id(path)
        if method == "POST" and result_id is not None:
            self._result(result_id)
            return
        read_id = self._read_id(path)
        if method == "GET" and read_id is not None:
            self._read(read_id)
            return
        self._fail(404, "not_found", self._id_of(path))

    def _authorized(self) -> bool:
        token = self.server.token
        if len(token) < 16:
            return False
        parsed = urllib.parse.urlsplit(self.path)
        qs = urllib.parse.parse_qs(parsed.query, keep_blank_values=True)
        if "token" in qs or "access_token" in qs:
            return False
        header = self.headers.get("Authorization")
        prefix = "Bearer "
        if header is None or not header.startswith(prefix):
            return False
        given = header[len(prefix):].strip().encode("utf-8")
        return hmac.compare_digest(given, token.encode("utf-8"))

    def _id_of(self, path: str) -> str:
        parts = path.split("/")
        if len(parts) >= 4 and parts[1] == "v1" and parts[2] == "commands" and ID_RE.fullmatch(parts[3] or ""):
            return parts[3]
        return "-"

    def _result_id(self, path: str) -> str | None:
        prefix = "/v1/commands/"
        suffix = "/result"
        if not path.startswith(prefix) or not path.endswith(suffix):
            return None
        cid = path[len(prefix):-len(suffix)]
        if "/" in cid or ID_RE.fullmatch(cid) is None:
            return None
        return cid

    def _read_id(self, path: str) -> str | None:
        prefix = "/v1/commands/"
        if not path.startswith(prefix):
            return None
        cid = path[len(prefix):]
        if ID_RE.fullmatch(cid) is None:
            return None
        return cid

    def _parse_wait(self):
        parsed = urllib.parse.urlsplit(self.path)
        qs = urllib.parse.parse_qs(parsed.query, keep_blank_values=True)
        if "wait" not in qs:
            return 25
        vals = qs["wait"]
        if len(vals) != 1 or WAIT_RE.fullmatch(vals[0] or "") is None:
            return None
        n = int(vals[0])
        if n < 0:
            return 0
        if n > 25:
            return 25
        return n

    def _read_limited(self, limit: int):
        raw_len = self.headers.get("Content-Length")
        if raw_len is None:
            return b""
        try:
            n = int(raw_len)
        except ValueError:
            self._fail(400, "bad_json")
            return None
        if n < 0:
            self._fail(400, "bad_json")
            return None
        if n > limit:
            self.close_connection = True
            self._fail(413, "body_too_large")
            return None
        return self.rfile.read(n)

    def _json_body(self, limit: int):
        raw = self._read_limited(limit)
        if raw is None:
            return None
        try:
            text = raw.decode("utf-8")
            data = json.loads(text)
        except (UnicodeDecodeError, json.JSONDecodeError):
            self._fail(400, "bad_json")
            return None
        return data

    def _submit(self) -> None:
        data = self._json_body(MAX_RAW)
        if data is None:
            return
        err = submit_error(data)
        if err:
            self._fail(ERROR_STATUS[err], err, data.get("id") if isinstance(data, dict) else "-")
            return
        cid = data["id"]
        digest = spec_hash(data["method"], data["path"], data["query"], data["body"])
        with self.server.cond:
            queue = self.server.queue
            removed = queue.drop_expired()
            existing = queue.find(cid)
            if existing is not None:
                if existing["spec_hash"] == digest:
                    code, payload = 200, public_record(existing, True)
                else:
                    code, payload = 409, {"v": 1, "ok": False, "error": "id_reused"}
                if removed:
                    queue.persist()
            elif queue.inflight() >= MAX_INFLIGHT:
                code, payload = 429, {"v": 1, "ok": False, "error": "queue_full"}
                if removed:
                    queue.persist()
            else:
                cmd = {
                    "id": cid,
                    "method": data["method"],
                    "path": data["path"],
                    "query": data["query"],
                    "body": data["body"],
                    "spec_hash": digest,
                    "state": "queued",
                    "attempt": 0,
                    "created_ms": now_ms(),
                    "lease_until_ms": 0,
                    "done_ms": None,
                    "status": None,
                    "result": None,
                }
                queue.add(cmd)
                queue.persist()
                self.server.cond.notify_all()
                code, payload = 202, public_record(cmd, False)
        self._send_obj(code, payload, cid if isinstance(cid, str) else "-")

    def _poll(self) -> None:
        wait = self._parse_wait()
        if wait is None:
            self._fail(400, "bad_wait", "-")
            return
        taken = None
        payload = {"v": 1, "command": None}
        with self.server.cond:
            queue = self.server.queue
            deadline = time.monotonic() + wait
            while True:
                removed = queue.drop_expired()
                cmd = queue.take_for_poll()
                if cmd is not None:
                    queue.persist()
                    taken = cmd["id"]
                    self.pending_lease_id = taken
                    payload = {"v": 1, "command": poll_record(cmd, self.server.lease_s)}
                    break
                if removed:
                    queue._write()
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    break
                hint = queue.seconds_until_lease()
                timeout = remaining if hint is None else min(remaining, max(hint, 0.001))
                self.server.cond.wait(timeout)
        self._send_obj(200, payload, taken or "-")
        self.pending_lease_id = None

    def _result(self, cid: str) -> None:
        data = self._json_body(MAX_RAW)
        if data is None:
            return
        err = result_error(data, cid)
        if err:
            self._fail(ERROR_STATUS[err], err, cid)
            return
        with self.server.cond:
            queue = self.server.queue
            removed = queue.drop_expired()
            cmd = queue.find(cid)
            if cmd is None:
                code, payload = 404, {"v": 1, "ok": False, "error": "not_found"}
                if removed:
                    queue.persist()
            else:
                outcome = queue.apply_result(cmd, data["status"], data["body"])
                if outcome == "conflict":
                    code = 409
                    payload = {
                        "v": 1,
                        "ok": False,
                        "error": "result_conflict",
                        "state": "done",
                        "status": cmd["status"],
                        "body": cmd["result"],
                    }
                    if removed:
                        queue.persist()
                else:
                    queue.persist()
                    self.server.cond.notify_all()
                    code = 200
                    payload = public_record(cmd, outcome == "duplicate")
        self._send_obj(code, payload, cid)

    def _read(self, cid: str) -> None:
        wait = self._parse_wait()
        if wait is None:
            self._fail(400, "bad_wait", cid)
            return
        missing = False
        payload = None
        with self.server.cond:
            queue = self.server.queue
            deadline = time.monotonic() + wait
            while True:
                cmd = queue.find(cid)
                if cmd is None:
                    missing = True
                    break
                if cmd["state"] == "done":
                    payload = public_record(cmd, False)
                    break
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    payload = public_record(cmd, False)
                    break
                self.server.cond.wait(remaining)
        if missing:
            self._fail(404, "not_found", cid)
            return
        self._send_obj(200, payload, cid)

    def _fail(self, status: int, error: str, cmd_id: str = "-") -> None:
        self._send_obj(status, {"v": 1, "ok": False, "error": error}, cmd_id)

    def _send_obj(self, status: int, payload, cmd_id: str) -> None:
        self._send(status, dumps(payload).encode("utf-8"), cmd_id)

    def _send(self, status: int, data: bytes, cmd_id: str) -> None:
        path = urllib.parse.urlsplit(self.path).path
        token = getattr(self.server, "token", "")
        if token and token in path:
            path = path.replace(token, "-")
        if not isinstance(cmd_id, str) or (cmd_id != "-" and (ID_RE.fullmatch(cmd_id) is None or cmd_id == token)):
            cmd_id = "-"
        with LOG_LOCK:
            sys.stderr.write(f"{self.command} {path} {cmd_id} {status} {len(data)}\n")
            sys.stderr.flush()
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(data)
        self.wfile.flush()
        self.close_connection = True


def main(argv=None) -> int:
    token = os.environ.get("WACR_RELAY_TOKEN", "")
    if len(token) < 16:
        sys.stderr.write(TOKEN_MSG + "\n")
        return 2
    parser = argparse.ArgumentParser(prog="relay.py")
    parser.add_argument("--bind", default=None)
    parser.add_argument("--port", default=None)
    parser.add_argument("--lease-s", type=int, default=240)
    args = parser.parse_args(argv)
    if args.lease_s < 1 or args.lease_s > 600:
        sys.stderr.write("lease-s must be an integer from 1 to 600\n")
        return 2
    bind = args.bind if args.bind is not None else os.environ.get("WACR_RELAY_BIND", "127.0.0.1")
    port_s = args.port if args.port is not None else os.environ.get("WACR_RELAY_PORT", "8787")
    try:
        port = int(port_s)
    except ValueError:
        sys.stderr.write("bad port\n")
        return 2
    if port < 0 or port > 65535:
        sys.stderr.write("bad port\n")
        return 2
    state = os.environ.get("WACR_RELAY_STATE", "./wacr-relay-state.json")
    queue = CommandQueue(state, args.lease_s)
    server = RelayHTTPServer((bind, port), token, queue, args.lease_s)
    host, actual = server.server_address[:2]
    sys.stdout.write(f"wacr-relay listening {host}:{actual}\n")
    sys.stdout.flush()
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
