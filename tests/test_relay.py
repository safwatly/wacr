"""Relay envelope tests. Synthetic token and contact only."""
import json
import os
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from pathlib import Path

TOKEN = "0123456789abcdef0123456789abcdef"
TOKEN_MSG = "WACR_RELAY_TOKEN must be set and at least 16 characters"
ROOT = Path(__file__).resolve().parents[1]
RELAY = str(ROOT / "relay.py")
SEND = {
    "v": 1,
    "id": "cmd-send-0001",
    "method": "POST",
    "path": "/send_to_contact",
    "query": {},
    "body": {"contact": "15550001111", "text": "hello"},
}
READ = {
    "v": 1,
    "id": "cmd-read-0001",
    "method": "GET",
    "path": "/scrape_chat_list",
    "query": {},
    "body": None,
}


def base_env():
    return {
        "PATH": os.environ.get("PATH", ""),
        "HOME": os.environ.get("HOME", ""),
        "LANG": os.environ.get("LANG", "C.UTF-8"),
        "PYTHONUNBUFFERED": "1",
    }


class TokenRequired(unittest.TestCase):
    def test_missing_or_short_token_exits_2(self):
        cases = [None, "short", "0123456789abcde"]
        for value in cases:
            env = base_env()
            if value is not None:
                env["WACR_RELAY_TOKEN"] = value
            proc = subprocess.run(
                [sys.executable, RELAY],
                env=env,
                capture_output=True,
                text=True,
                timeout=10,
            )
            self.assertEqual(proc.returncode, 2, proc.stderr)
            self.assertEqual(proc.stderr, TOKEN_MSG + "\n")
            self.assertEqual(proc.stdout, "")
            if value:
                self.assertNotIn(value, proc.stderr)
                self.assertNotIn(value, proc.stdout)


class RelayServer(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.state = os.path.join(self.tmp.name, "wacr-relay-state.json")
        self.proc = None
        self.port = None
        self.err = []
        self.drain = None
        self.hits = 0
        self.start()

    def tearDown(self):
        self.stop()

    def start(self, extra_env=None):
        self.err = []
        self.hits = 0
        err = self.err
        env = base_env()
        env["WACR_RELAY_TOKEN"] = TOKEN
        env["WACR_RELAY_STATE"] = self.state
        env["WACR_RELAY_PORT"] = "1"
        env["WACR_RELAY_BIND"] = "192.0.2.9"
        if extra_env:
            env.update(extra_env)
        self.proc = subprocess.Popen(
            [sys.executable, RELAY, "--port", "0", "--bind", "127.0.0.1", "--lease-s", "1"],
            env=env,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )
        proc = self.proc

        def drain():
            for line in proc.stderr:
                err.append(line)

        self.drain = threading.Thread(target=drain, daemon=True)
        self.drain.start()
        line = self._read_line(self.proc.stdout, 5)
        self.assertRegex(line.strip(), r"^wacr-relay listening 127\.0\.0\.1:\d+$")
        self.port = int(line.strip().rsplit(":", 1)[1])
        self.assertNotEqual(self.port, 1)

    def _read_line(self, pipe, timeout):
        box = {}

        def read():
            box["line"] = pipe.readline()

        thread = threading.Thread(target=read, daemon=True)
        thread.start()
        thread.join(timeout)
        if thread.is_alive():
            self.stop()
            self.fail("timed out waiting for relay stdout: " + "".join(self.err))
        return box.get("line") or ""

    def stop(self):
        proc = self.proc
        if proc is None:
            return
        if proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=5)
        drain = getattr(self, "drain", None)
        if drain is not None:
            drain.join(timeout=2)
        for pipe in (proc.stdout, proc.stderr, proc.stdin):
            if pipe is not None:
                pipe.close()

    def http(self, method, path, payload=None, token=TOKEN, timeout=5):
        self.hits += 1
        url = f"http://127.0.0.1:{self.port}{path}"
        headers = {}
        data = None
        if token is not None:
            headers["Authorization"] = f"Bearer {token}"
        if payload is not None:
            data = json.dumps(payload).encode("utf-8")
            headers["Content-Type"] = "application/json"
        req = urllib.request.Request(url, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                return resp.status, resp.read()
        except urllib.error.HTTPError as exc:
            return exc.code, exc.read()

    def test_unauthorized(self):
        wrong = "ffffffffffffffffffffffffffffffff"
        endpoints = [
            ("POST", "/v1/commands", {"v": 1}),
            ("GET", "/v1/commands/poll?wait=0", None),
            ("GET", "/v1/commands/cmd-none-0001?wait=0", None),
            ("POST", "/v1/commands/cmd-none-0001/result", {"v": 1}),
        ]
        for method, path, payload in endpoints:
            for label, kwargs in (
                ("missing", {"token": None}),
                ("wrong", {"token": wrong}),
            ):
                status, raw = self.http(method, path, payload, **kwargs)
                self.assertEqual(status, 401, (label, method, path, raw))
                self.assertEqual(json.loads(raw), {"v": 1, "ok": False, "error": "unauthorized"})
            joiner = "&" if "?" in path else "?"
            status, raw = self.http(method, path + joiner + "token=" + TOKEN, payload, token=TOKEN)
            self.assertEqual(status, 401, (method, path, raw))
            self.assertEqual(json.loads(raw), {"v": 1, "ok": False, "error": "unauthorized"})
            status, raw = self.http(method, path + joiner + "access_token=" + TOKEN, payload, token=TOKEN)
            self.assertEqual(status, 401, (method, path, raw))
            self.assertEqual(json.loads(raw), {"v": 1, "ok": False, "error": "unauthorized"})
        status, raw = self.http("POST", "/v1/commands", SEND)
        self.assertEqual(status, 202, raw)
        self.assertNotIn(TOKEN, self.logs())

    def logs(self):
        deadline = time.monotonic() + 2
        while time.monotonic() < deadline and len(self.err) < self.hits:
            time.sleep(0.01)
        return "".join(self.err)

    def write_clock(self, path, millis):
        tmp = path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as fh:
            fh.write(str(int(millis)))
            fh.flush()
            os.fsync(fh.fileno())
        os.replace(tmp, path)

    def assert_secret_free(self, *extra):
        logged = self.logs()
        self.assertNotIn(TOKEN, logged)
        for piece in extra:
            self.assertNotIn(piece, logged)

    def envelope(self, cid, text="hello", path="/send_to_contact", query=None, method="POST", body=None):
        if body is None and method == "POST":
            body = {"contact": "15550001111", "text": text}
        return {
            "v": 1,
            "id": cid,
            "method": method,
            "path": path,
            "query": {} if query is None else query,
            "body": body,
        }

    def test_duplicate_id_versus_id_reused(self):
        status, raw = self.http("POST", "/v1/commands", SEND)
        self.assertEqual(status, 202, raw)
        self.assertEqual(
            json.loads(raw),
            {"v": 1, "id": "cmd-send-0001", "state": "queued", "duplicate": False, "status": None, "body": None},
        )
        status, raw = self.http("POST", "/v1/commands", SEND)
        self.assertEqual(status, 200, raw)
        dup = json.loads(raw)
        self.assertTrue(dup["duplicate"])
        self.assertEqual(dup["state"], "queued")
        other = self.envelope("cmd-send-0001", text="nope")
        status, raw = self.http("POST", "/v1/commands", other)
        self.assertEqual(status, 409, raw)
        self.assertEqual(json.loads(raw), {"v": 1, "ok": False, "error": "id_reused"})
        stored_text = Path(self.state).read_text(encoding="utf-8")
        stored = json.loads(stored_text)
        self.assertEqual(len(stored), 1)
        self.assertEqual(stored[0]["body"]["text"], "hello")
        self.assertNotIn(TOKEN, stored_text)
        self.assert_secret_free("hello")

    def test_one_leased_command_at_a_time(self):
        status, raw = self.http("POST", "/v1/commands", SEND)
        self.assertEqual(status, 202, raw)
        status, raw = self.http("GET", "/v1/commands/poll?wait=0")
        self.assertEqual(status, 200, raw)
        cmd = json.loads(raw)["command"]
        self.assertEqual(cmd["id"], "cmd-send-0001")
        self.assertEqual(cmd["method"], "POST")
        self.assertEqual(cmd["path"], "/send_to_contact")
        self.assertEqual(cmd["attempt"], 1)
        self.assertEqual(cmd["lease_s"], 1)
        self.assertEqual(cmd["body"], {"contact": "15550001111", "text": "hello"})
        self.assertEqual(cmd["query"], {})
        status, raw = self.http("GET", "/v1/commands/poll?wait=0")
        self.assertEqual(status, 200, raw)
        self.assertIsNone(json.loads(raw)["command"])
        self.assert_secret_free("hello")

    def test_redelivery_after_lease_clock(self):
        clock = os.path.join(self.tmp.name, "clock-ms")
        start = 1_700_000_000_000
        self.write_clock(clock, start)
        self.stop()
        self.start(extra_env={"WACR_RELAY_CLOCK_FILE": clock})
        status, raw = self.http("POST", "/v1/commands", SEND)
        self.assertEqual(status, 202, raw)
        status, raw = self.http("GET", "/v1/commands/poll?wait=0")
        self.assertEqual(status, 200, raw)
        cmd = json.loads(raw)["command"]
        self.assertEqual(cmd["attempt"], 1)
        self.assertEqual(cmd["body"]["text"], "hello")
        self.assertEqual(cmd["lease_s"], 1)
        self.write_clock(clock, start + 1000)
        status, raw = self.http("GET", "/v1/commands/poll?wait=0")
        self.assertEqual(status, 200, raw)
        again = json.loads(raw)["command"]
        self.assertEqual(again["id"], "cmd-send-0001")
        self.assertEqual(again["attempt"], 2)
        self.assertEqual(again["body"]["text"], "hello")
        self.assertEqual(again["body"], {"contact": "15550001111", "text": "hello"})
        self.assert_secret_free("hello")

    def test_inflight_cap_rejects_21st_and_frees_done(self):
        def submit(i):
            payload = self.envelope(f"cmd-queue-{i:02d}", text="queued")
            return self.http("POST", "/v1/commands", payload)

        for i in range(1, 21):
            status, raw = submit(i)
            self.assertEqual(status, 202, (i, raw))
        status, raw = submit(21)
        self.assertEqual(status, 429, raw)
        self.assertEqual(json.loads(raw), {"v": 1, "ok": False, "error": "queue_full"})
        status, raw = self.http("GET", "/v1/commands/poll?wait=0")
        self.assertEqual(status, 200, raw)
        leased = json.loads(raw)["command"]
        self.assertIsNotNone(leased)
        done = {"v": 1, "id": leased["id"], "status": 200, "body": {"ok": True}}
        status, raw = self.http("POST", f"/v1/commands/{leased['id']}/result", done)
        self.assertEqual(status, 200, raw)
        status, raw = submit(22)
        self.assertEqual(status, 202, raw)
        self.assertEqual(json.loads(raw)["state"], "queued")
        self.assert_secret_free("queued")

    def test_content_length_over_max_raw_is_413(self):
        limit = 24 * 1024 * 1024
        sock = socket.create_connection(("127.0.0.1", self.port), timeout=2)
        sock.settimeout(2)
        self.hits += 1
        try:
            head = (
                "POST /v1/commands HTTP/1.1\r\n"
                f"Host: 127.0.0.1:{self.port}\r\n"
                f"Authorization: Bearer {TOKEN}\r\n"
                "Content-Type: application/json\r\n"
                f"Content-Length: {limit + 1}\r\n"
                "Connection: close\r\n"
                "\r\n"
            )
            sock.sendall(head.encode("ascii"))
            data = b""
            try:
                while b"\r\n\r\n" not in data:
                    part = sock.recv(4096)
                    if not part:
                        break
                    data += part
                    if len(data) > 65536:
                        break
                header, _, rest = data.partition(b"\r\n\r\n")
                marker = b"content-length:"
                need = 0
                for line in header.split(b"\r\n"):
                    if line.lower().startswith(marker):
                        need = int(line.split(b":", 1)[1].strip())
                while len(rest) < need:
                    part = sock.recv(4096)
                    if not part:
                        break
                    rest += part
            except TimeoutError:
                self.fail("timed out waiting for Content-Length rejection")
        finally:
            sock.close()
        status_line = header.split(b"\r\n", 1)[0]
        self.assertEqual(status_line.split(b" ")[1], b"413", data)
        self.assertEqual(json.loads(rest), {"v": 1, "ok": False, "error": "body_too_large"})
        self.assert_secret_free()

    def test_result_body_over_2mib_is_413(self):
        blob = "a" * (2 * 1024 * 1024)
        payload = {"v": 1, "id": "cmd-big-00001", "status": 200, "body": {"x": blob}}
        status, raw = self.http(
            "POST",
            "/v1/commands/cmd-big-00001/result",
            payload,
            timeout=15,
        )
        self.assertEqual(status, 413, raw[:200] if isinstance(raw, (bytes, bytearray)) else raw)
        self.assertEqual(json.loads(raw), {"v": 1, "ok": False, "error": "body_too_large"})
        self.assertNotIn(TOKEN, self.logs())

    def test_bad_path_and_bad_query(self):
        paths = ("/foo/../bar", "/foo//bar", "/foo bar", "/has.dot")
        for path in paths:
            status, raw = self.http("POST", "/v1/commands", self.envelope("cmd-bad-0001", path=path))
            self.assertEqual(status, 400, (path, raw))
            self.assertEqual(json.loads(raw)["error"], "bad_path")
        cases = (
            {"q": "bad\nvalue"},
            {"bad key": "x"},
            {f"k{i}": "v" for i in range(21)},
        )
        for query in cases:
            status, raw = self.http("POST", "/v1/commands", self.envelope("cmd-bad-0001", query=query))
            self.assertEqual(status, 400, (query if len(query) < 5 else len(query), raw))
            self.assertEqual(json.loads(raw)["error"], "bad_query")
        self.assert_secret_free("hello")

    def test_result_duplicate_and_conflict(self):
        status, raw = self.http("POST", "/v1/commands", SEND)
        self.assertEqual(status, 202, raw)
        first = {"v": 1, "id": "cmd-send-0001", "status": 200, "body": {"ok": True, "n": 1}}
        status, raw = self.http("POST", "/v1/commands/cmd-send-0001/result", first)
        self.assertEqual(status, 200, raw)
        done = json.loads(raw)
        self.assertEqual(done["state"], "done")
        self.assertFalse(done["duplicate"])
        self.assertEqual(done["status"], 200)
        self.assertEqual(done["body"], {"ok": True, "n": 1})
        status, raw = self.http("GET", "/v1/commands/cmd-send-0001?wait=0")
        self.assertEqual(status, 200, raw)
        self.assertEqual(json.loads(raw)["body"], {"ok": True, "n": 1})
        self.assertEqual(json.loads(raw)["state"], "done")
        reordered = {"v": 1, "id": "cmd-send-0001", "status": 200, "body": {"n": 1, "ok": True}}
        status, raw = self.http("POST", "/v1/commands/cmd-send-0001/result", reordered)
        self.assertEqual(status, 200, raw)
        again = json.loads(raw)
        self.assertTrue(again["duplicate"])
        self.assertEqual(again["body"], {"ok": True, "n": 1})
        other = {"v": 1, "id": "cmd-send-0001", "status": 200, "body": {"ok": False}}
        status, raw = self.http("POST", "/v1/commands/cmd-send-0001/result", other)
        self.assertEqual(status, 409, raw)
        conflict = json.loads(raw)
        self.assertEqual(conflict["error"], "result_conflict")
        self.assertEqual(conflict["state"], "done")
        self.assertEqual(conflict["status"], 200)
        self.assertEqual(conflict["body"], {"ok": True, "n": 1})
        status, raw = self.http("GET", "/v1/commands/cmd-send-0001?wait=0")
        self.assertEqual(json.loads(raw)["body"], {"ok": True, "n": 1})
        self.assertEqual(json.loads(raw)["status"], 200)

    def test_restart_keeps_queued_command(self):
        status, raw = self.http("POST", "/v1/commands", READ)
        self.assertEqual(status, 202, raw)
        text = Path(self.state).read_text(encoding="utf-8")
        self.assertNotIn(TOKEN, text)
        self.assertEqual(os.stat(self.state).st_mode & 0o777, 0o600)
        self.stop()
        self.start()
        status, raw = self.http("GET", "/v1/commands/cmd-read-0001?wait=0")
        self.assertEqual(status, 200, raw)
        body = json.loads(raw)
        self.assertEqual(body["id"], "cmd-read-0001")
        self.assertEqual(body["state"], "queued")
        self.assertFalse(body["duplicate"])
        self.assertIsNone(body["status"])
        self.assertIsNone(body["body"])

    def test_health_is_exact_and_open(self):
        status, raw = self.http("GET", "/health", token=None)
        self.assertEqual(status, 200)
        self.assertEqual(raw, b'{"v":1,"ok":true}')

    def test_corrupt_state_starts_empty(self):
        self.stop()
        Path(self.state).write_text("{not json", encoding="utf-8")
        self.start()
        self.assertTrue(os.path.isfile(self.state + ".bad"))
        self.assertFalse(os.path.isfile(self.state))
        status, raw = self.http("GET", "/health", token=None)
        self.assertEqual(status, 200)
        self.assertEqual(raw, b'{"v":1,"ok":true}')
        status, raw = self.http("GET", "/v1/commands/poll?wait=0")
        self.assertEqual(status, 200, raw)
        self.assertIsNone(json.loads(raw)["command"])


if __name__ == "__main__":
    unittest.main()
