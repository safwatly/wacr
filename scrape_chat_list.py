#!/usr/bin/env python3
"""wacdp-compatible: list chats from the WhatsApp Android chat list (list-only; never opens a chat).

Reads a uiautomator dump of whatever is on screen. Default: the WhatsApp chat list must already be
in front (no UI actions at all, gate still checked). --launch brings WhatsApp to front first
(wakes the screen, gated). Output: {"ok":true,"title":"WhatsApp","chats":[{who,preview,unread,muted,time}]}
or {"error": "no_chat_list"|"not_logged_in"|...} with exit 1, like wacdp.
"""
import argparse
import json
import sys
import time

from wacr import chatlist, pilot


def main(launch: bool) -> int:
    pilot.adb_reconnect()
    pilot.require_idle("scrape_start", use_sh=True)
    restore = None
    try:
        if launch:
            restore = pilot.setup_phone()
            pilot.am_start_quoted("am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p " + pilot.WA_PKG)
            time.sleep(2.5)
        pilot.require_idle("scrape_dump", use_sh=False)
        data = chatlist.parse(pilot.dump_ui())
    finally:
        if restore:
            pilot.go_home()
            restore()
    print(json.dumps(data, ensure_ascii=False))
    return 1 if data.get("error") else 0


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--launch", action="store_true", help="bring WhatsApp to the front first (gated UI action)")
    a = ap.parse_args()
    try:
        sys.exit(main(a.launch))
    except SystemExit as e:
        if isinstance(e.code, str):
            print(json.dumps({"error": "exception", "detail": e.code}))
            sys.exit(2)
        raise
    except Exception as e:
        print(json.dumps({"error": "exception", "detail": str(e) or type(e).__name__}))
        sys.exit(2)
