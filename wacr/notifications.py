"""Parse `dumpsys notification --noredact` for incoming WhatsApp messages.

Read-only: never touches the screen. One adb call per poll.

Each active WhatsApp chat posts one MessagingStyle notification whose extras hold
android.title (chat or group name), android.isGroupConversation and an
android.messages bundle list: `[i] Bundle[{... sender=X, text=Y, time=ms}]`.
GROUP_SUMMARY records and non-messaging ones (critical alerts, "N new messages")
are skipped.
"""
from __future__ import annotations

import re
import subprocess
from typing import Iterable

from .config import CFG

WA_PKGS = ("com.whatsapp", "com.whatsapp.w4b")

_REC_SPLIT = re.compile(r"^\s{4}NotificationRecord\(", re.M)
_MSG_RE = re.compile(r"^\s*\[(\d+)\]\s+Bundle\[\{(.*)\}\]\s*$")


def _section(raw: str) -> str:
    """Only the active 'Notification List' section (not ranking/zen/etc)."""
    a = raw.find("  Notification List:")
    if a < 0:
        return raw
    b = raw.find("\n  Notification attention state:", a)
    return raw[a:b] if b > 0 else raw[a:]


def _extra(block: str, name: str) -> str | None:
    m = re.search(rf"^\s*{re.escape(name)}=(.*)$", block, re.M)
    return m.group(1).strip() if m else None


def _unwrap(v: str | None) -> str | None:
    """Extras print typed: `String (Alice)`, `SpannableString (Alice)`. Return the inner text."""
    if v is None:
        return None
    m = re.fullmatch(r"[A-Za-z.]+String\s\((.*)\)|String\s\((.*)\)|CharSequence\s\((.*)\)", v, re.S)
    if m:
        return next(g for g in m.groups() if g is not None)
    return v


def _parse_msg(line_body: str) -> dict:
    # body looks like: extras=Bundle[{}], sender_person=..., sender=NAME, text=TEXT, time=123
    # text may contain commas, so anchor on the trailing ", time=<digits>".
    t = re.search(r",\s*time=(\d+)\s*$", line_body)
    time_ms = int(t.group(1)) if t else 0
    head = line_body[: t.start()] if t else line_body
    tm = re.search(r"(?:^|,\s)text=(.*)$", head, re.S)
    text = tm.group(1) if tm else ""
    pre = head[: tm.start()] if tm else head
    sm = re.search(r"(?:^|,\s)sender=(.*)$", pre)
    sender = sm.group(1).strip() if sm else ""
    return {"sender": sender, "text": text, "time": time_ms}


def parse(raw: str) -> list[dict]:
    """Return one dict per WhatsApp messaging notification:
    {key, who, group, unread, messages:[{sender,text,time}], preview, when}"""
    chats: list[dict] = []
    parts = _REC_SPLIT.split(_section(raw))[1:]
    for block in parts:
        head = block.split("\n", 1)[0]
        pkg = re.search(r"pkg=(\S+)", head)
        if not pkg or pkg.group(1) not in WA_PKGS:
            continue
        flags = _extra(block, "flags") or ""
        if "GROUP_SUMMARY" in flags:
            continue
        template = _extra(block, "android.template") or ""
        if "MessagingStyle" not in template:
            continue
        title = _unwrap(_extra(block, "android.title")) or ""
        if not title or title == "null":
            continue
        is_group = (_extra(block, "android.isGroupConversation") or "").endswith("(true)")
        km = re.search(r"^\s*key=(0\|.*?\|\d+)\s*$", block, re.M | re.S)
        key = re.sub(r"\s+", "", km.group(1)) if km else head[:80]
        msgs: list[dict] = []
        in_msgs = False
        for line in block.splitlines():
            if re.match(r"^\s*android\.messages=", line):
                in_msgs = True
                continue
            if in_msgs:
                m = _MSG_RE.match(line)
                if m:
                    msgs.append(_parse_msg(m.group(2)))
                else:
                    in_msgs = False
        number = _extra(block, "number")
        try:
            number_i = int(number) if number is not None else 0
        except ValueError:
            number_i = 0
        unread = max(len(msgs), number_i, 1)
        last = msgs[-1] if msgs else {"sender": "", "text": _unwrap(_extra(block, "android.text")) or "", "time": 0}
        preview = last["text"]
        if is_group and last.get("sender"):
            preview = f"{last['sender']}: {preview}"
        chats.append(
            {
                "key": key,
                "who": title,
                "group": is_group,
                "unread": unread,
                "messages": msgs,
                "preview": preview[:280],
                "last_time": last.get("time", 0),
            }
        )
    return chats


def read_raw(timeout: int = 60) -> str:
    serial = CFG["adb_serial"]
    r = subprocess.run(
        [CFG["adb_bin"], "-s", serial, "shell", "dumpsys", "notification", "--noredact"],
        capture_output=True,
        timeout=timeout,
    )
    if r.returncode != 0 and not r.stdout:
        raise RuntimeError(f"adb dumpsys failed rc={r.returncode} {r.stderr[:200]!r}")
    return r.stdout.decode("utf-8", "replace").replace("\r", "")


def read_chats() -> list[dict]:
    return parse(read_raw())


def wacdp_chats(chats: Iterable[dict]) -> list[dict]:
    """Shape used in the wacdp webhook payload: who / preview / unread / muted."""
    return [
        {"who": c["who"], "preview": c.get("preview", ""), "unread": c.get("unread", 0), "muted": False}
        for c in chats
    ]
