#!/usr/bin/env python3
"""wacdp-compatible: open a chat in the WhatsApp Android app (by number or 'self'). UNTESTED on device.

Opens a wa.me deep link (no text), reads the chat header, then returns the phone to Home.
Output: {"ok":true,"contact_arg":...,"title":...,"header":...}
Chat titles are not resolvable on this path; pass digits / +E.164 / self.
"""
import argparse
import re
import shlex
import time

from wacr import pilot
from wacr.cli import emit, guarded, phone_or_self


def main(contact: str) -> int:
    target_raw = phone_or_self(contact)
    pilot.adb_reconnect()
    target, is_self, _ = pilot.resolve_target(None if target_raw == "self" else target_raw, target_raw == "self")
    restore = pilot.setup_phone()
    try:
        pilot.require_idle("open_chat_intent", use_sh=True)
        pilot.am_start_quoted("am start -a android.intent.action.VIEW -d " + shlex.quote("https://wa.me/" + target) + " -p " + pilot.WA_PKG)
        time.sleep(2.5)
        pilot.dump_ui()
        nodes = pilot.parse_nodes()
        pilot.abort_if_verify(nodes, pilot.current_focus())
        hdr = pilot.find_node("contains", "id", "conversation_contact_name", nodes)
        title = (hdr or {}).get("text", "")
        emit({"ok": bool(hdr), "contact_arg": contact, "title": title, "header": [title] if title else []})
    finally:
        pilot.go_home()
        restore()
    return 0 if hdr else 1


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--contact", required=True)
    ap.add_argument("--allow-substring", action="store_true", help="ignored (parity)")
    a = ap.parse_args()
    raise SystemExit(guarded(lambda: main(a.contact)))
