"""Webhook POST, same request shape as wacdp daemon.post_webhook."""
from __future__ import annotations

import json
import urllib.error
import urllib.request
from pathlib import Path
from typing import NamedTuple


class DeliveryResult(NamedTuple):
    outcome: str  # acked | retry | rejected | skipped
    detail: str


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    """Surface 3xx as HTTPError instead of issuing another request."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise urllib.error.HTTPError(req.full_url, code, msg, headers, fp)


def _default_open(req, timeout):
    opener = urllib.request.build_opener(_NoRedirect())
    return opener.open(req, timeout=timeout)


def _outcome_for_status(status: int) -> str:
    """2xx is acked. Only 400, 413, and 422 are rejected. Everything else is retried.

    401, 403, 404, and 410 are auth or config failures, not a bad copy, so they
    stay pending until the 24h deadline. Redirects are not followed.
    """
    if 200 <= status < 300:
        return "acked"
    if status in (400, 413, 422):
        return "rejected"
    return "retry"


def deliver(
    cfg,
    payload,
    log=print,
    *,
    delivery_id: str | None = None,
    opener=None,
    timeout: float = 8,
) -> DeliveryResult:
    """POST `payload`. Does not follow redirects. Does not write a failure log.

    `X-Wacr-Delivery-Id` is set only when `delivery_id` is given (unread copies).
    Wedge calls omit it. An empty webhook URL or key returns skipped and opens no socket.
    """
    url = cfg.get("webhook_url") or ""
    key = cfg.get("webhook_key") or ""
    if not url or not key:
        log("missing webhook_url or key in config/env - skip post")
        return DeliveryResult("skipped", "missing webhook_url or webhook_key")
    body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    headers = {
        "Content-Type": "application/json",
        "Authorization": f"Bearer {key}",
        "X-Automation-Key": key,
        "User-Agent": "gate-wa-listen/1.0",
    }
    if delivery_id:
        headers["X-Wacr-Delivery-Id"] = delivery_id
    req = urllib.request.Request(url, data=body, method="POST", headers=headers)
    open_fn = opener if opener is not None else _default_open
    try:
        with open_fn(req, timeout=timeout) as resp:
            status = getattr(resp, "status", None)
            if status is None and hasattr(resp, "getcode"):
                status = resp.getcode()
            log(f"webhook HTTP {status}")
            if isinstance(status, int):
                return DeliveryResult(_outcome_for_status(status), f"HTTP {status}")
            return DeliveryResult("retry", f"HTTP {status}")
    except urllib.error.HTTPError as e:
        try:
            e.close()
        except Exception:
            pass
        log(f"webhook HTTPError {e.code}")
        return DeliveryResult(_outcome_for_status(e.code), f"HTTP {e.code}")
    except urllib.error.URLError as e:
        log(f"webhook fail: {e}")
        return DeliveryResult("retry", str(e))
    except TimeoutError as e:
        log(f"webhook fail: {e}")
        return DeliveryResult("retry", str(e))


def post(cfg: dict, payload: dict, failed_path: Path | None = None, log=print, *, opener=None) -> bool:
    """POST and return True only when the webhook acks.

    Appends one JSON line to `failed_path` only for retry or rejected.
    Skipped (no URL or key) and acked do not append. Existing positional callers stay valid.
    """
    result = deliver(cfg, payload, log=log, opener=opener)
    if result.outcome == "acked":
        return True
    if failed_path is not None and result.outcome in ("retry", "rejected"):
        failed_path.parent.mkdir(parents=True, exist_ok=True)
        with failed_path.open("a", encoding="utf-8") as f:
            f.write(json.dumps(payload, ensure_ascii=False) + "\n")
    return False
