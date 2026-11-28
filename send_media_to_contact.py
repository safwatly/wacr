#!/usr/bin/env python3
"""wacdp-compatible: send a file via the WhatsApp Android app.

Phone path supports ONE PDF per call (document attachment). Images/multi-file/caption are not
implemented yet; they return {"ok": false, "error": "not_implemented"}.

  send_media_to_contact.py --contact <digits|+E.164|self> --file /path/doc.pdf
"""
import argparse
import time
from pathlib import Path

from wacr import pilot
from wacr.cli import die, emit, guarded, phone_or_self


def main(contact: str, files: list[str], caption: str) -> int:
    t0 = time.time()
    target = phone_or_self(contact)
    if len(files) != 1:
        die("not_implemented", detail="one file per call on the phone path")
    if Path(files[0]).suffix.lower() != ".pdf":
        die("not_implemented", detail="only .pdf documents are supported on the phone path (no photo send yet)")
    if caption:
        die("not_implemented", detail="captions are not supported on the phone path")
    r = pilot.run_pdf(None if target == "self" else target, files[0], self_flag=(target == "self"))
    if not r.get("ok"):
        die("send_not_verified", status=r.get("status"))
    emit(
        {
            "ok": True,
            "contact": contact,
            "resolved_title": "self" if r["is_self"] else r["target"],
            "files": files,
            "n": 1,
            "caption": "",
            "set": None,
            "send_aria": None,
            "verify": {"text": None, "imageThumb": False, "imgs": 0, "sticker": False, "tick": r.get("status")},
            "elapsed_ms": int((time.time() - t0) * 1000),
            "transport": "android-app",
        }
    )
    return 0


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description="Send a PDF via the WhatsApp Android app")
    ap.add_argument("--contact", required=True)
    ap.add_argument("--file", action="append", dest="files", required=True)
    ap.add_argument("--caption", default="")
    ap.add_argument("--allow-substring", action="store_true", help="ignored (parity)")
    ap.add_argument("--no-search", action="store_true", help="ignored (parity)")
    a = ap.parse_args()
    raise SystemExit(guarded(lambda: main(a.contact, a.files, a.caption)))
