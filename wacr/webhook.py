"""Webhook POST, same request shape as wacdp daemon.post_webhook."""
from __future__ import annotations

import json
import urllib.error
import urllib.request
from pathlib import Path


def post(cfg: dict, payload: dict, failed_path: Path | None = None, log=print) -> bool:
    url = cfg.get("webhook_url") or ""
    key = cfg.get("webhook_key") or ""
    if not url or not key:
        log("missing webhook_url or key in config/env - skip post")
        return False
    body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        url,
        data=body,
        method="POST",
        headers={
            "Content-Type": "application/json",
            "Authorization": f"Bearer {key}",
            "X-Automation-Key": key,
            "User-Agent": "gate-wa-listen/1.0",
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=8) as resp:
            log(f"webhook HTTP {resp.status}")
            return 200 <= resp.status < 300
    except urllib.error.HTTPError as e:
        log(f"webhook HTTPError {e.code}")
    except Exception as e:
        log(f"webhook fail: {e}")
    if failed_path is not None:
        failed_path.parent.mkdir(parents=True, exist_ok=True)
        with failed_path.open("a", encoding="utf-8") as f:
            f.write(json.dumps(payload, ensure_ascii=False) + "\n")
    return False
