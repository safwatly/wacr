"""Queue, snooze, and webhook delivery. Synthetic chats only; no phone and no live webhook."""
import io
import json
import os
import shlex
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
from contextlib import redirect_stdout
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

os.environ.setdefault("WACR_ADB", "192.0.2.1:5555")
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import daemon  # noqa: E402
from wacr import notifications, webhook  # noqa: E402
from wacr.queue import (  # noqa: E402
    DEADLINE_S,
    apply_tick,
    load_queue,
    make_record,
    save_queue,
    unread_body,
)
from wacr.webhook import DeliveryResult  # noqa: E402

FX = Path(__file__).parent / "fixtures"
NOW = 1_700_000_000


def sample_chat(who="Alice Example", key="0|com.whatsapp|1|TAG=|10359", text="hello", unread=1, group=False):
    return {
        "key": key,
        "who": who,
        "group": group,
        "unread": unread,
        "preview": text,
        "last_time": 1700000000000,
        "messages": [{"sender": who, "text": text, "time": 1700000000000}],
    }


def empty_queue():
    return {"migrated_seen": True, "records": []}


class IdAndShade(unittest.TestCase):
    def test_same_who_group_and_messages_share_an_id(self):
        alice = notifications.parse((FX / "notification_sample.txt").read_text(encoding="utf-8"))[0]
        bare = {"who": alice["who"], "group": alice["group"], "messages": alice["messages"]}
        self.assertEqual(notifications.notification_id(alice), notifications.notification_id(bare))

    def test_different_message_list_changes_the_id(self):
        alice = notifications.parse((FX / "notification_sample.txt").read_text(encoding="utf-8"))[0]
        added = dict(alice)
        added["messages"] = list(alice["messages"]) + [
            {"sender": "Alice Example", "text": "and another", "time": 1700000006000}
        ]
        self.assertNotEqual(notifications.notification_id(added), notifications.notification_id(alice))

    def test_shade_key_and_unread_do_not_change_the_id(self):
        raw = (FX / "notification_sample.txt").read_text(encoding="utf-8")
        alice = notifications.parse(raw)[0]
        flapped = (
            raw.replace("id=1 tag=TAGAAAA=", "id=9 tag=TAGAAAA=", 1)
            .replace("key=0|com.whatsapp|1|TAGAAAA=", "key=0|com.whatsapp|9|TAGAAAA=")
            .replace("number=2", "number=9", 1)
        )
        changed = notifications.parse(flapped)[0]
        self.assertNotEqual(changed["key"], alice["key"])
        self.assertNotEqual(changed["unread"], alice["unread"])
        self.assertEqual(changed["who"], alice["who"])
        self.assertEqual(changed["group"], alice["group"])
        self.assertEqual(changed["messages"], alice["messages"])
        self.assertEqual(notifications.notification_id(changed), notifications.notification_id(alice))

    def test_pipe_key_reaches_the_device_shell_as_one_token(self):
        key = "0|com.whatsapp|9|Ada Lovelace|10359"
        seen = []

        def run(argv, **kwargs):
            seen.append(argv)
            return type("R", (), {"returncode": 0})()

        notifications.dismiss_shade(key, run=run)
        argv = seen[0]
        remote_args = argv[argv.index("shell") + 1 :]
        self.assertEqual(remote_args[1:], [])
        tokens = shlex.split(remote_args[0])
        self.assertIn(key, tokens)
        self.assertNotIn("|", tokens)

    def test_dismiss_shade_return_code_0_is_success(self):
        def run(argv, **kwargs):
            return type("R", (), {"returncode": 0})()

        self.assertTrue(notifications.dismiss_shade("0|com.whatsapp|1|x|1", run=run))

    def test_dismiss_shade_return_code_1_is_failure(self):
        def run(argv, **kwargs):
            return type("R", (), {"returncode": 1})()

        self.assertFalse(notifications.dismiss_shade("0|com.whatsapp|1|x|1", run=run))

    def test_dismiss_shade_timeout_or_oserror_is_failure(self):
        def run_timeout(argv, **kwargs):
            raise subprocess.TimeoutExpired(argv, 60)

        def run_oserror(argv, **kwargs):
            raise OSError("adb missing")

        for run in (run_timeout, run_oserror):
            with self.subTest(error=run.__name__):
                self.assertFalse(notifications.dismiss_shade("0|com.whatsapp|1|x|1", run=run))


class _Resp:
    def __init__(self, status):
        self.status = status

    def __enter__(self):
        return self

    def __exit__(self, *args):
        return False

    def read(self):
        return b""

    def close(self):
        return None


def _cfg():
    return {"webhook_url": "https://example.invalid/hook", "webhook_key": "synthetic-key"}


class _HookServer:
    """Local HTTP target. `respond(handler)` writes the status line."""

    def __init__(self):
        self.hits = []
        outer = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def do_POST(self):
                self._take()

            def do_GET(self):
                self._take()

            def _take(self):
                length = int(self.headers.get("Content-Length") or 0)
                if length:
                    self.rfile.read(length)
                outer.hits.append(
                    {
                        "path": self.path.split("?", 1)[0],
                        "delivery_id": self.headers.get("X-Wacr-Delivery-Id"),
                    }
                )
                outer.respond(self)

            def log_message(self, format, *args):
                return

        self._Handler = Handler
        self.respond = lambda handler: None
        self.server = None
        self.thread = None
        self.port = None

    def __enter__(self):
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), self._Handler)
        self.port = self.server.server_address[1]
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        deadline = time.time() + 2
        while time.time() < deadline:
            try:
                with socket.create_connection(("127.0.0.1", self.port), timeout=0.2):
                    return self
            except OSError:
                time.sleep(0.01)
        raise RuntimeError("local webhook did not start")

    def __exit__(self, *exc):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=5)
        return False


def _finish(handler, status, location=None):
    handler.send_response(status)
    if location:
        handler.send_header("Location", location)
    handler.send_header("Content-Length", "0")
    handler.send_header("Connection", "close")
    handler.end_headers()


def _tick_deny(chat, deny):
    calls = []
    queue = empty_queue()
    apply_tick(
        queue,
        [chat],
        NOW,
        save=lambda q: calls.append("save"),
        dismiss=lambda key: calls.append("dismiss"),
        deliver=lambda payload, delivery_id=None: calls.append("deliver") or DeliveryResult("acked", "HTTP 200"),
        deny=deny,
    )
    return queue, calls


class WebhookDelivery(unittest.TestCase):
    def test_delivery_id_header_only_when_given(self):
        seen = []

        def opener(req, timeout=8):
            seen.append(req)
            return _Resp(200)

        payload = unread_body({"who": "Ada", "preview": "hi", "unread": 2})
        result = webhook.deliver(_cfg(), payload, log=lambda *_: None, delivery_id="abc123", opener=opener)
        self.assertEqual(result.outcome, "acked")
        self.assertEqual(result.detail, "HTTP 200")
        req = seen[0]
        self.assertEqual(req.get_header("X-wacr-delivery-id"), "abc123")
        self.assertEqual(req.get_header("Content-type"), "application/json")
        self.assertEqual(req.get_header("Authorization"), "Bearer synthetic-key")
        self.assertEqual(req.get_header("X-automation-key"), "synthetic-key")
        self.assertEqual(req.get_header("User-agent"), "gate-wa-listen/1.0")
        self.assertEqual(json.loads(req.data.decode("utf-8")), payload)

        # wedge / post() passes no id, so the header is absent
        self.assertTrue(webhook.post(_cfg(), {"event": "wedge", "chats": [], "note": "x"}, log=lambda *_: None, opener=opener))
        self.assertIsNone(seen[1].get_header("X-wacr-delivery-id"))
        self.assertFalse(seen[1].has_header("X-wacr-delivery-id"))

        webhook.deliver(_cfg(), payload, log=lambda *_: None, opener=opener)
        self.assertIsNone(seen[2].get_header("X-wacr-delivery-id"))

    def test_status_and_transport_outcomes(self):
        def opener_status(status):
            def opener(req, timeout=8):
                if status >= 400 or 300 <= status < 400:
                    raise urllib.error.HTTPError(req.full_url, status, "nope", {}, None)
                return _Resp(status)

            return opener

        log = lambda *_: None  # noqa: E731
        self.assertEqual(webhook.deliver(_cfg(), {"event": "unread"}, log=log, opener=opener_status(200)).outcome, "acked")
        self.assertEqual(webhook.deliver(_cfg(), {"event": "unread"}, log=log, opener=opener_status(400)).outcome, "rejected")
        self.assertEqual(webhook.deliver(_cfg(), {"event": "unread"}, log=log, opener=opener_status(500)).detail, "HTTP 500")
        self.assertEqual(webhook.deliver(_cfg(), {"event": "unread"}, log=log, opener=opener_status(408)).outcome, "retry")
        self.assertEqual(webhook.deliver(_cfg(), {"event": "unread"}, log=log, opener=opener_status(429)).outcome, "retry")
        self.assertEqual(webhook.deliver(_cfg(), {"event": "unread"}, log=log, opener=opener_status(302)).outcome, "retry")

        def opener_url(req, timeout=8):
            raise urllib.error.URLError("connection refused")

        url_result = webhook.deliver(_cfg(), {"event": "unread"}, log=log, opener=opener_url)
        self.assertEqual(url_result.outcome, "retry")
        self.assertIn("connection refused", url_result.detail)

        def opener_timeout(req, timeout=8):
            raise TimeoutError("timed out")

        self.assertEqual(webhook.deliver(_cfg(), {"event": "unread"}, log=log, opener=opener_timeout).outcome, "retry")

        skipped = webhook.deliver({"webhook_url": "", "webhook_key": "k"}, {"event": "wedge"}, log=log)
        self.assertEqual(skipped.outcome, "skipped")

    def test_post_jsonl_only_for_retry_or_rejected(self):
        with tempfile.TemporaryDirectory() as td:
            failed = Path(td) / "failed_posts.jsonl"
            calls = {"n": 0}

            def opener(req, timeout=8):
                calls["n"] += 1
                if calls["n"] == 1:
                    return _Resp(204)
                raise urllib.error.HTTPError(req.full_url, 500, "nope", {}, None)

            self.assertTrue(webhook.post(_cfg(), {"event": "wedge", "chats": []}, failed, log=lambda *_: None, opener=opener))
            self.assertFalse(failed.exists())
            self.assertFalse(webhook.post(_cfg(), {"event": "wedge", "note": "down"}, failed, log=lambda *_: None, opener=opener))
            lines = failed.read_text(encoding="utf-8").splitlines()
            self.assertEqual(lines, [json.dumps({"event": "wedge", "note": "down"}, ensure_ascii=False)])
            self.assertFalse(webhook.post({"webhook_url": "", "webhook_key": ""}, {"event": "wedge"}, failed, log=lambda *_: None))
            self.assertEqual(len(failed.read_text(encoding="utf-8").splitlines()), 1)


class ApplyTick(unittest.TestCase):
    def test_hook_order_and_save_failure_blocks_side_effects(self):
        chat = sample_chat()
        calls = []

        def save(queue):
            calls.append("save")

        def dismiss(key):
            calls.append("dismiss")
            return True

        def deliver(payload, delivery_id=None):
            calls.append("deliver")
            self.assertEqual(payload["chats"][0]["muted"], False)
            self.assertEqual(payload["event"], "unread")
            return DeliveryResult("acked", "HTTP 200")

        queue = empty_queue()
        apply_tick(queue, [chat], NOW, save=save, dismiss=dismiss, deliver=deliver)
        self.assertEqual(calls[:3], ["save", "dismiss", "deliver"])
        self.assertEqual(queue["records"][0]["dismiss"], "pending")
        self.assertEqual(queue["records"][0]["delivery"], "acked")
        self.assertEqual(len(queue["records"]), 1)

        blocked = []

        def save_raises(queue):
            blocked.append("save")
            raise RuntimeError("disk")

        def dismiss_blocked(key):
            blocked.append("dismiss")
            return True

        def deliver_blocked(payload, delivery_id=None):
            blocked.append("deliver")
            return DeliveryResult("acked", "HTTP 200")

        fresh = empty_queue()
        with self.assertRaises(RuntimeError):
            apply_tick(fresh, [chat], NOW, save=save_raises, dismiss=dismiss_blocked, deliver=deliver_blocked)
        self.assertEqual(blocked, ["save"])
        self.assertEqual(fresh["records"], [])

    def test_empty_shade_marks_done_and_return_snoozes_without_repost(self):
        chat = sample_chat()
        calls = []

        def dismiss(key):
            calls.append(("dismiss", key))
            return True

        def deliver(payload, delivery_id=None):
            calls.append(("deliver", delivery_id))
            return DeliveryResult("acked", "HTTP 200")

        queue = empty_queue()
        apply_tick(queue, [chat], NOW, save=lambda q: None, dismiss=dismiss, deliver=deliver)
        rec = queue["records"][0]
        self.assertEqual(rec["dismiss"], "pending")
        self.assertEqual([c[0] for c in calls], ["dismiss", "deliver"])

        calls.clear()
        apply_tick(queue, [], NOW + 1, save=lambda q: calls.append("save"), dismiss=dismiss, deliver=deliver)
        self.assertEqual(calls, ["save"])
        self.assertEqual(rec["dismiss"], "done")
        self.assertEqual(rec["delivery"], "acked")

        calls.clear()
        back = dict(chat)
        back["key"] = "0|com.whatsapp|9|TAG=|10359"
        back["unread"] = 9
        apply_tick(queue, [back], NOW + 2, save=lambda q: calls.append("save"), dismiss=dismiss, deliver=deliver)
        self.assertEqual([c for c in calls if c == "save" or (isinstance(c, tuple) and c[0] == "dismiss")], ["save", ("dismiss", back["key"])])
        self.assertFalse(any(isinstance(c, tuple) and c[0] == "deliver" for c in calls))
        self.assertEqual(len(queue["records"]), 1)
        self.assertEqual(queue["records"][0]["id"], rec["id"])
        self.assertEqual(queue["records"][0]["shade_key"], back["key"])
        self.assertEqual(queue["records"][0]["unread"], 1)  # frozen from the first copy
        self.assertEqual(queue["records"][0]["dismiss"], "pending")

    def test_dismiss_error_or_key_still_present_does_not_repost(self):
        chat = sample_chat()

        def run(dismiss_fn):
            calls = []
            snoozes = []

            def dismiss(key):
                snoozes.append(key)
                return dismiss_fn(key)

            def deliver(payload, delivery_id=None):
                calls.append(delivery_id)
                return DeliveryResult("acked", "HTTP 200")

            queue = empty_queue()
            apply_tick(queue, [chat], NOW, save=lambda q: None, dismiss=dismiss, deliver=deliver)
            self.assertEqual(len(queue["records"]), 1)
            self.assertEqual(queue["records"][0]["delivery"], "acked")
            self.assertEqual(queue["records"][0]["dismiss"], "pending")
            self.assertEqual(calls, [queue["records"][0]["id"]])
            self.assertEqual(snoozes, [chat["key"]])
            calls.clear()
            apply_tick(queue, [chat], NOW + 1, save=lambda q: None, dismiss=dismiss, deliver=deliver)
            self.assertEqual(calls, [])
            self.assertEqual(snoozes, [chat["key"], chat["key"]])
            self.assertEqual(len(queue["records"]), 1)
            self.assertEqual(queue["records"][0]["delivery"], "acked")

        def raises(key):
            raise RuntimeError("snooze failed")

        run(raises)
        run(lambda key: False)

    def test_reload_does_not_deliver_twice(self):
        chat = sample_chat()
        with tempfile.TemporaryDirectory() as td:
            path = Path(td) / "watcher-queue.json"
            delivered = []

            def deliver(payload, delivery_id=None):
                delivered.append(delivery_id)
                return DeliveryResult("acked", "HTTP 200")

            queue = empty_queue()
            apply_tick(queue, [chat], NOW, save=lambda q: save_queue(path, q), dismiss=lambda key: True, deliver=deliver)
            self.assertEqual(len(delivered), 1)
            text = path.read_text(encoding="utf-8")
            self.assertTrue(text.endswith("\n"))

            again = load_queue(path)
            self.assertIsNot(again, queue)
            apply_tick(again, [chat], NOW + 5, save=lambda q: save_queue(path, q), dismiss=lambda key: True, deliver=deliver)
            self.assertEqual(len(delivered), 1)
            self.assertEqual(again["records"][0]["delivery"], "acked")
            self.assertEqual(again["records"][0]["id"], delivered[0])

    def test_ack_save_failure_keeps_memory_pending(self):
        chat = sample_chat()
        rec = make_record(chat, NOW)
        rec["attempts"] = 3
        rec["last_error"] = "HTTP 500"
        queue = {"migrated_seen": True, "records": [rec]}
        ids = []

        def save_boom(q):
            raise RuntimeError("disk")

        def deliver(payload, delivery_id=None):
            ids.append(delivery_id)
            return DeliveryResult("acked", "HTTP 200")

        with self.assertRaises(RuntimeError):
            apply_tick(queue, None, NOW + 5, save=save_boom, dismiss=lambda key: True, deliver=deliver)
        self.assertEqual(rec["delivery"], "pending")
        self.assertEqual(rec["attempts"], 3)
        self.assertEqual(rec["last_error"], "HTTP 500")
        self.assertIsNone(rec["acked_at"])
        self.assertIsNone(rec["last_attempt_at"])
        self.assertEqual(rec["dismiss"], "pending")

        def save_ok(q):
            return None

        apply_tick(queue, None, NOW + 6, save=save_ok, dismiss=lambda key: (_ for _ in ()).throw(AssertionError("dismiss")), deliver=deliver)
        self.assertEqual(ids, [rec["id"], rec["id"]])
        self.assertEqual(rec["delivery"], "acked")
        self.assertEqual(rec["attempts"], 4)
        self.assertIsNone(rec["last_error"])

    def test_deadline_gives_up_without_a_second_record(self):
        chat = sample_chat()
        rec = make_record(chat, NOW)
        queue = {"migrated_seen": True, "records": [rec]}
        posts = []
        snoozes = []

        def deliver(payload, delivery_id=None):
            posts.append(delivery_id)
            return DeliveryResult("acked", "HTTP 200")

        apply_tick(
            queue,
            [chat],
            NOW + DEADLINE_S,
            save=lambda q: None,
            dismiss=lambda key: snoozes.append(key) or True,
            deliver=deliver,
        )
        self.assertEqual(posts, [])
        self.assertEqual(snoozes, [chat["key"]])
        self.assertEqual(len(queue["records"]), 1)
        self.assertEqual(rec["delivery"], "given_up")
        self.assertEqual(rec["given_up_at"], NOW + DEADLINE_S)
        self.assertEqual(rec["received_at"], NOW)

        snoozes.clear()
        apply_tick(queue, [chat], NOW + DEADLINE_S + 10, save=lambda q: None, dismiss=lambda key: snoozes.append(key) or True, deliver=deliver)
        self.assertEqual(posts, [])
        self.assertEqual(len(queue["records"]), 1)
        self.assertEqual(rec["delivery"], "given_up")
        self.assertEqual(rec["given_up_at"], NOW + DEADLINE_S)

        earlier = make_record(chat, NOW)
        q2 = {"migrated_seen": True, "records": [earlier]}
        apply_tick(q2, None, NOW + DEADLINE_S - 1, save=lambda q: None, dismiss=lambda key: None, deliver=deliver)
        self.assertEqual(posts, [earlier["id"]])
        self.assertEqual(earlier["delivery"], "acked")

    def test_missing_shade_sample_still_delivers(self):
        chat = sample_chat()
        rec = make_record(chat, NOW)
        queue = {"migrated_seen": True, "records": [rec]}
        calls = []
        apply_tick(
            queue,
            None,
            NOW + 10,
            save=lambda q: calls.append("save"),
            dismiss=lambda key: calls.append("dismiss"),
            deliver=lambda payload, delivery_id=None: calls.append(("deliver", delivery_id)) or DeliveryResult("acked", "HTTP 200"),
        )
        self.assertEqual(calls[0][0], "deliver")
        self.assertNotIn("dismiss", calls)
        self.assertEqual(rec["dismiss"], "pending")
        self.assertEqual(rec["delivery"], "acked")

    def test_opener_outcomes_stick(self):
        chat = sample_chat()

        def run_clean(status):
            calls = []

            def opener(req, timeout=8):
                calls.append(req.get_header("X-wacr-delivery-id"))
                if status >= 400:
                    raise urllib.error.HTTPError(req.full_url, status, "nope", {}, None)
                return _Resp(status)

            def deliver(payload, delivery_id=None):
                return webhook.deliver(_cfg(), payload, log=lambda *_: None, delivery_id=delivery_id, opener=opener)

            queue = empty_queue()
            apply_tick(queue, [chat], NOW, save=lambda q: None, dismiss=lambda key: False, deliver=deliver)
            rec = queue["records"][0]
            self.assertEqual(len(queue["records"]), 1)
            apply_tick(queue, [chat], NOW + 1, save=lambda q: None, dismiss=lambda key: False, deliver=deliver)
            self.assertEqual(len(queue["records"]), 1)
            return rec, calls

        acked, ids = run_clean(200)
        self.assertEqual(acked["delivery"], "acked")
        self.assertEqual(acked["acked_at"], NOW)
        self.assertIsNone(acked["last_error"])
        self.assertEqual(ids, [acked["id"]])

        rejected, ids = run_clean(400)
        self.assertEqual(rejected["delivery"], "rejected")
        self.assertEqual(rejected["last_error"], "HTTP 400")
        self.assertEqual(rejected["attempts"], 1)
        self.assertEqual(ids, [rejected["id"]])

        pending, ids = run_clean(500)
        self.assertEqual(pending["delivery"], "pending")
        self.assertEqual(pending["last_error"], "HTTP 500")
        self.assertEqual(pending["attempts"], 2)
        self.assertEqual(ids, [pending["id"], pending["id"]])

    def test_only_400_413_and_422_stop_the_copy(self):
        rejected = {400, 413, 422}

        def run(status):
            calls = []

            def opener(req, timeout=8, status=status):
                calls.append(status)
                raise urllib.error.HTTPError(req.full_url, status, "nope", {}, None)

            def deliver(payload, delivery_id=None):
                return webhook.deliver(
                    _cfg(), payload, log=lambda *_: None, delivery_id=delivery_id, opener=opener
                )

            queue = empty_queue()
            chat = sample_chat()
            apply_tick(queue, [chat], NOW, save=lambda q: None, dismiss=lambda key: False, deliver=deliver)
            apply_tick(queue, [chat], NOW + 1, save=lambda q: None, dismiss=lambda key: False, deliver=deliver)
            return queue["records"][0], calls

        for status in (400, 401, 403, 404, 410, 413, 422, 409):
            with self.subTest(status=status):
                rec, calls = run(status)
                if status in rejected:
                    self.assertEqual(calls, [status])
                    self.assertEqual(rec["delivery"], "rejected")
                else:
                    self.assertEqual(calls, [status, status])
                    self.assertEqual(rec["delivery"], "pending")

    def test_redirect_is_not_followed_and_row_stays_pending(self):
        with _HookServer() as server:

            def respond(handler):
                if handler.path.split("?", 1)[0] != "/hook":
                    _finish(handler, 200)
                    return
                host, port = handler.server.server_address
                _finish(handler, 302, location=f"http://{host}:{port}/target")

            server.respond = respond
            cfg = {"webhook_url": f"http://127.0.0.1:{server.port}/hook", "webhook_key": "synthetic-key"}
            queue = empty_queue()

            def deliver(payload, delivery_id=None):
                return webhook.deliver(cfg, payload, log=lambda *_: None, delivery_id=delivery_id)

            apply_tick(queue, [sample_chat()], NOW, save=lambda q: None, dismiss=lambda key: False, deliver=deliver)
            paths = [hit["path"] for hit in server.hits]
            self.assertEqual(paths, ["/hook"])
            self.assertNotIn("/target", paths)
            self.assertEqual(queue["records"][0]["delivery"], "pending")

    def test_crash_after_http_200_redelivers_the_same_id_once(self):
        with _HookServer() as server:
            server.respond = lambda handler: _finish(handler, 200)
            cfg = {"webhook_url": f"http://127.0.0.1:{server.port}/hook", "webhook_key": "synthetic-key"}
            chat = sample_chat()
            queue = empty_queue()
            first_ack = {"crash": True}

            def save(q):
                if first_ack["crash"] and any(r.get("delivery") == "acked" for r in q["records"]):
                    first_ack["crash"] = False
                    raise RuntimeError("died before ack")

            def deliver(payload, delivery_id=None):
                return webhook.deliver(cfg, payload, log=lambda *_: None, delivery_id=delivery_id)

            with self.assertRaises(RuntimeError):
                apply_tick(queue, [chat], NOW, save=save, dismiss=lambda key: True, deliver=deliver)
            self.assertEqual(queue["records"][0]["delivery"], "pending")
            self.assertEqual(len(server.hits), 1)
            first_id = server.hits[0]["delivery_id"]

            apply_tick(queue, [chat], NOW + 1, save=save, dismiss=lambda key: True, deliver=deliver)
            self.assertEqual([hit["delivery_id"] for hit in server.hits], [first_id, first_id])
            self.assertEqual(first_id, queue["records"][0]["id"])
            self.assertEqual(queue["records"][0]["delivery"], "acked")

            apply_tick(queue, [chat], NOW + 2, save=save, dismiss=lambda key: True, deliver=deliver)
            self.assertEqual(len(server.hits), 2)

    def test_substring_deny_does_not_mute(self):
        queue, _calls = _tick_deny(sample_chat(who="Some Noisy Group"), {"noisy"})
        self.assertEqual([r["who"] for r in queue["records"]], ["Some Noisy Group"])

    def test_exact_title_is_not_stored_or_snoozed(self):
        queue, calls = _tick_deny(sample_chat(who="Some Noisy Group"), {"some noisy group"})
        self.assertEqual(queue["records"], [])
        self.assertNotIn("dismiss", calls)
        self.assertNotIn("deliver", calls)

    def test_title_contained_in_the_deny_entry_is_not_muted(self):
        for who, deny in (("Some Noisy Group", {"group"}), ("group", {"some noisy group"})):
            with self.subTest(who=who):
                queue, _calls = _tick_deny(sample_chat(who=who), deny)
                self.assertEqual([r["who"] for r in queue["records"]], [who])

    def test_empty_who_is_not_muted(self):
        queue, _calls = _tick_deny(sample_chat(who=""), {"noisy"})
        self.assertEqual(len(queue["records"]), 1)
        self.assertEqual(queue["records"][0]["who"], "")

    def test_empty_deny_entry_does_not_mute(self):
        queue, _calls = _tick_deny(sample_chat(who="Some Noisy Group"), {""})
        self.assertEqual([r["who"] for r in queue["records"]], ["Some Noisy Group"])

    def test_exact_shade_key_mutes_even_when_the_title_does_not(self):
        key = "0|com.whatsapp|1|TAG=|10359"
        queue, calls = _tick_deny(sample_chat(who="Alice Example", key=key), {key.lower()})
        self.assertEqual(queue["records"], [])
        self.assertNotIn("dismiss", calls)
        self.assertNotIn("deliver", calls)

    def test_seed_writes_skip_and_calls_neither_hook(self):
        chat = sample_chat()
        pending = make_record(sample_chat(who="Bea", key="0|bea", text="older"), NOW - 10)
        queue = {"migrated_seen": True, "records": [pending]}
        calls = []
        apply_tick(
            queue,
            [chat, sample_chat(who="Bea", key="0|bea", text="older")],
            NOW,
            save=lambda q: calls.append("save"),
            dismiss=lambda key: calls.append("dismiss"),
            deliver=lambda payload, delivery_id=None: calls.append("deliver") or DeliveryResult("acked", "HTTP 200"),
            seed=True,
        )
        self.assertEqual(calls, ["save"])
        self.assertEqual(len(queue["records"]), 2)
        seeded = next(r for r in queue["records"] if r["who"] == "Alice Example")
        self.assertEqual(seeded["delivery"], "seeded")
        self.assertEqual(seeded["dismiss"], "skip")
        self.assertEqual(pending["delivery"], "pending")

    def test_skipped_delivery_does_not_count_an_attempt(self):
        chat = sample_chat()
        queue = empty_queue()
        apply_tick(
            queue,
            [chat],
            NOW,
            save=lambda q: None,
            dismiss=lambda key: True,
            deliver=lambda payload, delivery_id=None: DeliveryResult("skipped", "missing"),
        )
        rec = queue["records"][0]
        self.assertEqual(rec["delivery"], "pending")
        self.assertEqual(rec["attempts"], 0)
        self.assertIsNone(rec["last_attempt_at"])

    def test_save_before_the_next_deliver(self):
        first = make_record(sample_chat(who="Zed", text="z"), 10)
        second = make_record(sample_chat(who="Amy", text="a"), 10)
        third = make_record(sample_chat(who="Mid", text="m"), 20)
        first["id"] = "z"
        second["id"] = "a"
        third["id"] = "m"
        queue = {"migrated_seen": True, "records": [first, second, third]}
        snapshots = []
        order = []

        def save(q):
            snapshots.append([(r["id"], r["delivery"]) for r in q["records"]])

        def deliver(payload, delivery_id=None):
            order.append(delivery_id)
            return DeliveryResult("acked", "HTTP 200")

        apply_tick(queue, None, 30, save=save, dismiss=lambda key: None, deliver=deliver)
        self.assertEqual(order, ["a", "z", "m"])
        self.assertEqual(snapshots[0], [("z", "pending"), ("a", "acked"), ("m", "pending")])
        self.assertEqual(snapshots[1], [("z", "acked"), ("a", "acked"), ("m", "pending")])
        self.assertEqual(snapshots[2], [("z", "acked"), ("a", "acked"), ("m", "acked")])

    def test_duplicate_id_on_disk_first_wins(self):
        chat = sample_chat()
        first = make_record(chat, NOW)
        first["delivery"] = "acked"
        first["acked_at"] = NOW
        second = make_record(chat, NOW + 1)
        second["delivery"] = "pending"
        queue = {"migrated_seen": True, "records": [first, second]}
        calls = []
        apply_tick(
            queue,
            [chat],
            NOW + 2,
            save=lambda q: None,
            dismiss=lambda key: calls.append("dismiss"),
            deliver=lambda payload, delivery_id=None: calls.append("deliver") or DeliveryResult("acked", "HTTP 200"),
        )
        self.assertNotIn("deliver", calls)
        self.assertEqual(len(queue["records"]), 2)
        self.assertEqual(first["delivery"], "acked")
        self.assertEqual(second["delivery"], "pending")

    def test_missing_queue_file_is_empty(self):
        with tempfile.TemporaryDirectory() as td:
            missing = Path(td) / "watcher-queue.json"
            self.assertEqual(load_queue(missing), {"migrated_seen": False, "records": []})
            self.assertFalse(missing.exists())

    def test_invalid_json_is_not_overwritten(self):
        with tempfile.TemporaryDirectory() as td:
            bad = Path(td) / "bad.json"
            bad.write_text("{", encoding="utf-8")
            with self.assertRaises(json.JSONDecodeError):
                load_queue(bad)
            self.assertEqual(bad.read_text(encoding="utf-8"), "{")

    def test_missing_records_list_is_not_overwritten(self):
        with tempfile.TemporaryDirectory() as td:
            bad = Path(td) / "bad.json"
            bad.write_text("{}", encoding="utf-8")
            with self.assertRaises(ValueError):
                load_queue(bad)
            self.assertEqual(bad.read_text(encoding="utf-8"), "{}")

    def test_save_and_load_round_trip_a_record(self):
        with tempfile.TemporaryDirectory() as td:
            path = Path(td) / "watcher-queue.json"
            queue = {"migrated_seen": True, "records": [make_record(sample_chat(), NOW)]}
            save_queue(path, queue)
            loaded = load_queue(path)
            self.assertEqual(loaded, queue)
            self.assertIsNot(loaded, queue)

    def test_terminal_rows_older_than_7_days_are_pruned(self):
        keep = 7 * 86400
        now = NOW
        old = now - keep
        acked_chat = sample_chat(who="Acked", text="a", key="0|acked")
        acked = make_record(acked_chat, old)
        acked["delivery"] = "acked"
        acked["acked_at"] = old
        rejected = make_record(sample_chat(who="Rejected", text="r", key="0|rej"), old)
        rejected["delivery"] = "rejected"
        given = make_record(sample_chat(who="Given", text="g", key="0|giv"), old)
        given["delivery"] = "given_up"
        given["given_up_at"] = old
        young = make_record(sample_chat(who="Young", text="y", key="0|young"), old + 1)
        young["delivery"] = "acked"
        young["acked_at"] = old + 1
        pending = make_record(sample_chat(who="Pending", text="p", key="0|pend"), old)
        seeded = make_record(
            sample_chat(who="Seeded", text="s", key="0|seed"),
            old,
            dismiss="skip",
            delivery="seeded",
        )
        queue = {"migrated_seen": True, "records": [acked, rejected, given, young, pending, seeded]}
        posts = []

        def deliver(payload, delivery_id=None):
            posts.append(delivery_id)
            if delivery_id == pending["id"]:
                return DeliveryResult("retry", "HTTP 503")
            return DeliveryResult("acked", "HTTP 200")

        # Give-up is 24h. Hold it off so this tick only shows the 7-day prune.
        apply_tick(
            queue,
            [acked_chat],
            now,
            save=lambda q: None,
            dismiss=lambda key: True,
            deliver=deliver,
            deadline_s=keep + 10,
        )
        by_id = {r["id"]: r for r in queue["records"]}
        self.assertNotIn(rejected["id"], by_id)
        self.assertNotIn(given["id"], by_id)
        fresh = by_id[acked["id"]]
        self.assertEqual(fresh["received_at"], now)
        self.assertEqual(fresh["delivery"], "acked")
        self.assertEqual(posts.count(acked["id"]), 1)
        self.assertEqual(by_id[young["id"]]["received_at"], old + 1)
        self.assertEqual(by_id[young["id"]]["delivery"], "acked")
        self.assertEqual(by_id[pending["id"]]["delivery"], "pending")
        self.assertEqual(by_id[pending["id"]]["received_at"], old)
        self.assertEqual(by_id[seeded["id"]]["delivery"], "seeded")
        self.assertEqual(by_id[seeded["id"]]["received_at"], old)


class SeenHandoff(unittest.TestCase):
    def test_matching_seen_is_seeded_and_new_chat_posts(self):
        from wacr.queue import migrate_seen

        old = sample_chat(who="Alice Example", key="0|old", text="already")
        new = sample_chat(who="Bob Example", key="0|new", text="fresh")
        fp = f"{old['who']}|{old.get('unread', 0)}|{old.get('preview', '')[:80]}|{old.get('last_time', 0)}"
        state = {"seen": {old["key"]: fp, "0|stale": "nope|1|x|0"}}
        queue = {"migrated_seen": False, "records": []}
        migrate_seen(queue, state, [old, new], NOW, deny=set())
        self.assertTrue(queue["migrated_seen"])
        self.assertNotIn("seen", state)
        self.assertEqual(len(queue["records"]), 1)
        self.assertEqual(queue["records"][0]["delivery"], "seeded")
        self.assertEqual(queue["records"][0]["dismiss"], "skip")
        self.assertEqual(queue["records"][0]["id"], notifications.notification_id(old))

        calls = []
        apply_tick(
            queue,
            [old, new],
            NOW,
            save=lambda q: calls.append("save"),
            dismiss=lambda key: calls.append(("dismiss", key)),
            deliver=lambda payload, delivery_id=None: calls.append(("deliver", payload["chats"][0]["who"]))
            or DeliveryResult("acked", "HTTP 200"),
        )
        self.assertEqual([c for c in calls if isinstance(c, tuple) and c[0] == "deliver"], [("deliver", "Bob Example")])
        self.assertEqual([c for c in calls if isinstance(c, tuple) and c[0] == "dismiss"], [("dismiss", new["key"])])
        self.assertEqual(len(queue["records"]), 2)

        # Once the flag is set, a leftover seen map does not suppress a new copy.
        later = {"migrated_seen": True, "records": []}
        leftover = {"seen": {new["key"]: fp}}
        migrate_seen(later, leftover, [new], NOW, deny=set())
        self.assertEqual(later["records"], [])
        self.assertIn("seen", leftover)


class DaemonWiring(unittest.TestCase):
    def setUp(self):
        self._td = tempfile.TemporaryDirectory()
        td = Path(self._td.name)
        self._old = {
            "STATE_DIR": daemon.STATE_DIR,
            "LOG_DIR": daemon.LOG_DIR,
            "STATE": daemon.STATE,
            "QUEUE": daemon.QUEUE,
            "LOCK": daemon.LOCK,
            "LOG": daemon.LOG,
            "FAILED": daemon.FAILED,
        }
        daemon.STATE_DIR = td
        daemon.LOG_DIR = td
        daemon.STATE = td / "watcher-state.json"
        daemon.QUEUE = td / "watcher-queue.json"
        daemon.LOCK = td / "watcher.lock"
        daemon.LOG = td / "watcher.log"
        daemon.FAILED = td / "failed_posts.jsonl"
        self._read = daemon.notifications.read_chats
        self._dismiss = daemon.notifications.dismiss_shade
        self._post = daemon.webhook.post
        self._deliver = daemon.webhook.deliver
        self._busy = daemon.hub_busy

    def tearDown(self):
        daemon.notifications.read_chats = self._read
        daemon.notifications.dismiss_shade = self._dismiss
        daemon.webhook.post = self._post
        daemon.webhook.deliver = self._deliver
        daemon.hub_busy = self._busy
        for key, value in self._old.items():
            setattr(daemon, key, value)
        self._td.cleanup()

    def test_migration_through_tick(self):
        old = sample_chat(who="Alice Example", key="0|old", text="already")
        new = sample_chat(who="Bob Example", key="0|new", text="fresh")
        fp = f"{old['who']}|{old.get('unread', 0)}|{old.get('preview', '')[:80]}|{old.get('last_time', 0)}"
        state = {"seen": {old["key"]: fp}}
        posted = []
        snoozed = []
        daemon.hub_busy = lambda: False
        daemon.notifications.read_chats = lambda: [old, new]
        daemon.notifications.dismiss_shade = lambda key: snoozed.append(key) or True

        def deliver(cfg, payload, log=print, *, delivery_id=None, opener=None, timeout=8):
            posted.append((delivery_id, payload["chats"][0]["who"]))
            return DeliveryResult("acked", "HTTP 200")

        daemon.webhook.deliver = deliver
        daemon.webhook.post = lambda *a, **k: (_ for _ in ()).throw(AssertionError("wedge post"))
        state = daemon.tick(state, False, False)
        self.assertNotIn("seen", state)
        saved_state = json.loads(daemon.STATE.read_text(encoding="utf-8"))
        self.assertNotIn("seen", saved_state)
        queue = load_queue(daemon.QUEUE)
        self.assertTrue(queue["migrated_seen"])
        by_who = {r["who"]: r for r in queue["records"]}
        self.assertEqual(by_who["Alice Example"]["delivery"], "seeded")
        self.assertEqual(by_who["Alice Example"]["dismiss"], "skip")
        self.assertEqual(by_who["Bob Example"]["delivery"], "acked")
        self.assertEqual(posted, [(by_who["Bob Example"]["id"], "Bob Example")])
        self.assertEqual(snoozed, [new["key"]])

        posted.clear()
        snoozed.clear()
        daemon.tick(state, False, False)
        self.assertEqual(posted, [])
        # The key is still on the shade, so the unfinished hide snoozes again.
        self.assertEqual(snoozed, [new["key"]])
        self.assertEqual(len(load_queue(daemon.QUEUE)["records"]), 2)

    def test_dry_run_prints_and_does_not_touch_the_phone_or_the_queue(self):
        chat = sample_chat()
        daemon.hub_busy = lambda: False
        daemon.notifications.read_chats = lambda: [chat]

        def boom(*args, **kwargs):
            raise AssertionError("real phone or webhook used")

        daemon.notifications.dismiss_shade = boom
        daemon.webhook.deliver = boom
        daemon.webhook.post = boom
        state = {"seen": {chat["key"]: "keep-me"}}
        buf = io.StringIO()
        with redirect_stdout(buf):
            out_state = daemon.tick(state, True, False)
        self.assertEqual(out_state["seen"], state["seen"])
        self.assertFalse(daemon.QUEUE.exists())
        lines = [json.loads(line) for line in buf.getvalue().splitlines() if line.strip()]
        self.assertEqual(lines[0], {"would_dismiss": chat["key"]})
        self.assertEqual(lines[1]["would_post"]["event"], "unread")
        self.assertEqual(lines[1]["would_post"]["chats"][0]["who"], chat["who"])
        self.assertEqual(lines[1]["would_post"]["chats"][0]["muted"], False)

    def test_seed_persists_skip_without_snooze_or_post(self):
        chat = sample_chat()
        daemon.hub_busy = lambda: False
        daemon.notifications.read_chats = lambda: [chat]
        daemon.notifications.dismiss_shade = lambda key: (_ for _ in ()).throw(AssertionError("snoozed"))
        daemon.webhook.deliver = lambda *a, **k: (_ for _ in ()).throw(AssertionError("posted"))
        daemon.webhook.post = lambda *a, **k: (_ for _ in ()).throw(AssertionError("wedged"))
        daemon.tick({"seen": {}}, False, True)
        queue = load_queue(daemon.QUEUE)
        self.assertTrue(queue["migrated_seen"])
        self.assertEqual(len(queue["records"]), 1)
        self.assertEqual(queue["records"][0]["delivery"], "seeded")
        self.assertEqual(queue["records"][0]["dismiss"], "skip")

    def test_seed_read_failure_does_not_post_or_deliver(self):
        chat = sample_chat()
        rec = make_record(chat, time.time())
        save_queue(daemon.QUEUE, {"migrated_seen": True, "records": [rec]})
        before = daemon.QUEUE.read_text(encoding="utf-8")
        daemon.hub_busy = lambda: False

        def read_fail():
            raise RuntimeError("dumpsys down")

        daemon.notifications.read_chats = read_fail
        daemon.notifications.dismiss_shade = lambda key: (_ for _ in ()).throw(AssertionError("snooze"))
        daemon.webhook.post = lambda *a, **k: (_ for _ in ()).throw(AssertionError("post"))
        daemon.webhook.deliver = lambda *a, **k: (_ for _ in ()).throw(AssertionError("deliver"))
        state = {"seen": {"keep": "me"}}
        got = daemon.tick(state, False, True)
        self.assertIs(got, state)
        self.assertNotIn("last_wedge_post", got)
        self.assertEqual(got["seen"], {"keep": "me"})
        self.assertEqual(daemon.QUEUE.read_text(encoding="utf-8"), before)
        log_text = daemon.LOG.read_text(encoding="utf-8")
        self.assertIn("notification read error", log_text)
        self.assertIn("dumpsys down", log_text)

    def test_bad_queue_skips_the_tick(self):
        daemon.QUEUE.write_text("{", encoding="utf-8")
        daemon.notifications.read_chats = lambda: (_ for _ in ()).throw(AssertionError("read"))
        daemon.notifications.dismiss_shade = lambda key: (_ for _ in ()).throw(AssertionError("snooze"))
        daemon.hub_busy = lambda: False
        state = {"seen": {"k": "v"}}
        got = daemon.tick(state, False, False)
        self.assertEqual(got["seen"], {"k": "v"})
        self.assertEqual(daemon.QUEUE.read_text(encoding="utf-8"), "{")

    def test_hub_busy_posts_saved_copy_without_reading(self):
        chat = sample_chat()
        rec = make_record(chat, time.time())
        save_queue(daemon.QUEUE, {"migrated_seen": True, "records": [rec]})
        daemon.hub_busy = lambda: True
        daemon.notifications.read_chats = lambda: (_ for _ in ()).throw(AssertionError("read"))
        daemon.notifications.dismiss_shade = lambda key: (_ for _ in ()).throw(AssertionError("snooze"))
        posted = []

        def deliver(cfg, payload, log=print, *, delivery_id=None, opener=None, timeout=8):
            posted.append(delivery_id)
            return DeliveryResult("acked", "HTTP 200")

        daemon.webhook.deliver = deliver
        daemon.tick({}, False, False)
        self.assertEqual(posted, [rec["id"]])
        loaded = load_queue(daemon.QUEUE)
        self.assertEqual(loaded["records"][0]["delivery"], "acked")
        self.assertEqual(loaded["records"][0]["dismiss"], "pending")

    def test_shade_error_wedges_then_posts_saved_copy(self):
        chat = sample_chat()
        rec = make_record(chat, time.time())
        save_queue(daemon.QUEUE, {"migrated_seen": True, "records": [rec]})
        daemon.hub_busy = lambda: False

        def read_fail():
            raise RuntimeError("dumpsys down")

        daemon.notifications.read_chats = read_fail
        daemon.notifications.dismiss_shade = lambda key: (_ for _ in ()).throw(AssertionError("snooze"))
        wedges = []
        posted = []

        def post(cfg, payload, failed_path=None, log=print, *, opener=None):
            wedges.append((payload, failed_path))
            return True

        def deliver(cfg, payload, log=print, *, delivery_id=None, opener=None, timeout=8):
            posted.append(delivery_id)
            self.assertNotIn("X-Wacr-Delivery-Id", payload)
            return DeliveryResult("acked", "HTTP 200")

        daemon.webhook.post = post
        daemon.webhook.deliver = deliver
        state = daemon.tick({}, False, False)
        self.assertEqual(wedges[0][0]["event"], "wedge")
        self.assertIn("RuntimeError", wedges[0][0]["note"])
        self.assertEqual(wedges[0][1], daemon.FAILED)
        self.assertEqual(posted, [rec["id"]])
        self.assertGreater(state["last_wedge_post"], 0)
        loaded = load_queue(daemon.QUEUE)
        self.assertEqual(loaded["records"][0]["delivery"], "acked")
        self.assertEqual(loaded["records"][0]["dismiss"], "pending")

        wedges.clear()
        posted.clear()
        daemon.tick(state, False, False)
        self.assertEqual(wedges, [])
        self.assertEqual(posted, [])


if __name__ == "__main__":
    unittest.main()
