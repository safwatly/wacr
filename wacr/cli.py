"""Shared helpers for the wacdp-compatible CLI scripts: JSON on stdout, logs on stderr."""
from __future__ import annotations

import json
import re
import sys


def emit(obj: dict) -> None:
    print(json.dumps(obj, ensure_ascii=False), flush=True)


def die(msg: str, code: int = 1, **extra) -> None:
    emit({"ok": False, "error": msg, **extra})
    sys.exit(code)


def phone_or_self(contact: str) -> str:
    """The phone app resolves numbers, not chat titles. Accept digits, +E.164, or self."""
    c = (contact or "").strip()
    if c.lower() in {"self", "me", "--self"}:
        return "self"
    if re.fullmatch(r"[+\d][\d\s\-().]*", c) and len(re.sub(r"\D", "", c)) >= 8:
        return c
    die(
        "title_not_supported",
        detail="phone-app transport resolves phone numbers (digits, +E.164) or 'self', not chat titles",
        contact=c,
    )
    return ""  # unreachable


def guarded(fn):
    """Run fn(); turn SystemExit-with-message and exceptions into one JSON error line."""
    try:
        return fn()
    except SystemExit as e:
        if isinstance(e.code, str):
            die(e.code)
        raise
    except Exception as e:
        die(f"{type(e).__name__}: {e}")
