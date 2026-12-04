"""Durable copy of WhatsApp notifications the receive watcher has seen.

The shade is not the record. A key disappearing does not drop the copy, and a
restart must not deliver the same copy twice. Webhook give-up is `DEADLINE_S`
after `received_at`. Terminal rows older than `TERMINAL_KEEP_S` are removed.
Hiding the shade is a separate, short snooze.
"""
from __future__ import annotations

import copy
import json
import os
import tempfile
from pathlib import Path

from .notifications import notification_id

# Webhook give-up, measured from received_at. Not the shade snooze.
DEADLINE_S = 86400
# Drop acked, rejected, and given_up rows this long after received_at.
TERMINAL_KEEP_S = 7 * 86400

_DELIVERY_KEYS = ("delivery", "attempts", "last_attempt_at", "last_error", "acked_at", "given_up_at")


def legacy_fingerprint(chat: dict) -> str:
    """Value the old watcher stored in `seen`. Only the one-time handoff uses it."""
    return f"{chat['who']}|{chat.get('unread', 0)}|{chat.get('preview', '')[:80]}|{chat.get('last_time', 0)}"


def is_denied(who: str, deny: set[str] | None, key: str = "") -> bool:
    """Exact, case-insensitive match of the whole title or the whole shade key.

    Substrings do not match. An empty title, an empty key, and an empty
    denylist entry do not match.
    """
    if not deny:
        return False
    title = "" if who is None else str(who).lower()
    shade = "" if key is None else str(key).lower()
    for raw in deny:
        if not raw:
            continue
        entry = str(raw).lower()
        if not entry:
            continue
        if title and entry == title:
            return True
        if shade and entry == shade:
            return True
    return False


def _freeze_messages(chat: dict) -> list[dict]:
    frozen = []
    for m in chat.get("messages") or []:
        frozen.append(
            {
                "sender": "" if m.get("sender") is None else str(m.get("sender")),
                "text": "" if m.get("text") is None else str(m.get("text")),
                "time": int(m.get("time") or 0),
            }
        )
    return frozen


def make_record(chat: dict, now: float, *, dismiss: str = "pending", delivery: str = "pending") -> dict:
    """One queue row. Identity and the visible text are fixed here; later shade reads do not move them."""
    return {
        "id": notification_id(chat),
        "received_at": now,
        "dismiss": dismiss,
        "delivery": delivery,
        "shade_key": "" if chat.get("key") is None else str(chat.get("key")),
        "who": "" if chat.get("who") is None else str(chat.get("who")),
        "group": bool(chat.get("group", False)),
        "preview": "" if chat.get("preview") is None else str(chat.get("preview")),
        "unread": int(chat.get("unread") or 0),
        "messages": _freeze_messages(chat),
        "attempts": 0,
        "last_attempt_at": None,
        "last_error": None,
        "acked_at": None,
        "given_up_at": None,
    }


def unread_body(rec: dict) -> dict:
    """Webhook body for one stored copy. `muted` is always false; fields come from the record."""
    return {
        "event": "unread",
        "chats": [
            {
                "who": rec.get("who", ""),
                "preview": rec.get("preview", ""),
                "unread": rec.get("unread", 0),
                "muted": False,
            }
        ],
    }


def load_queue(path: Path) -> dict:
    """Missing file is an empty queue. Invalid JSON or a missing records list raises."""
    path = Path(path)
    if not path.exists():
        return {"migrated_seen": False, "records": []}
    data = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(data, dict) or not isinstance(data.get("records"), list):
        raise ValueError(f"queue file {path} is missing a records list")
    return data


def save_queue(path: Path, queue: dict) -> None:
    """Atomic replace: temp file in the same directory, flush, fsync, replace, fsync the directory."""
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=f".{path.name}.", suffix=".tmp", dir=path.parent)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            fh.write(json.dumps(queue, ensure_ascii=False, indent=2) + "\n")
            fh.flush()
            os.fsync(fh.fileno())
        os.replace(tmp_name, path)
        dir_fd = os.open(str(path.parent), os.O_RDONLY | getattr(os, "O_DIRECTORY", 0))
        try:
            os.fsync(dir_fd)
        finally:
            os.close(dir_fd)
    except Exception:
        try:
            os.unlink(tmp_name)
        except OSError:
            pass
        raise


def _by_id(records: list) -> dict:
    """First record for each id wins. Later duplicates stay on disk but are not acted on."""
    index = {}
    for rec in records:
        rid = rec.get("id")
        if rid not in index:
            index[rid] = rec
    return index


def _snap(rec: dict) -> dict:
    return {k: rec.get(k) for k in _DELIVERY_KEYS}


def _restore(rec: dict, snap: dict) -> None:
    rec.update(snap)


def _prune_terminal_rows(queue: dict, now: float, keep_s: float) -> bool:
    """Drop acked, rejected, and given_up rows at least `keep_s` after received_at.

    Pending and seeded rows stay. A shade entry that comes back after this is a new row.
    """
    records = queue.get("records") or []
    cutoff = now - keep_s
    kept = []
    removed = False
    for rec in records:
        received = rec.get("received_at")
        if (
            rec.get("delivery") in ("acked", "rejected", "given_up")
            and isinstance(received, (int, float))
            and received <= cutoff
        ):
            removed = True
            continue
        kept.append(rec)
    if removed:
        queue["records"] = kept
    return removed


def _save_or_rollback(queue: dict, prior_records: list, save) -> None:
    try:
        save(queue)
    except Exception:
        queue["records"] = prior_records
        raise


def migrate_seen(queue: dict, state: dict, chats: list, now: float, *, deny: set[str] | None = None) -> None:
    """One-time copy of the old `seen` map. No-op once `migrated_seen` is true.

    Matching chats become seeded/skip so they are not posted or snoozed. Chats that
    do not match are left for `apply_tick` to ingest. `seen` is removed from `state`.
    """
    if queue.get("migrated_seen"):
        return
    seen = state.get("seen") or {}
    records = queue.setdefault("records", [])
    if seen and not records:
        have = {rec.get("id") for rec in records}
        for chat in chats:
            if is_denied(chat.get("who", ""), deny, chat.get("key") or ""):
                continue
            if seen.get(chat.get("key")) != legacy_fingerprint(chat):
                continue
            nid = notification_id(chat)
            if nid in have:
                continue
            records.append(make_record(chat, now, dismiss="skip", delivery="seeded"))
            have.add(nid)
    queue["migrated_seen"] = True
    state.pop("seen", None)


def apply_tick(
    queue: dict,
    chats,
    now: float,
    *,
    save,
    dismiss,
    deliver,
    seed: bool = False,
    deny: set[str] | None = None,
    deadline_s: float = DEADLINE_S,
) -> None:
    """Ingest `chats`, hide keys that are still up, and post copies that are still pending.

    `chats is None` means this tick has no shade sample. That is not an empty shade:
    nothing is inserted, and dismiss is left untouched. `save` is called before any
    snooze or POST. If that save raises, neither hook runs.

    Terminal rows at least `TERMINAL_KEEP_S` old are dropped before ingest, so a
    shade entry that returns in this tick is saved and posted as a new row.
    """
    records = queue.setdefault("records", [])
    prior_records = copy.deepcopy(records)
    changed = _prune_terminal_rows(queue, now, TERMINAL_KEEP_S)
    records = queue["records"]
    index = _by_id(records)
    inserted: list[dict] = []

    if chats is not None:
        for chat in chats:
            if is_denied(chat.get("who", ""), deny, chat.get("key") or ""):
                continue
            nid = notification_id(chat)
            rec = index.get(nid)
            if rec is None:
                rec = make_record(chat, now)
                records.append(rec)
                index[nid] = rec
                inserted.append(rec)
                changed = True
                continue
            # skip (seed / migrated seen) is never snoozed and never reopened.
            if rec.get("dismiss") == "skip":
                continue
            key = "" if chat.get("key") is None else str(chat.get("key"))
            # `done` only means a later read no longer contained the key.
            # The same messages coming back are hidden again. Do not insert another row.
            if rec.get("shade_key") != key or rec.get("dismiss") == "done":
                rec["shade_key"] = key
                rec["dismiss"] = "pending"
                changed = True

    if seed:
        for rec in inserted:
            rec["delivery"] = "seeded"
            rec["dismiss"] = "skip"
        if changed:
            _save_or_rollback(queue, prior_records, save)
        return

    if changed:
        _save_or_rollback(queue, prior_records, save)

    if chats is not None:
        # Denied chats stay in this set so some other row is not marked done just
        # because we refused to copy the chat that owns the key.
        present = {chat.get("key") for chat in chats}
        for rec in _by_id(queue.get("records", [])).values():
            if rec.get("dismiss") != "pending":
                continue
            key = rec.get("shade_key")
            if key in present:
                try:
                    dismiss(key)
                except Exception:
                    continue
                # Still pending. A later successful read that lacks the key marks done.
            else:
                rec["dismiss"] = "done"
                try:
                    save(queue)
                except Exception:
                    rec["dismiss"] = "pending"
                    continue

    for rec in _by_id(queue.get("records", [])).values():
        if rec.get("delivery") != "pending":
            continue
        received = rec.get("received_at")
        if received is None or now < received + deadline_s:
            continue
        prior = _snap(rec)
        rec["delivery"] = "given_up"
        rec["given_up_at"] = now
        try:
            save(queue)
        except Exception:
            _restore(rec, prior)
            raise

    pending = [rec for rec in _by_id(queue.get("records", [])).values() if rec.get("delivery") == "pending"]
    pending.sort(key=lambda rec: (rec.get("received_at", 0), str(rec.get("id", ""))))
    for rec in pending:
        result = deliver(unread_body(rec), delivery_id=rec.get("id"))
        if result.outcome == "skipped":
            continue
        prior = _snap(rec)
        rec["attempts"] = int(rec.get("attempts") or 0) + 1
        rec["last_attempt_at"] = now
        if result.outcome == "acked":
            rec["delivery"] = "acked"
            rec["acked_at"] = now
            rec["last_error"] = None
        elif result.outcome == "rejected":
            rec["delivery"] = "rejected"
            rec["last_error"] = result.detail
        else:
            rec["delivery"] = "pending"
            rec["last_error"] = result.detail
        try:
            save(queue)
        except Exception:
            _restore(rec, prior)
            raise
