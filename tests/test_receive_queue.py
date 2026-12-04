"""Queue, snooze, and webhook delivery. Synthetic chats only; no phone and no live webhook."""
import io
import json
import os
import shlex
import subprocess
import sys
import tempfile
import time
import unittest
import urllib.error
import urllib.request
from contextlib import redirect_stdout
from pathlib import Path

os.environ.setdefault("WACR_ADB", "192.0.2.1:5555")
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import daemon  # noqa: E402
from wacr import notifications, webhook  # noqa: E402
from wacr.config import CFG  # noqa: E402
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
ALICE_ID = "8edb279340fd7363765e99728280da59bb985c2fcaacd09aff275319564a30cb"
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
    def test_alice_fixture_id_ignores_key_and_unread(self):
        raw = (FX / "notification_sample.txt").read_text(encoding="utf-8")
        alice = notifications.parse(raw)[0]
        self.assertEqual(notifications.notification_id(alice), ALICE_ID)
        team = notifications.parse(raw)[1]
        self.assertNotEqual(notifications.notification_id(team), ALICE_ID)

        flapped = (
            raw.replace("id=1 tag=TAGAAAA=", "id=9 tag=TAGAAAA=", 1)
            .replace("key=0|com.whatsapp|1|TAGAAAA=", "key=0|com.whatsapp|9|TAGAAAA=")
            .replace("number=2", "number=9", 1)
        )
        again = notifications.parse(flapped)[0]
        self.assertEqual(again["key"], "0|com.whatsapp|9|TAGAAAA=|10359")
        self.assertEqual(again["unread"], 9)
        self.assertEqual(notifications.notification_id(again), ALICE_ID)

        added = dict(alice)
        added["messages"] = list(alice["messages"]) + [
            {"sender": "Alice Example", "text": "and another", "time": 1700000006000}
        ]
        self.assertNotEqual(notifications.notification_id(added), ALICE_ID)

    def test_dismiss_shade_argv(self):
        key = "0|com.whatsapp|9|O'Brien|10359"
        self.assertIn("|", key)
        self.assertIn("'", key)
        seen = []

        def run_ok(argv, **kwargs):
            seen.append((argv, kwargs))
            return type("R", (), {"returncode": 0})()

        self.assertTrue(notifications.dismiss_shade(key, run=run_ok))
        argv, kwargs = seen[0]
        quoted = shlex.quote(key)
        self.assertEqual(quoted, "'0|com.whatsapp|9|O'\"'\"'Brien|10359'")
        self.assertEqual(
            argv,
            [
                CFG["adb_bin"],
                "-s",
                CFG["adb_serial"],
                "shell",
                "cmd notification snooze --for 120000 " + quoted,
            ],
        )
        self.assertEqual(len(argv), 5)
        self.assertFalse(kwargs.get("shell", False))
        self.assertEqual(kwargs.get("timeout"), 60)
        self.assertEqual(notifications.SNOOZE_FOR_MS, 120000)
        self.assertEqual(DEADLINE_S, 86400)

        def run_rc1(argv, **kwargs):
            return type("R", (), {"returncode": 1})()

        self.assertFalse(notifications.dismiss_shade(key, run=run_rc1))

        def run_timeout(argv, **kwargs):
            raise subprocess.TimeoutExpired(argv, 60)

        self.assertFalse(notifications.dismiss_shade(key, run=run_timeout))

        def run_boom(argv, **kwargs):
            raise OSError("adb missing")

        self.assertFalse(notifications.dismiss_shade(key, run=run_boom))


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

    def test_redirect_handler_does_not_return_a_request(self):
        req = urllib.request.Request("https://example.invalid/hook", data=b"{}", method="POST")
        with self.assertRaises(urllib.error.HTTPError) as caught:
            webhook._NoRedirect().redirect_request(req, None, 302, "Found", {}, "https://example.invalid/other")
        self.assertEqual(caught.exception.code, 302)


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
            self.assertEqual(text, json.dumps(queue, ensure_ascii=False, indent=2) + "\n")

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

    def test_denied_chat_is_not_stored_or_snoozed(self):
        chat = sample_chat(who="Some Noisy Group")
        calls = []
        queue = empty_queue()
        apply_tick(
            queue,
            [chat],
            NOW,
            save=lambda q: calls.append("save"),
            dismiss=lambda key: calls.append("dismiss"),
            deliver=lambda payload, delivery_id=None: calls.append("deliver") or DeliveryResult("acked", "HTTP 200"),
            deny={"noisy"},
        )
        self.assertEqual(queue["records"], [])
        self.assertEqual(calls, [])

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

    def test_queue_file_missing_invalid_and_roundtrip(self):
        with tempfile.TemporaryDirectory() as td:
            missing = Path(td) / "watcher-queue.json"
            self.assertEqual(load_queue(missing), {"migrated_seen": False, "records": []})
            self.assertFalse(missing.exists())
            bad = Path(td) / "bad.json"
            bad.write_text("{", encoding="utf-8")
            with self.assertRaises(json.JSONDecodeError):
                load_queue(bad)
            bad.write_text("{}", encoding="utf-8")
            with self.assertRaises(ValueError):
                load_queue(bad)
            self.assertEqual(bad.read_text(encoding="utf-8"), "{}")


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
