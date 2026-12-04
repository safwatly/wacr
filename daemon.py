#!/usr/bin/env python3
"""Receive watcher: WhatsApp notifications -> a saved copy -> webhook.

Source: `dumpsys notification --noredact` over adb (read-only, no screen polling, no UI actions).
Each MessagingStyle chat is copied into `{state_dir}/watcher-queue.json` before the shade is snoozed
and before anything is posted. The copy is what gets posted, one chat per request:

  {"event":"unread","chats":[{"who":..., "preview":..., "unread":N, "muted":false}]}

The snooze is `cmd notification snooze` for two minutes. It is not a screen tap and it does not
change notification settings. A copy the webhook has not accepted is retried until 24 hours after
it was saved, then marked given_up and left on disk. Wedge (at most once an hour on adb/parse
failure) keeps the old payload:

  {"event":"wedge","chats":[],"note":"..."}

NOT installed as a service and not pointed at any live webhook. See README "Receive watcher".

Safe ways to try it:
  python3 daemon.py --print            # parse current notifications, print them, exit (no queue, no snooze)
  python3 daemon.py --once --dry-run   # one tick; prints would_post / would_dismiss; writes nothing
  python3 daemon.py --seed             # save the current shade as already handled (no POST, no snooze)
Live (only when told to):
  python3 daemon.py                    # loops every watch_interval_s, POSTs to config webhook_url
"""
from __future__ import annotations

import argparse
import copy
import fcntl
import json
import os
import sys
import time
import traceback
from pathlib import Path
from urllib.request import urlopen

from wacr import notifications, webhook
from wacr import queue as watcher_queue
from wacr.config import CFG, require_device

STATE_DIR = Path(CFG["state_dir"])
LOG_DIR = Path(CFG["log_dir"])
STATE = STATE_DIR / "watcher-state.json"
QUEUE = STATE_DIR / "watcher-queue.json"
LOCK = STATE_DIR / "watcher.lock"
LOG = LOG_DIR / "watcher.log"
FAILED = STATE_DIR / "failed_posts.jsonl"


def log(msg: str) -> None:
    line = f"{time.strftime('%Y-%m-%d %H:%M:%S')} {msg}"
    LOG_DIR.mkdir(parents=True, exist_ok=True)
    with LOG.open("a", encoding="utf-8") as f:
        f.write(line + "\n")
    print(line, file=sys.stderr, flush=True)


def load_json(path: Path, default):
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except Exception:
        return default


def save_json(path: Path, data) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def acquire_lock():
    STATE_DIR.mkdir(parents=True, exist_ok=True)
    fh = open(LOCK, "a+", encoding="utf-8")
    try:
        fcntl.flock(fh.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        print("another wacr watcher holds the lock; exiting", flush=True)
        sys.exit(0)
    fh.seek(0)
    fh.truncate()
    fh.write(str(os.getpid()))
    fh.flush()
    return fh


def hub_busy() -> bool:
    url = CFG.get("hub_health_url")
    if not url:
        return False
    try:
        with urlopen(url, timeout=6) as r:
            j = json.loads(r.read().decode("utf-8", "replace"))
        return bool(j.get("call", {}).get("busy")) or bool(j.get("talk", {}).get("talk_active"))
    except Exception:
        return False  # unknown is not a reported live call


def _deny_set() -> set[str]:
    return {str(x).lower() for x in (CFG.get("denylist") or []) if x}


def _dismiss(key: str) -> bool:
    ok = notifications.dismiss_shade(key)
    if not ok:
        log(f"snooze failed for {key}")
    return ok


def _deliver(payload, delivery_id=None):
    return webhook.deliver(CFG, payload, log, delivery_id=delivery_id)


def _wedge(state: dict, dry_run: bool, exc: BaseException) -> None:
    """At most once an hour. Still goes through post() so failures land in failed_posts.jsonl."""
    if time.time() - state.get("last_wedge_post", 0) <= 3600:
        return
    payload = {"event": "wedge", "chats": [], "note": f"adb/notifications: {type(exc).__name__}"}
    if dry_run:
        print(json.dumps({"would_post": payload}, ensure_ascii=False), flush=True)
        state["last_wedge_post"] = time.time()
        return
    if webhook.post(CFG, payload, FAILED, log):
        state["last_wedge_post"] = time.time()
        save_json(STATE, state)


def _migrate_and_save(queue: dict, state: dict, chats: list, now: float, deny: set[str]) -> None:
    """Persist the seen-map handoff before this tick snoozes or posts.

    The queue file is written first. If that save fails, `seen` is put back so the
    next tick can try the handoff again instead of posting those chats as new.
    """
    had_seen = "seen" in state
    seen_before = copy.deepcopy(state.get("seen")) if had_seen else None
    try:
        watcher_queue.migrate_seen(queue, state, chats, now, deny=deny)
        watcher_queue.save_queue(QUEUE, queue)
    except Exception:
        if had_seen:
            state["seen"] = seen_before
        raise
    if had_seen:
        save_json(STATE, state)


def _dry_apply(queue: dict, chats, now: float, *, seed: bool, deny: set[str]) -> None:
    def save(_queue):
        return None

    def dismiss(key):
        print(json.dumps({"would_dismiss": key}, ensure_ascii=False), flush=True)
        return False

    def deliver(payload, delivery_id=None):
        print(json.dumps({"would_post": payload}, ensure_ascii=False), flush=True)
        return webhook.DeliveryResult("skipped", "dry-run")

    watcher_queue.apply_tick(
        queue,
        chats,
        now,
        save=save,
        dismiss=dismiss,
        deliver=deliver,
        seed=seed,
        deny=deny,
    )


def _apply(queue, state, chats, now, *, dry_run, seed, deny, migrate) -> None:
    if dry_run:
        q = copy.deepcopy(queue)
        st = copy.deepcopy(state)
        if migrate and chats is not None:
            watcher_queue.migrate_seen(q, st, chats, now, deny=deny)
        _dry_apply(q, chats, now, seed=seed, deny=deny)
        return
    if migrate and chats is not None and not queue.get("migrated_seen"):
        _migrate_and_save(queue, state, chats, now, deny)
    watcher_queue.apply_tick(
        queue,
        chats,
        now,
        save=lambda q: watcher_queue.save_queue(QUEUE, q),
        dismiss=_dismiss,
        deliver=_deliver,
        seed=seed,
        deny=deny,
    )


def tick(state: dict, dry_run: bool, seed: bool) -> dict:
    """One poll. The caller holds watcher.lock for the whole call.

    A queue file that cannot be read skips the tick: no shade read, no snooze, no rewrite.
    Hub busy and a failed shade read still post a copy that was already saved.
    `--seed` does not: a shade that cannot be read is logged and the tick returns
    without a wedge, a POST, or a snooze.
    """
    try:
        queue = watcher_queue.load_queue(QUEUE)
    except Exception as e:
        log(f"queue load error: {e}")
        return state

    now = time.time()
    deny = _deny_set()
    if CFG.get("watch_skip_when_busy", True) and hub_busy():
        log("hub busy (live call): not reading or snoozing")
        _apply(queue, state, None, now, dry_run=dry_run, seed=seed, deny=deny, migrate=False)
        return state
    try:
        chats = notifications.read_chats()
    except Exception as e:
        log(f"notification read error: {e}")
        if seed:
            return state
        _wedge(state, dry_run, e)
        _apply(queue, state, None, now, dry_run=dry_run, seed=seed, deny=deny, migrate=False)
        return state
    _apply(queue, state, chats, now, dry_run=dry_run, seed=seed, deny=deny, migrate=True)
    return state


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--print", action="store_true", dest="print_", help="parse and print current notifications, exit")
    ap.add_argument("--once", action="store_true", help="one tick then exit")
    ap.add_argument("--dry-run", action="store_true", help="print would_post and would_dismiss; do not write or snooze")
    ap.add_argument("--seed", action="store_true", help="save the current shade as already handled, post nothing, exit")
    a = ap.parse_args()
    require_device()

    if a.print_:
        for c in notifications.read_chats():
            print(json.dumps({k: c[k] for k in ("who", "group", "unread", "preview", "last_time")}, ensure_ascii=False))
        return

    lock = acquire_lock()
    state = load_json(STATE, {"seen": {}})
    try:
        if a.seed:
            try:
                tick(state, a.dry_run, True)
            except Exception:
                log("tick crashed:\n" + traceback.format_exc())
            return
        if not a.dry_run and not CFG.get("webhook_url"):
            log("No webhook_url in config.json yet - ticks will parse but skip posting")
        interval = float(CFG.get("watch_interval_s", 20))
        log(f"watcher start pid={os.getpid()} interval={interval}s dry_run={a.dry_run}")
        while True:
            try:
                state = tick(state, a.dry_run, False)
            except Exception:
                log("tick crashed:\n" + traceback.format_exc())
            if a.once:
                break
            time.sleep(interval)
    finally:
        lock.close()


if __name__ == "__main__":
    main()
