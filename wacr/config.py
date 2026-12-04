"""Config loading. config.json is local only (gitignored); env vars override it."""
from __future__ import annotations

import json
import os
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent

DEFAULTS = {
    # adb serial of the phone, e.g. "192.0.2.10:5555" or a USB serial
    "adb_serial": "",
    "adb_bin": "adb",
    # optional: HTTP /health of a call hub; gate needs call.busy false. "" = only check mCallState
    "hub_health_url": "",
    # script that exits 0 only when the phone is idle (health busy false + mCallState 0)
    "gate_script": str(REPO / "gate.sh"),
    # webhook for the receive watcher (same shape as wacdp daemon)
    "webhook_url": "",
    "webhook_key": "",  # prefer env WACR_WEBHOOK_KEY; never commit
    "denylist": [],
    # watcher poll interval seconds
    "watch_interval_s": 20,
    # skip watcher ticks while the hub reports a live call
    "watch_skip_when_busy": True,
    # minimum seconds between two sends (WhatsApp restricted this account twice)
    "min_send_gap_s": 90,
    # optional allowlist of digits; empty = any number. "self" is always allowed.
    "allowed_targets": [],
    "log_dir": str(REPO / "logs"),
    "state_dir": str(REPO / "state"),
    # optional extra changelog file; empty = off
    "changelog": "",
    # window/dialog text of a carrier popup that covers WhatsApp; its OK button gets tapped. "" = off
    "carrier_popup_marker": "",
}


def load() -> dict:
    cfg = dict(DEFAULTS)
    cands = [Path(os.environ["WACR_CONFIG"])] if os.environ.get("WACR_CONFIG") else [REPO / "config.json", Path.home() / ".config" / "wacr" / "config.json"]
    path = next((c for c in cands if c.exists()), cands[0])
    if path.exists():
        try:
            cfg.update(json.loads(path.read_text(encoding="utf-8")))
        except Exception as e:  # keep going on defaults, but say so
            import sys

            print(f"wacr: bad config {path}: {e}", file=sys.stderr)
    env = os.environ
    if env.get("WACR_ADB"):
        cfg["adb_serial"] = env["WACR_ADB"]
    if env.get("WACR_HUB_HEALTH"):
        cfg["hub_health_url"] = env["WACR_HUB_HEALTH"]
    if env.get("WACR_GATE"):
        cfg["gate_script"] = env["WACR_GATE"]
    if env.get("WACR_WEBHOOK_KEY"):
        cfg["webhook_key"] = env["WACR_WEBHOOK_KEY"]
    return cfg


CFG = load()


def require_device() -> str:
    if not CFG["adb_serial"]:
        raise SystemExit("NO_ADB_SERIAL set adb_serial in config.json or WACR_ADB. Copy config.json.example and set adb_serial, or export WACR_ADB.")
    return CFG["adb_serial"]
