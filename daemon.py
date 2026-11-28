#!/usr/bin/env python3
"""Receive watcher: new incoming WhatsApp messages on the phone -> webhook (same payload as wacdp daemon).

Source: `dumpsys notification --noredact` over adb (read-only, no screen polling, no UI actions).
Payload (identical shape to wacdp daemon.py):
  {"event":"unread","chats":[{"who":..., "preview":..., "unread":N, "muted":false}]}
  {"event":"wedge","chats":[],"note":"..."}        # at most once an hour on adb/parse failure

NOT installed as a service and not pointed at any live webhook. See README "Receive watcher".

Safe ways to try it:
  python3 daemon.py --print            # parse current notifications, print them, exit (no state, no POST)
  python3 daemon.py --once --dry-run   # one tick; prints the payload it WOULD post; never POSTs
  python3 daemon.py --seed             # record what is on the shade now as seen (no POST), exit
Live (only when told to):
  python3 daemon.py                    # loops every watch_interval_s, POSTs to config webhook_url
"""
from __future__ import annotations

import argparse
import fcntl
import json
import os
import sys
import time
import traceback
from pathlib import Path
from urllib.request import urlopen

from wacr import notifications, webhook
from wacr.config import CFG, require_device

STATE_DIR = Path(CFG["state_dir"])
LOG_DIR = Path(CFG["log_dir"])
STATE = STATE_DIR / "watcher-state.json"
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
        return False  # unknown: reading notifications is harmless, carry on


def fingerprint(c: dict) -> str:
    return f"{c['who']}|{c.get('unread', 0)}|{c.get('preview', '')[:80]}|{c.get('last_time', 0)}"


def denied(who: str, deny: set[str]) -> bool:
    w = who.lower()
    return any(d in w or w in d for d in deny if d)


def tick(state: dict, dry_run: bool, seed: bool) -> dict:
    if CFG.get("watch_skip_when_busy", True) and hub_busy():
        log("hub busy (live call): skip tick")
        return state
    try:
        chats = notifications.read_chats()
    except Exception as e:
        log(f"notification read error: {e}")
        if time.time() - state.get("last_wedge_post", 0) > 3600:
            payload = {"event": "wedge", "chats": [], "note": f"adb/notifications: {type(e).__name__}"}
            if dry_run:
                print(json.dumps({"would_post": payload}, ensure_ascii=False))
                state["last_wedge_post"] = time.time()
            elif webhook.post(CFG, payload, FAILED, log):
                state["last_wedge_post"] = time.time()
        return state

    deny = {x.lower() for x in (CFG.get("denylist") or [])}
    seen = state.setdefault("seen", {})
    new_hits = []
    for c in chats:
        if denied(c["who"], deny):
            continue
        fp = fingerprint(c)
        if seen.get(c["key"]) != fp:
            new_hits.append(c)
            seen[c["key"]] = fp
    # forget chats whose notification is gone (read / dismissed) so a later message posts again
    live = {c["key"] for c in chats}
    for k in list(seen):
        if k not in live:
            seen.pop(k, None)

    if new_hits and not seed:
        payload = {"event": "unread", "chats": notifications.wacdp_chats(new_hits)}
        log(f"new hits: {[c['who'] for c in new_hits]}")
        if dry_run:
            print(json.dumps({"would_post": payload}, ensure_ascii=False), flush=True)
        else:
            webhook.post(CFG, payload, FAILED, log)
    elif new_hits and seed:
        log(f"seeded {len(new_hits)} existing notification(s), nothing posted")
    save_json(STATE, state)
    return state


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--print", action="store_true", dest="print_", help="parse and print current notifications, exit")
    ap.add_argument("--once", action="store_true", help="one tick then exit")
    ap.add_argument("--dry-run", action="store_true", help="never POST; print what would be posted")
    ap.add_argument("--seed", action="store_true", help="mark current notifications as seen, post nothing, exit")
    a = ap.parse_args()
    require_device()

    if a.print_:
        for c in notifications.read_chats():
            print(json.dumps({k: c[k] for k in ("who", "group", "unread", "preview", "last_time")}, ensure_ascii=False))
        return

    lock = acquire_lock()
    state = load_json(STATE, {"seen": {}})
    if a.seed:
        tick(state, dry_run=True, seed=True)
        return
    if not a.dry_run and not CFG.get("webhook_url"):
        log("No webhook_url in config.json yet - ticks will parse but skip posting")
    interval = float(CFG.get("watch_interval_s", 20))
    log(f"watcher start pid={os.getpid()} interval={interval}s dry_run={a.dry_run}")
    try:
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
