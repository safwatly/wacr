"""Relay envelope tests. Synthetic token and contact only."""
import json
import os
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
        self.start()

    def tearDown(self):
        self.stop()

    def start(self):
        self.err = []
        err = self.err
        env = base_env()
        env["WACR_RELAY_TOKEN"] = TOKEN
        env["WACR_RELAY_STATE"] = self.state
        env["WACR_RELAY_PORT"] = "1"
        env["WACR_RELAY_BIND"] = "192.0.2.9"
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
        self.assertNotIn(TOKEN, "".join(self.err))

    def test_submit_poll_lease_and_duplicate(self):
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
        other = {
            "v": 1,
            "id": "cmd-send-0001",
            "method": "POST",
            "path": "/send_to_contact",
            "query": {},
            "body": {"contact": "15550001111", "text": "nope"},
        }
        status, raw = self.http("POST", "/v1/commands", other)
        self.assertEqual(status, 409, raw)
        self.assertEqual(json.loads(raw), {"v": 1, "ok": False, "error": "id_reused"})
        stored = json.loads(Path(self.state).read_text(encoding="utf-8"))
        self.assertEqual(len(stored), 1)
        self.assertEqual(stored[0]["body"]["text"], "hello")
        self.assertNotIn(TOKEN, Path(self.state).read_text(encoding="utf-8"))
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
        time.sleep(2.2)
        status, raw = self.http("GET", "/v1/commands/poll?wait=0")
        self.assertEqual(status, 200, raw)
        again = json.loads(raw)["command"]
        self.assertEqual(again["id"], "cmd-send-0001")
        self.assertEqual(again["attempt"], 2)
        self.assertEqual(again["body"]["text"], "hello")
        time.sleep(0.1)
        logged = "".join(self.err)
        self.assertNotIn(TOKEN, logged)
        self.assertNotIn("hello", logged)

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
