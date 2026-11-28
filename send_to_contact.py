#!/usr/bin/env python3
"""wacdp-compatible: send a text via the WhatsApp Android app.

  send_to_contact.py --contact <digits|+E.164|self> --text "..."

Prints one JSON line like wacdp's send_to_contact. Exit 0 delivered, 2 sent but no tick yet, 1 error.
--allow-substring / --no-search are accepted and ignored (no chat-title search on the phone path).
"""
import argparse
import time

from wacr import pilot
from wacr.cli import emit, guarded, phone_or_self


def main(contact: str, text: str) -> int:
    t0 = time.time()
    target = phone_or_self(contact)
    r = pilot.run_text(None if target == "self" else target, text, self_flag=(target == "self"))
    delivered = bool(r.get("delivered"))
    emit(
        {
            "ok": bool(r.get("ok")),
            "contact": contact,
            "resolved_title": "self" if r["is_self"] else r["target"],
            "text": text,
            "delivered_tick": delivered,
            "tick": r.get("status"),
            "aria": None,
            "svgs": None,
            "warning": None if delivered else "bubble visible but no delivery tick yet - may not have reached phone"
            if r.get("ok")
            else "message not confirmed in chat",
            "transport": "android-app",
            "elapsed_ms": int((time.time() - t0) * 1000),
        }
    )
    return 0 if delivered else (2 if r.get("ok") else 1)


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--contact", required=True, help="digits, +E.164, or 'self' (titles not supported)")
    ap.add_argument("--text", required=True)
    ap.add_argument("--allow-substring", action="store_true", help="accepted for wacdp parity; ignored")
    ap.add_argument("--no-search", action="store_true", help="accepted for wacdp parity; ignored")
    a = ap.parse_args()
    raise SystemExit(guarded(lambda: main(a.contact, a.text)))
