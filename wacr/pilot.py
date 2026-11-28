"""Idle-gated driver for the WhatsApp APP on an Android phone over adb (not WhatsApp Web).

Core driver: gate, unlock, intents, uiautomator, send text / PDF.
Always runs the gate script (and an in-process health + mCallState check)
before significant UI actions. Does not touch radio, SIM, network, or the
GSM2 bridge. Returns the phone to Home when done.

All logging goes to stderr and the log file, never stdout, so the wacdp-style
CLI wrappers can keep stdout for one JSON line.
"""
from __future__ import annotations

import argparse
import html
import json
import os
import re
import shlex
import subprocess
import sys
import time
import urllib.parse
from pathlib import Path
from urllib.request import Request, urlopen
from xml.etree import ElementTree as ET

from .config import CFG, REPO, require_device

DEVICE = CFG["adb_serial"]
HEALTH_URL = CFG["hub_health_url"]
ADB_BIN = CFG["adb_bin"]
GATE_SH = Path(CFG["gate_script"])
LOG_PATH = Path(CFG["log_dir"]) / "wacr.log"
CHANGELOG = Path(CFG["changelog"]) if CFG.get("changelog") else None
STATE_DIR = Path(CFG["state_dir"])
UI_XML = Path(os.environ.get("WACR_UI_XML", "/tmp/wacr-ui.xml"))
POPUP_MARKER = CFG.get("carrier_popup_marker", "")  # e.g. a carrier STK dialog title to auto-dismiss
WA_PKG = "com.whatsapp"
W4B_PKG = "com.whatsapp.w4b"
SELF_PREF = "/data/data/com.whatsapp/shared_prefs/com.whatsapp_preferences_light.xml"
STARTUP_PREF = "/data/data/com.whatsapp/shared_prefs/startup_prefs.xml"
VERIFY_PREF = "/data/data/com.whatsapp/shared_prefs/registration.verifyphone.VerifyPhoneNumber.xml"

VERIFY_RE = re.compile(
    r"verify your (phone )?number|enter (your )?phone number|enter the \d+-digit|"
    r"waiting to automatically detect|resend (sms|code)|confirm your number|"
    r"verify.+phone|registration",
    re.I,
)
SEND_IDS = (
    "com.whatsapp:id/send",
    "com.whatsapp:id/send_btn",
    "com.whatsapp:id/send_media",
    "com.whatsapp:id/conversation_entry_action_button",
    "com.whatsapp:id/send_container",
    "com.whatsapp:id/next_btn",
    "com.whatsapp:id/fab",
)
SEND_DESC = re.compile(r"^(send|إرسال|ارسال)$", re.I)
TICK_RE = re.compile(
    r"\b(seen|sent|delivered|read|received|تم الإرسال|تم الارسال|تم التسليم|تم القراءة|شوهد)\b",
    re.I,
)
PENDING_RE = re.compile(r"\b(waiting|pending|sending|clock|queued|جار|يتم الإرسال|يتم الارسال)\b", re.I)
SELF_LABEL_RE = re.compile(r"message yourself|رسالة لنفسك|رسائل لنفسك", re.I)


def log(msg: str) -> None:
    line = f"{time.strftime('%Y-%m-%dT%H:%M:%S%z')} {msg}"
    LOG_PATH.parent.mkdir(parents=True, exist_ok=True)
    with LOG_PATH.open("a", encoding="utf-8") as f:
        f.write(line + "\n")
    print(line, file=sys.stderr, flush=True)


def changelog(msg: str) -> None:
    if CHANGELOG is None:
        return
    CHANGELOG.parent.mkdir(parents=True, exist_ok=True)
    with CHANGELOG.open("a", encoding="utf-8") as f:
        f.write(f"{time.strftime('%Y-%m-%dT%H:%M:%S%z')} {msg}\n")


def adb(*args: str, timeout: int = 60, check: bool = True, text: bool = True) -> subprocess.CompletedProcess:
    cmd = [ADB_BIN, "-s", DEVICE, *args]
    return subprocess.run(cmd, timeout=timeout, check=check, text=text, capture_output=True)


def adb_ok(*args: str, timeout: int = 60) -> subprocess.CompletedProcess:
    return adb(*args, timeout=timeout, check=False)


def adb_reconnect() -> None:
    require_device()
    """Reconnect only if the device is missing. Never call `adb connect` when already `device`
    — on this slow home link that can hang even though the transport is fine."""
    try:
        st = adb_ok("get-state", timeout=20)
    except subprocess.TimeoutExpired:
        st_out = ""
        st = None
    else:
        st_out = (st.stdout or "") + (st.stderr or "")
    if "device" in st_out and "not found" not in st_out.lower() and "offline" not in st_out.lower():
        return
    try:
        subprocess.run([ADB_BIN, "connect", DEVICE], timeout=30, capture_output=True, text=True)
    except subprocess.TimeoutExpired:
        log("adb_connect_timeout; will recheck state")
    try:
        st = adb_ok("get-state", timeout=20)
        st_out = (st.stdout or "") + (st.stderr or "")
    except subprocess.TimeoutExpired:
        st_out = ""
    if "device" not in st_out or "offline" in st_out.lower():
        time.sleep(3)
        try:
            subprocess.run([ADB_BIN, "connect", DEVICE], timeout=30, capture_output=True, text=True)
        except subprocess.TimeoutExpired:
            pass
        try:
            st = adb_ok("get-state", timeout=20)
            st_out = (st.stdout or "") + (st.stderr or "")
        except subprocess.TimeoutExpired:
            st_out = ""
    if "device" not in st_out or "offline" in st_out.lower():
        raise SystemExit(f"ADB_NOT_CONNECTED {st_out.strip()}")


def idle_gate() -> tuple[bool, str]:
    health_idle = False
    detail = ""
    if not HEALTH_URL:
        health_idle, detail = True, "health_skipped(no hub_health_url)"
    else:
        try:
            with urlopen(Request(HEALTH_URL, method="GET"), timeout=10) as r:
                raw = r.read().decode("utf-8", "replace")
            data = json.loads(raw)
            busy = bool(data.get("call", {}).get("busy", True))
            talk_active = bool(data.get("talk", {}).get("talk_active", False))
            health_idle = (not busy) and (not talk_active)
            detail = f"health_ok busy={busy} talk_active={talk_active}"
        except Exception as e:
            detail = f"health_error={type(e).__name__}"
            health_idle = False
    tel = adb_ok("shell", "dumpsys", "telephony.registry", timeout=40)
    states = re.findall(r"mCallState=(\d+)", tel.stdout or "")
    tel_idle = bool(states) and all(s == "0" for s in states)
    detail += f" mCallState={states or 'none'}"
    return health_idle and tel_idle, detail


def run_gate_sh() -> None:
    if GATE_SH.exists():
        r = subprocess.run(["bash", str(GATE_SH)], timeout=90, capture_output=True, text=True)
        if r.returncode != 0:
            emergency_home()
            raise SystemExit(f"IDLE_GATE_SH_BLOCKED rc={r.returncode} {(r.stdout or '')[:200]}")


def require_idle(where: str, use_sh: bool = True) -> None:
    adb_reconnect()
    if use_sh:
        run_gate_sh()
    ok, detail = idle_gate()
    log(f"idle_gate at={where} ok={ok} {detail}")
    if not ok:
        emergency_home()
        raise SystemExit(f"IDLE_GATE_BLOCKED at={where} {detail}")


def emergency_home() -> None:
    try:
        adb_ok("shell", "input", "keyevent", "KEYCODE_HOME", timeout=15)
    except Exception:
        pass


def current_focus() -> str:
    out = adb_ok("shell", "dumpsys", "window", timeout=50).stdout or ""
    lines = []
    for line in out.splitlines():
        if re.search(r"mCurrentFocus|mFocusedApp|isKeyguardShowing|mDreamingLockscreen|mWakefulness=", line):
            lines.append(line.strip())
    return " | ".join(lines[:16])


def dump_ui() -> str:
    r = adb_ok("shell", "uiautomator", "dump", "/sdcard/uidump.xml", timeout=50)
    if r.returncode != 0:
        log(f"uidump_warn rc={r.returncode} {(r.stderr or r.stdout or '')[:200]}")
    raw = adb("exec-out", "cat", "/sdcard/uidump.xml", timeout=50, text=False, check=False)
    data = raw.stdout if isinstance(raw.stdout, (bytes, bytearray)) else (raw.stdout or b"")
    if isinstance(data, str):
        data = data.encode("utf-8", "replace")
    UI_XML.write_bytes(data)
    return data.decode("utf-8", "replace")


def parse_nodes(xml: str | None = None) -> list[dict]:
    if xml is None:
        xml = UI_XML.read_text(encoding="utf-8", errors="ignore") if UI_XML.exists() else ""
    nodes = []
    for n in re.findall(r"<node [^>]+>", xml):
        def attr(k, _n=n):
            m = re.search(rf'{k}="([^"]*)"', _n)
            # uiautomator XML-escapes text (&#128591; for emoji, &#10; newline, &amp; ...)
            return html.unescape(m.group(1)) if m else ""

        b = attr("bounds")
        m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", b)
        if not m:
            continue
        x1, y1, x2, y2 = map(int, m.groups())
        nodes.append({
            "text": attr("text"),
            "desc": attr("content-desc"),
            "id": attr("resource-id"),
            "clickable": attr("clickable") == "true",
            "cls": attr("class"),
            "focused": attr("focused") == "true",
            "x": (x1 + x2) // 2,
            "y": (y1 + y2) // 2,
            "w": x2 - x1,
            "h": y2 - y1,
            "bounds": b,
        })
    return nodes


def blob_from_nodes(nodes: list[dict] | None = None) -> str:
    if nodes is None:
        nodes = parse_nodes()
    parts = []
    for n in nodes:
        if n["text"]:
            parts.append(n["text"])
        if n["desc"]:
            parts.append(n["desc"])
    return " ".join(parts)


def describe_ui(nodes: list[dict] | None = None, limit: int = 50) -> str:
    if nodes is None:
        nodes = parse_nodes()
    rows = []
    for n in nodes:
        if not (n["text"] or n["desc"] or n["id"]):
            continue
        rows.append(
            f"click={n['clickable']} T={n['text']!r} desc={n['desc']!r} id={n['id']} class={n['cls']} @{n['x']},{n['y']}"
        )
        if len(rows) >= limit:
            break
    return f"nodes={len(nodes)} shown={len(rows)}\n" + "\n".join(rows)


def find_node(how: str, field: str, val: str, nodes: list[dict] | None = None, clickable_only: bool = False):
    if nodes is None:
        nodes = parse_nodes()
    val_l = val.lower()
    hits = []
    for n in nodes:
        src = n.get(field) or ""
        ok = (src == val) if how == "exact" else (val_l in src.lower())
        if ok and (not clickable_only or n["clickable"]):
            hits.append(n)
    if not hits:
        return None
    hits.sort(key=lambda n: (0 if n["clickable"] else 1, n["w"] * n["h"]))
    return hits[0]


def find_all(how: str, field: str, val: str, nodes: list[dict] | None = None) -> list[dict]:
    if nodes is None:
        nodes = parse_nodes()
    val_l = val.lower()
    hits = []
    for n in nodes:
        src = n.get(field) or ""
        ok = (src == val) if how == "exact" else (val_l in src.lower())
        if ok:
            hits.append(n)
    return hits


def tap_xy(x: int, y: int, pause: float = 0.9) -> None:
    adb("shell", "input", "tap", str(x), str(y), timeout=20)
    time.sleep(pause)


def better_tap_target(n: dict, nodes: list[dict] | None = None) -> dict:
    if n.get("clickable"):
        return n
    if nodes is None:
        nodes = parse_nodes()
    cx, cy = n["x"], n["y"]
    hits = []
    for p in nodes:
        if not p["clickable"]:
            continue
        x1 = p["x"] - p["w"] // 2
        y1 = p["y"] - p["h"] // 2
        x2 = x1 + p["w"]
        y2 = y1 + p["h"]
        if x1 <= cx <= x2 and y1 <= cy <= y2:
            hits.append(p)
    if not hits:
        return n
    hits.sort(key=lambda p: p["w"] * p["h"])
    return hits[0]


def tap_node(n: dict, label: str, nodes: list[dict] | None = None, pause: float = 0.9) -> bool:
    t = better_tap_target(n, nodes)
    log(f"tap {label} at={t['x']},{t['y']} clickable={t['clickable']}")
    tap_xy(t["x"], t["y"], pause)
    return True


def save_restore_stayon() -> tuple[str, callable, bool]:
    cur = (adb_ok("shell", "settings", "get", "global", "stay_on_while_plugged_in", timeout=20).stdout or "").strip()
    focus = current_focus()
    was_asleep = ("mWakefulness=Asleep" in focus) or ("mWakefulness=Dozing" in focus) or ("mDreamingLockscreen=true" in focus and "mWakefulness=Awake" not in focus)
    # fallback: dumpsys power is slow; infer from keyguard/dream only if needed later
    log(f"stayon_saved value={cur} focus_wake={focus[:200]}")

    def restore():
        try:
            adb_ok("shell", "svc", "power", "stayon", "false", timeout=15)
            if cur and cur not in {"null", ""}:
                adb_ok("shell", "settings", "put", "global", "stay_on_while_plugged_in", cur, timeout=15)
            adb_ok("shell", "input", "keyevent", "KEYCODE_HOME", timeout=15)
            # Do not force sleep: leave screen as-is after Home unless we clearly woke a sleeping phone.
            log(f"stayon_restored value={cur} home=1")
        except Exception as e:
            log(f"stayon_restore_error {type(e).__name__}")

    return cur, restore, was_asleep


def unlock() -> None:
    adb_ok("shell", "svc", "power", "stayon", "true", timeout=15)
    adb_ok("shell", "input", "keyevent", "KEYCODE_WAKEUP", timeout=15)
    time.sleep(0.8)
    focus = current_focus()
    log(f"after_wakeup {focus}")
    locked = ("isKeyguardShowing=true" in focus) or ("mDreamingLockscreen=true" in focus) or ("NotificationShade" in focus)
    if locked:
        adb_ok("shell", "wm", "dismiss-keyguard", timeout=15)
        time.sleep(0.3)
        adb("shell", "input", "swipe", "540", "2000", "540", "600", "250", timeout=20)
        time.sleep(0.6)
        adb_ok("shell", "wm", "dismiss-keyguard", timeout=15)
        focus = current_focus()
        log(f"after_swipe {focus}")
        locked = ("isKeyguardShowing=true" in focus) or ("mDreamingLockscreen=true" in focus)
        if locked:
            adb_ok("shell", "input", "keyevent", "82", timeout=15)
            time.sleep(0.5)
            focus = current_focus()
            log(f"after_menu {focus}")
    dump_ui()
    blob = blob_from_nodes().lower()
    if re.search(r"enter pin|enter password|draw pattern|confirm your screen lock|pin for", blob):
        log("PIN_OR_PATTERN_PRESENT abort")
        emergency_home()
        raise SystemExit("PIN_LOCK")
    log("unlock_ok")


def is_popup_dialog(xml: str | None = None, nodes: list[dict] | None = None) -> bool:
    if xml is None and UI_XML.exists():
        xml = UI_XML.read_text(encoding="utf-8", errors="ignore")
    blob = xml or ""
    if POPUP_MARKER and POPUP_MARKER in blob:
        return True
    if nodes is None:
        try:
            nodes = parse_nodes(xml) if xml is not None else parse_nodes()
        except Exception:
            nodes = []
    return bool(POPUP_MARKER) and POPUP_MARKER.lower() in blob_from_nodes(nodes).lower()


def dismiss_popup(max_taps: int = 40) -> None:
    taps = 0
    for i in range(max_taps):
        dump_ui()
        xml = UI_XML.read_text(encoding="utf-8", errors="ignore") if UI_XML.exists() else ""
        nodes = parse_nodes(xml)
        if not is_popup_dialog(xml, nodes):
            log(f"popup_dismiss done taps={taps} i={i}")
            return
        n = find_node("exact", "text", "OK", nodes) or find_node("exact", "id", "android:id/button1", nodes)
        if not n:
            log("popup_dialog_no_ok")
            return
        taps += 1
        if taps <= 3 or taps % 5 == 0:
            log(f"popup_ok tap i={taps}")
        tap_xy(n["x"], n["y"], 0.35)
    log(f"popup_dismiss_loop_end taps={taps}")


def grep_pref(path: str, pattern: str) -> str:
    # su -c single command; keep pattern simple
    r = adb_ok("shell", "su", "-c", f"grep -F {shlex.quote(pattern)} {shlex.quote(path)}", timeout=30)
    return (r.stdout or "").replace("\r", "")


_PREF_CACHE: dict[str, str] = {}


def pref_value(path: str, name: str) -> str | None:
    if path not in _PREF_CACHE:
        _PREF_CACHE[path] = (adb_ok("shell", "su", "-c", f"cat {shlex.quote(path)}", timeout=40).stdout or "").replace("\r", "")
    raw = _PREF_CACHE[path]
    try:
        root = ET.fromstring(raw)
    except ET.ParseError:
        m = re.search(rf'name="{re.escape(name)}"(?: value="([^"]*)")?', raw)
        if not m:
            return None
        if m.group(1) is not None:
            return m.group(1)
        m2 = re.search(rf'name="{re.escape(name)}"[^>]*>([^<]*)</', raw)
        return m2.group(1) if m2 else None
    for el in root.iter():
        if el.attrib.get("name") == name:
            if "value" in el.attrib:
                return el.attrib["value"]
            return (el.text or "")
    return None


def digits_only(s: str) -> str:
    return re.sub(r"\D", "", s or "")


def normalize_number(raw: str, default_cc: str = "20") -> str:
    d = digits_only(raw)
    if raw.strip() == "--self" or raw.strip() == "self":
        raise SystemExit("internal: use resolve_target")
    if d.startswith("00"):
        d = d[2:]
    # local Egypt style 0XXXXXXXXXX (11 digits) -> 20XXXXXXXXXX
    if len(d) == 11 and d.startswith("0") and default_cc:
        d = default_cc + d[1:]
    if len(d) == 10 and default_cc and not d.startswith(default_cc):
        d = default_cc + d
    if len(d) < 8 or len(d) > 15:
        raise SystemExit(f"BAD_NUMBER {raw!r}")
    return d


def pkg_installed(pkg: str) -> bool:
    r = adb_ok("shell", "pm", "path", pkg, timeout=30)
    return "package:" in (r.stdout or "")


def read_self() -> dict:
    jid = pref_value(SELF_PREF, "registration_jid") or ""
    cc = pref_value(SELF_PREF, "cc") or "20"
    ph = pref_value(SELF_PREF, "ph") or ""
    state = pref_value(STARTUP_PREF, "registration_state") or ""
    pending = pref_value(STARTUP_PREF, "reregistration_pending") or ""
    verify = pref_value(VERIFY_PREF, "com.whatsapp.registration.VerifyPhoneNumber.verification_state") or ""
    push = pref_value(STARTUP_PREF, "push_name") or ""
    if not jid and cc and ph:
        jid = digits_only(cc) + digits_only(ph)
    jid = digits_only(jid)
    return {
        "jid": jid,
        "e164": f"+{jid}" if jid else "",
        "cc": cc,
        "ph": ph,
        "registration_state": state,
        "reregistration_pending": pending,
        "verify_state": verify,
        "push_name": push,
        "w4b_installed": pkg_installed(W4B_PKG),
        "wa_installed": pkg_installed(WA_PKG),
        "logged_in": state == "3" and (verify in {"", "0"}) and bool(jid),
    }


def am_start_quoted(cmd: str, timeout: int = 40) -> subprocess.CompletedProcess:
    # Single-string adb shell so ? & in URIs stay quoted on device sh
    return adb_ok("shell", cmd, timeout=timeout)


def abort_if_verify(nodes: list[dict] | None = None, focus: str = "") -> None:
    if nodes is None:
        nodes = parse_nodes()
    blob = blob_from_nodes(nodes)
    focus_l = (focus or "").lower()
    if "registration" in focus_l or "verifyphone" in focus_l or "registerphone" in focus_l:
        log(f"VERIFY_SCREEN focus={focus}")
        emergency_home()
        raise SystemExit("WA_NOT_LOGGED_IN verify_activity")
    # Avoid flagging normal chats that mention a number. Require obvious signup UI.
    if VERIFY_RE.search(blob) and (
        find_node("contains", "id", "registration", nodes)
        or find_node("contains", "text", "Enter your phone number", nodes)
        or find_node("contains", "text", "Verify your", nodes)
        or find_node("contains", "text", "Waiting to automatically detect", nodes)
    ):
        log("VERIFY_SCREEN ui\n" + describe_ui(nodes, 30))
        emergency_home()
        raise SystemExit("WA_NOT_LOGGED_IN verify_ui")


def is_voice_control(n: dict) -> bool:
    blob = f"{n.get('id','')} {n.get('desc','')} {n.get('text','')}".lower()
    if "voice_note" in blob or "voice message" in blob:
        return True
    if re.search(r"\b(record|microphone|mic)\b", blob) and "send" not in (n.get("desc") or "").lower():
        return True
    return False


def looks_like_real_send(n: dict) -> bool:
    if not n or is_voice_control(n):
        return False
    rid = (n.get("id") or "")
    desc = (n.get("desc") or "").strip()
    text = (n.get("text") or "").strip()
    if rid in {"com.whatsapp:id/send", "com.whatsapp:id/send_btn", "com.whatsapp:id/send_media"}:
        return True
    if SEND_DESC.search(desc) or SEND_DESC.search(text):
        return True
    # Wrappers like send_container / conversation_entry_action_button often hold the MIC.
    # Only accept them when the visible label is Send.
    return False


def find_send_button(nodes: list[dict] | None = None):
    if nodes is None:
        nodes = parse_nodes()
    for rid in SEND_IDS:
        n = find_node("exact", "id", rid, nodes)
        if n and looks_like_real_send(n):
            return n, rid
    for n in nodes:
        if looks_like_real_send(n) and (SEND_DESC.search((n.get("desc") or "").strip()) or SEND_DESC.search((n.get("text") or "").strip()) or "send" in (n.get("id") or "").lower()):
            return n, n.get("desc") or n.get("text") or n.get("id")
    return None, None


def conversation_ready(nodes: list[dict] | None = None) -> bool:
    if nodes is None:
        nodes = parse_nodes()
    ids = " ".join(n["id"] for n in nodes)
    if "com.whatsapp:id/entry" in ids or "com.whatsapp:id/conversation_entry" in ids:
        return True
    if "com.whatsapp:id/send" in ids:
        return True
    focus = current_focus()
    return "Conversation" in focus or "com.whatsapp.conversation" in focus.lower()


def message_visible(token: str, nodes: list[dict] | None = None) -> list[dict]:
    if nodes is None:
        nodes = parse_nodes()
    norm = lambda x: re.sub(r"\s+", " ", x or "").strip()  # noqa: E731
    tok = norm(token)
    if not tok:
        return []
    hits = []
    for n in nodes:
        blob = norm(f"{n['text']} {n['desc']}")
        if tok in blob:
            hits.append(n)
    return hits


def status_sig(nodes: list[dict]) -> list[str]:
    """Descs of every com.whatsapp:id/status tick node on screen (Sent/Delivered/Read/Seen/Pending)."""
    return [n["desc"] for n in sorted(nodes, key=lambda n: n["y"]) if n["id"].endswith(":id/status")]


def bottom_status(nodes: list[dict]) -> str:
    sig = status_sig(nodes)
    return sig[-1] if sig else ""


def nearby_status(hits: list[dict], nodes: list[dict]) -> str:
    """Look at status/tick nodes near the message bubble."""
    if not hits:
        return ""
    # Prefer the last (newest) hit
    h = max(hits, key=lambda n: n["y"])
    ref_y = h["y"] + h["h"] // 2  # tick sits at the bubble's bottom edge; long bubbles have a far-away centre
    scores = []
    for n in nodes:
        blob = f"{n['text']} {n['desc']} {n['id']}"
        if not (TICK_RE.search(blob) or PENDING_RE.search(blob) or "status" in n["id"] or "tick" in n["id"]):
            continue
        dy = abs(n["y"] - ref_y)
        dx = abs(n["x"] - h["x"])
        if dy < 180:
            scores.append((dy + dx * 0.2, blob.strip()))
    # Also collect any tick-like content-desc on the whole page if near bottom
    if not scores:
        for n in nodes:
            blob = f"{n['desc']} {n['text']}"
            if TICK_RE.search(blob) or PENDING_RE.search(blob):
                scores.append((abs(n["y"] - h["y"]), blob.strip()))
    if not scores:
        return ""
    scores.sort()
    return scores[0][1]


def wait_for_sent(token: str, timeout: float = 90.0, baseline: list[str] | None = None) -> dict:
    """Poll conversation UI for the message and a sent/delivered/read tick."""
    t0 = time.time()
    last_status = ""
    last_desc = ""
    last_good_ui = ""
    seen = False
    ever_seen = False
    while time.time() - t0 < timeout:
        dump_ui()
        if is_popup_dialog():
            log("wait_sent popup_popup dismissing")
            dismiss_popup()
            continue
        nodes = parse_nodes()
        hits = message_visible(token, nodes)
        seen = bool(hits)
        status = nearby_status(hits, nodes) if hits else ""
        if not hits and baseline is not None:
            # Token not found (long text, emoji, RTL...). Fall back to the newest tick node on
            # com.whatsapp:id/status, but only if the set of ticks changed since before we tapped Send.
            sig = status_sig(nodes)
            if sig and sig != baseline:
                seen = True
                status = sig[-1]
                log(f"wait_sent token_miss fallback bottom_status={status!r}")
        last_status = status or last_status
        last_desc = describe_ui(nodes, 40)
        if seen:
            ever_seen = True
            last_good_ui = last_desc
        log(f"wait_sent seen={seen} status={status!r} elapsed={int(time.time()-t0)}s")
        if seen and status and TICK_RE.search(status) and not PENDING_RE.search(status):
            return {"ok": True, "seen": True, "status": status, "ui": last_good_ui or last_desc}
        time.sleep(5)
    return {"ok": ever_seen, "seen": ever_seen, "status": last_status or "no-tick-yet", "ui": last_good_ui or last_desc}


def telegram_in_front(focus: str | None = None) -> bool:
    focus = focus if focus is not None else current_focus()
    return "org.telegram" in (focus or "")


def yield_if_telegram(where: str, focus: str | None = None) -> None:
    if telegram_in_front(focus):
        log(f"TELEGRAM_YIELD at={where}")
        raise SystemExit("TELEGRAM_YIELD")


def tap_continue_if_needed(nodes: list[dict]) -> bool:
    # Never treat the conversation composer as a Continue button.
    # The entry hint is exactly "Message" and is clickable.
    if conversation_ready(nodes):
        return False
    for label in ("Continue", "CONTINUE", "Open chat", "Open Chat", "Message", "Chat", "موافق", "متابعة", "افتح"):
        n = find_node("exact", "text", label, nodes) or find_node("exact", "desc", label, nodes)
        if not n or not n["clickable"]:
            continue
        rid = n.get("id") or ""
        cls = n.get("cls") or ""
        if rid.endswith("/entry") or cls.endswith("EditText") or "input_layout" in rid:
            continue
        tap_node(n, f"continue {label}", nodes, 1.2)
        return True
    # wa.me interstitial sometimes uses a green button with id
    for rid in ("com.whatsapp:id/funnel_next", "com.whatsapp:id/next_btn", "com.whatsapp:id/submit"):
        n = find_node("exact", "id", rid, nodes)
        if n:
            tap_node(n, f"continue {rid}", nodes, 1.2)
            return True
    return False


def leave_contact_info_if_needed(focus: str, nodes: list[dict]) -> bool:
    if "ContactInfoActivity" not in (focus or "") and "chatinfo" not in (focus or "").lower():
        return False
    back = (
        find_node("exact", "desc", "Back", nodes)
        or find_node("contains", "id", "wds_toolbar_nav_button", nodes)
        or find_node("exact", "id", "com.whatsapp:id/whatsapp_toolbar_home", nodes)
    )
    if back:
        tap_node(back, "back_from_contact_info", nodes, 1.0)
        return True
    adb_ok("shell", "input", "keyevent", "KEYCODE_BACK", timeout=15)
    time.sleep(0.8)
    log("back_from_contact_info keyevent")
    return True


def pick_contact_if_needed(target: str, is_self: bool, nodes: list[dict]) -> bool:
    """If a contact/share picker is up, select only the intended target.

    Must not run inside an already-open conversation — the chat header also
    contains contact ids and a 'Message yourself' label.
    """
    if conversation_ready(nodes):
        return False
    blob = blob_from_nodes(nodes).lower()
    ids = " ".join(n["id"] for n in nodes).lower()
    pickerish = (
        "contactpicker" in ids
        or "contact_picker" in ids
        or "com.whatsapp:id/search_view" in ids
        or "com.whatsapp:id/menuitem_search" in ids
        or "choose contact" in blob
        or "send to" in blob
        or "select contact" in blob
        or "اختار" in blob
    )
    if not pickerish:
        return False
    # Search box
    search = (
        find_node("contains", "id", "search_src_text", nodes)
        or find_node("contains", "id", "search_view", nodes)
        or find_node("contains", "id", "search_input", nodes)
        or find_node("exact", "id", "com.whatsapp:id/menuitem_search", nodes)
    )
    query = target if not is_self else target
    if search:
        require_idle("picker_search", use_sh=False)
        tap_node(search, "search", nodes, 0.8)
        # If we tapped the search icon, a field may appear
        time.sleep(0.5)
        # Type digits only (safe for `input text`)
        adb_ok("shell", "input", "text", query, timeout=20)
        time.sleep(1.2)
        dump_ui()
        nodes = parse_nodes()
    # Tap a row that mentions the exact target number, or "Message yourself" when is_self
    candidates = []
    for n in nodes:
        blobn = f"{n['text']} {n['desc']}"
        digits = digits_only(blobn)
        if is_self and SELF_LABEL_RE.search(blobn):
            candidates.append((0, n, "self-label"))
        elif target in digits or digits.endswith(target[-9:]):
            # require a substantial match, not a different number that happens to overlap
            if target in digits_only(blobn) or (len(digits) >= 9 and digits.endswith(target[-9:]) and abs(len(digits) - len(target)) <= 2):
                candidates.append((1, n, f"digits={digits}"))
    if not candidates:
        log("picker_no_safe_target\n" + describe_ui(nodes, 40))
        return False
    candidates.sort(key=lambda c: (c[0], 0 if c[1]["clickable"] else 1))
    _, n, why = candidates[0]
    require_idle("picker_tap", use_sh=True)
    tap_node(n, f"picker {why}", nodes, 1.2)
    return True


def go_home() -> None:
    adb_ok("shell", "input", "keyevent", "KEYCODE_HOME", timeout=15)
    time.sleep(0.4)


def setup_phone() -> callable:
    require_idle("setup_start", use_sh=True)
    _, restore, _ = save_restore_stayon()
    unlock()
    dismiss_popup()
    return restore


def send_text(target: str, text: str, is_self: bool) -> dict:
    if not text or not text.strip():
        raise SystemExit("EMPTY_TEXT")
    # Unique-enough token to find in the conversation (full text if short)
    token = text.strip()
    if len(token) > 80:
        token = token[:80]
    restore = setup_phone()
    result = {"ok": False, "seen": False, "status": "", "ui": ""}
    try:
        require_idle("before_text_intent", use_sh=True)
        url = "https://wa.me/" + target + "?text=" + urllib.parse.quote(text, safe="")
        cmd = "am start -a android.intent.action.VIEW -d " + shlex.quote(url) + " -p " + WA_PKG
        r = am_start_quoted(cmd)
        log(f"am_view rc={r.returncode} out={(r.stdout or '')[:200]!r} err={(r.stderr or '')[:200]!r}")
        time.sleep(2.0)
        # Fallback SEND text/plain + jid
        focus = current_focus()
        log(f"after_view_focus {focus}")
        if "com.whatsapp" not in focus:
            cmd2 = (
                "am start -a android.intent.action.SEND -t text/plain "
                "--es android.intent.extra.TEXT " + shlex.quote(text) + " "
                "--es jid " + shlex.quote(target + "@s.whatsapp.net") + " "
                "-p " + WA_PKG
            )
            r2 = am_start_quoted(cmd2)
            log(f"am_send_text rc={r2.returncode} out={(r2.stdout or '')[:200]!r}")
            time.sleep(2.0)

        for step in range(10):
            require_idle(f"text_ui_{step}", use_sh=(step in (0, 3, 7)))
            focus = current_focus()
            if POPUP_MARKER and POPUP_MARKER in focus:
                dismiss_popup()
                continue
            dump_ui()
            nodes = parse_nodes()
            abort_if_verify(nodes, focus)
            log(f"text_ui step={step} focus={focus}\n" + describe_ui(nodes, 50))
            if leave_contact_info_if_needed(focus, nodes):
                time.sleep(1.0)
                continue
            if "com.whatsapp" not in focus:
                log("left_whatsapp_reissue_intent")
                go_home()
                time.sleep(0.5)
                url = "https://wa.me/" + target + "?text=" + urllib.parse.quote(text, safe="")
                am_start_quoted("am start -a android.intent.action.VIEW -d " + shlex.quote(url) + " -p " + WA_PKG)
                time.sleep(2.0)
                continue
            send_btn, how = find_send_button(nodes)
            if send_btn and conversation_ready(nodes):
                require_idle("before_tap_send_text", use_sh=True)
                tap_node(send_btn, f"send via {how}", nodes, 1.0)
                time.sleep(1.5)
                result = wait_for_sent(token, timeout=90, baseline=status_sig(nodes))
                return result
            if tap_continue_if_needed(nodes):
                time.sleep(1.0)
                continue
            if pick_contact_if_needed(target, is_self, nodes):
                time.sleep(1.2)
                continue
            send_btn, how = find_send_button(nodes)
            # If text was not prefilled, we still try send only when the entry holds our text
            if send_btn:
                require_idle("before_tap_send_text", use_sh=True)
                tap_node(send_btn, f"send via {how}", nodes, 1.0)
                time.sleep(1.5)
                result = wait_for_sent(token, timeout=90, baseline=status_sig(nodes))
                return result
            if conversation_ready(nodes) and not send_btn:
                # Prefill may have failed; try sharing intent then, or paste into entry
                entry = find_node("contains", "id", "entry", nodes)
                if entry:
                    log("prefill_missing trying SEND fallback then re-check")
                    cmd2 = (
                        "am start -a android.intent.action.SEND -t text/plain "
                        "--es android.intent.extra.TEXT " + shlex.quote(text) + " "
                        "--es jid " + shlex.quote(target + "@s.whatsapp.net") + " "
                        "-p " + WA_PKG
                    )
                    am_start_quoted(cmd2)
                    time.sleep(2.0)
                    continue
            time.sleep(1.0)
        dump_ui()
        result = {"ok": False, "seen": False, "status": "NO_SEND_BUTTON", "ui": describe_ui(limit=40)}
        return result
    except Exception as e:
        log(f"send_text_error {type(e).__name__}: {e}")
        raise
    finally:
        try:
            require_idle("after_text_home", use_sh=True)
            go_home()
            restore()
        except Exception as e:
            log(f"text_cleanup_error {type(e).__name__}: {e}")
            try:
                go_home()
                restore()
            except Exception:
                emergency_home()


def media_uri_for(remote_path: str, display_name: str) -> str | None:
    # Scan, then query MediaStore. `adb shell content query --where` must be a
    # single device-shell string or the quotes around the filename get eaten.
    file_uri = "file://" + remote_path
    am_start_quoted(
        "am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d " + shlex.quote(file_uri)
    )
    adb_ok(
        "shell",
        "content call --uri content://media/external/file --method scan_file --arg "
        + shlex.quote(remote_path),
        timeout=30,
    )
    time.sleep(1.5)
    encoded = urllib.parse.quote(f"primary:Download/{display_name}", safe="")
    candidates = []
    for uri_base in (
        "content://media/external/file",
        "content://media/external/downloads",
    ):
        where = "_display_name=" + "'" + display_name.replace("'", "") + "'"
        cmd = (
            "content query --uri " + shlex.quote(uri_base)
            + " --projection _id:_display_name:_data --where " + shlex.quote(where)
        )
        q = adb_ok("shell", cmd, timeout=30)
        out = (q.stdout or "") + (q.stderr or "")
        log(f"media_query {uri_base} {(out or '')[:400]!r}")
        # If the where clause is rejected, fall back to a full list and filter.
        if "Error" in out or "Exception" in out or not re.search(r"_id=(\d+)", out):
            q2 = adb_ok(
                "shell",
                "content query --uri " + shlex.quote(uri_base) + " --projection _id:_display_name:_data",
                timeout=40,
            )
            out = (q2.stdout or "") + (q2.stderr or "")
            log(f"media_query_all {uri_base} rows_len={len(out)}")
        for block in re.split(r"\n(?=Row:)", out):
            if display_name not in block and remote_path not in block:
                continue
            m = re.search(r"_id=(\d+)", block)
            if m:
                candidates.append(f"{uri_base}/{m.group(1)}")
    # DocumentsContract URI often works on Android 15 even when MediaStore query is fussy
    candidates.append("content://com.android.externalstorage.documents/document/" + encoded)
    # Also try raw path-style document id
    candidates.append(
        "content://com.android.externalstorage.documents/document/"
        + urllib.parse.quote("primary:" + remote_path.replace("/sdcard/", "").replace("/storage/emulated/0/", ""), safe="")
    )
    # Prefer a real MediaStore id if we found one
    for c in candidates:
        if "/file/" in c or "/downloads/" in c:
            log(f"media_uri_pick {c}")
            return c
    log(f"media_uri_fallback {candidates[-2] if len(candidates)>=2 else candidates}")
    return candidates[-2] if len(candidates) >= 2 else (candidates[0] if candidates else None)


def pdf_preview_visible(nodes: list[dict], display: str) -> bool:
    name = display.lower()
    stem = Path(display).stem.lower()
    blob = blob_from_nodes(nodes).lower()
    ids = " ".join(n["id"] for n in nodes).lower()
    if name in blob or (stem and stem in blob and "pdf" in blob):
        return True
    if any(s in ids for s in ("media_preview", "caption", "send_media", "document_info", "mediaview", "mediapreview")):
        return True
    # A real Send button plus no chat entry/mic is a share/preview composer
    send_btn, _ = find_send_button(nodes)
    entry = find_node("exact", "id", "com.whatsapp:id/entry", nodes)
    voice = any(is_voice_control(n) for n in nodes)
    if send_btn and not entry and not voice:
        return True
    return False


def cancel_voice_if_needed(nodes: list[dict]) -> bool:
    """Cancel only an in-progress recording. The idle mic button's content-desc
    also mentions 'slide left to cancel' / 'release to send' and must be ignored."""
    ids = " ".join(n.get("id") or "" for n in nodes).lower()
    texts = " ".join(n.get("text") or "" for n in nodes).lower()
    recording_ids = (
        "voice_note_slide_to_cancel",
        "voice_note_info",
        "voice_note_flash",
        "recording_time",
        "voice_cancel",
        "voice_note_remaining",
    )
    if not any(s in ids for s in recording_ids) and not re.search(r"slide (left )?to cancel", texts):
        return False
    # The idle voice_note_btn desc is not enough on its own
    log("voice_note_cancel real_recording")
    adb_ok("shell", "input", "swipe", "997", "2267", "200", "2267", "300", timeout=15)
    time.sleep(0.5)
    adb_ok("shell", "input", "keyevent", "KEYCODE_BACK", timeout=15)
    time.sleep(0.5)
    return True


def attach_document_from_chat(display: str) -> bool:
    """From an open conversation, Attach -> Document -> pick the file in Downloads."""
    dump_ui()
    nodes = parse_nodes()
    if cancel_voice_if_needed(nodes):
        dump_ui()
        nodes = parse_nodes()
    attach = (
        find_node("exact", "id", "com.whatsapp:id/input_attach_button", nodes)
        or find_node("exact", "desc", "Attach", nodes)
        or find_node("exact", "desc", "مرفق", nodes)
    )
    if not attach:
        log("attach_button_missing\n" + describe_ui(nodes, 40))
        return False
    require_idle("pdf_attach", use_sh=True)
    tap_node(attach, "attach", nodes, 1.3)
    dump_ui()
    nodes = parse_nodes()
    log("attach_tray\n" + describe_ui(nodes, 50))
    doc = (
        find_node("exact", "id", "com.whatsapp:id/pickfiletype_document", nodes)
        or find_node("contains", "id", "pickfiletype_document", nodes)
        or find_node("exact", "text", "Document", nodes)
        or find_node("exact", "desc", "Document", nodes)
        or find_node("exact", "text", "Documents", nodes)
        or find_node("exact", "text", "مستند", nodes)
        or find_node("exact", "desc", "مستند", nodes)
    )
    if not doc:
        log("attach_tray_no_document")
        return False
    require_idle("pdf_attach_document", use_sh=True)
    tap_node(doc, "attach_document", nodes, 1.8)
    stem = Path(display).stem
    saw_downloads = False
    for i in range(10):
        dump_ui()
        nodes = parse_nodes()
        focus = current_focus()
        log(f"file_picker i={i} focus={focus}\n" + describe_ui(nodes, 50))
        # Permission prompts
        allow = (
            find_node("exact", "text", "Allow", nodes)
            or find_node("exact", "text", "ALLOW", nodes)
            or find_node("exact", "text", "While using the app", nodes)
            or find_node("contains", "text", "Allow access", nodes)
            or find_node("exact", "text", "السماح", nodes)
        )
        if allow:
            tap_node(allow, "allow_files", nodes, 1.2)
            continue
        hit = (
            find_node("exact", "text", display, nodes)
            or find_node("contains", "text", display, nodes)
            or find_node("contains", "desc", display, nodes)
            or find_node("exact", "text", stem, nodes)
        )
        if hit:
            require_idle("pdf_pick_file", use_sh=True)
            tap_node(hit, f"pick_pdf {display}", nodes, 1.6)
            return True
        # WhatsApp's own DocumentPicker often shows "No documents found"
        # plus a "Browse documents" row that opens the system file picker.
        browse = (
            find_node("exact", "id", "com.whatsapp:id/browseOtherDocs", nodes)
            or find_node("exact", "text", "Browse documents", nodes)
            or find_node("contains", "text", "Browse documents", nodes)
            or find_node("exact", "text", "تصفح المستندات", nodes)
        )
        if browse:
            require_idle("pdf_browse_docs", use_sh=True)
            tap_node(browse, "browse_documents", nodes, 1.6)
            continue
        # Open the roots drawer, then Downloads
        roots = (
            find_node("exact", "desc", "Show roots", nodes)
            or find_node("contains", "desc", "Show roots", nodes)
            or find_node("exact", "desc", "Open navigation drawer", nodes)
            or find_node("contains", "desc", "navigation drawer", nodes)
        )
        dl = (
            find_node("exact", "text", "Downloads", nodes)
            or find_node("exact", "desc", "Downloads", nodes)
            or find_node("exact", "text", "Download", nodes)
            or find_node("exact", "text", "التنزيلات", nodes)
        )
        if dl and not (hit):
            tap_node(dl, "downloads_folder", nodes, 1.3)
            saw_downloads = True
            continue
        if roots and i < 4 and not saw_downloads:
            tap_node(roots, "show_roots", nodes, 1.0)
            continue
        time.sleep(1.0)
    log("file_picker_no_target")
    return False


def send_pdf(target: str, local_path: str, is_self: bool) -> dict:

    src = Path(local_path)
    if not src.is_file():
        raise SystemExit(f"PDF_NOT_FOUND {local_path}")
    display = "wacr_self_test.pdf" if is_self else f"wacr_send_{digits_only(target)[-6:]}.pdf"
    # keep extension from source if not pdf-named
    if src.suffix.lower() == ".pdf" and not is_self:
        display = f"wacr_send_{digits_only(target)[-6:]}{src.suffix.lower()}"
    remote = f"/sdcard/Download/{display}"
    token = display  # filename usually appears in the document bubble
    restore = setup_phone()
    result = {"ok": False, "seen": False, "status": "", "ui": ""}
    try:
        require_idle("before_pdf_push", use_sh=True)
        r = subprocess.run(
            [ADB_BIN, "-s", DEVICE, "push", str(src), remote],
            timeout=60,
            capture_output=True,
            text=True,
        )
        log(f"adb_push rc={r.returncode} {(r.stdout or '')[:200]!r} {(r.stderr or '')[:200]!r}")
        if r.returncode != 0:
            raise SystemExit("PDF_PUSH_FAILED")
        uri = media_uri_for(remote, display)
        log(f"media_uri {uri}")
        if not uri:
            raise SystemExit("PDF_MEDIASTORE_URI_FAILED")
        require_idle("before_pdf_intent", use_sh=True)
        cmd = (
            "am start -a android.intent.action.SEND -t application/pdf "
            "--eu android.intent.extra.STREAM " + shlex.quote(uri) + " "
            "--grant-read-uri-permission "
            "--es jid " + shlex.quote(target + "@s.whatsapp.net") + " "
            "-p " + WA_PKG
        )
        r2 = am_start_quoted(cmd)
        log(f"am_send_pdf rc={r2.returncode} out={(r2.stdout or '')[:300]!r} err={(r2.stderr or '')[:300]!r}")
        time.sleep(2.0)

        for step in range(12):
            require_idle(f"pdf_ui_{step}", use_sh=(step in (0, 3, 7)))
            focus = current_focus()
            yield_if_telegram(f"pdf_ui_{step}", focus)
            if POPUP_MARKER and POPUP_MARKER in focus:
                dismiss_popup()
                continue
            dump_ui()
            nodes = parse_nodes()
            abort_if_verify(nodes, focus)
            log(f"pdf_ui step={step} focus={focus}\n" + describe_ui(nodes, 50))
            if cancel_voice_if_needed(nodes):
                time.sleep(0.8)
                continue
            if leave_contact_info_if_needed(focus, nodes):
                time.sleep(1.0)
                continue
            if tap_continue_if_needed(nodes):
                time.sleep(1.0)
                continue
            if pick_contact_if_needed(target, is_self, nodes):
                time.sleep(1.2)
                continue
            # Only tap Send when this is a real Send button on a document preview
            # (never the chat-row mic wrapped in send_container).
            send_btn, how = find_send_button(nodes)
            if send_btn and looks_like_real_send(send_btn) and pdf_preview_visible(nodes, display):
                require_idle("before_tap_send_pdf", use_sh=True)
                tap_node(send_btn, f"send pdf via {how}", nodes, 1.0)
                time.sleep(2.0)
                result = wait_for_sent(token, timeout=120, baseline=status_sig(nodes))
                return result
            # SEND+jid often opens the self chat with no attachment. Use Attach > Document.
            if conversation_ready(nodes) and not pdf_preview_visible(nodes, display):
                log("pdf_no_preview_try_attach")
                if attach_document_from_chat(display):
                    time.sleep(1.5)
                    continue
            if "com.whatsapp" not in focus and "documentsui" not in focus.lower() and "files" not in focus.lower():
                log("left_whatsapp_open_self_chat")
                go_home()
                time.sleep(0.5)
                url = "https://wa.me/" + target
                am_start_quoted("am start -a android.intent.action.VIEW -d " + shlex.quote(url) + " -p " + WA_PKG)
                time.sleep(2.0)
                continue
            time.sleep(1.0)
        dump_ui()
        result = {"ok": False, "seen": False, "status": "NO_SEND_BUTTON", "ui": describe_ui(limit=40)}
        return result
    except Exception as e:
        log(f"send_pdf_error {type(e).__name__}: {e}")
        raise
    finally:
        try:
            if telegram_in_front():
                log("pdf_cleanup_skip_home telegram_in_front")
                restore()
            else:
                require_idle("after_pdf_home", use_sh=True)
                go_home()
                restore()
        except Exception as e:
            log(f"pdf_cleanup_error {type(e).__name__}: {e}")
            try:
                if not telegram_in_front():
                    go_home()
                restore()
            except Exception:
                if not telegram_in_front():
                    emergency_home()


def cmd_who() -> int:
    info = read_self()
    # Do not dump prefs; print the account facts the caller needs.
    print("wa_installed=" + str(info["wa_installed"]))
    print("w4b_installed=" + str(info["w4b_installed"]))
    print("number=" + info["e164"])
    print("jid=" + info["jid"])
    print("registration_state=" + info["registration_state"])
    print("verify_state=" + info["verify_state"])
    print("reregistration_pending=" + info["reregistration_pending"])
    print("logged_in=" + str(info["logged_in"]))
    print("push_name=" + info["push_name"])
    log(f"who number={info['e164']} logged_in={info['logged_in']} w4b={info['w4b_installed']}")
    return 0 if info["jid"] else 1


SELF_WORDS = {"--self", "self", "me"}


def resolve_target(raw_target: str | None, self_flag: bool = False) -> tuple[str, bool, dict]:
    """Return (digits, is_self, account_info). Raises SystemExit with a short code."""
    info = read_self()
    if not info["jid"]:
        raise SystemExit("NO_SELF_JID")
    is_self = bool(
        self_flag
        or (raw_target in SELF_WORDS)
        or (raw_target in {info["jid"], info["e164"], info["ph"], "0" + (info["ph"] or "")})
    )
    if is_self:
        return info["jid"], True, info
    if not raw_target:
        raise SystemExit("NEED_TARGET or pass --self / self")
    target = normalize_number(raw_target, default_cc=info["cc"] or "20")
    allowed = [digits_only(x) for x in CFG.get("allowed_targets") or []]
    if allowed and target not in allowed:
        raise SystemExit("TARGET_NOT_ALLOWED (not in allowed_targets in config.json)")
    return target, False, info


def _gap_file() -> Path:
    return STATE_DIR / "last_send.txt"


def enforce_send_gap() -> None:
    """Refuse to start a send sooner than min_send_gap_s after the previous one.
    WhatsApp restricted this account twice for automated use: send slowly."""
    gap = float(CFG.get("min_send_gap_s", 90))
    f = _gap_file()
    try:
        last = float(f.read_text().strip())
    except Exception:
        last = 0.0
    wait = last + gap - time.time()
    if wait > 0:
        raise SystemExit(f"SEND_TOO_SOON retry_in={int(wait) + 1}s (min_send_gap_s={int(gap)})")


def stamp_send() -> None:
    STATE_DIR.mkdir(parents=True, exist_ok=True)
    _gap_file().write_text(str(time.time()))


def delivered_from(result: dict) -> bool:
    st = result.get("status") or ""
    return bool(result.get("ok") and TICK_RE.search(st) and not PENDING_RE.search(st))


def run_text(raw_target: str | None, text: str, self_flag: bool = False) -> dict:
    adb_reconnect()
    target, is_self, info = resolve_target(raw_target, self_flag)
    log(f"start cmd=text target={target} self={is_self} account={info['e164']} logged_in={info['logged_in']}")
    enforce_send_gap()
    stamp_send()
    result = send_text(target, text, is_self)
    result.update(target=target, is_self=is_self, delivered=delivered_from(result))
    log(f"done cmd=text target={target} ok={result['ok']} seen={result['seen']} status={result['status']!r}")
    return result


def run_pdf(raw_target: str | None, path: str, self_flag: bool = False) -> dict:
    adb_reconnect()
    target, is_self, info = resolve_target(raw_target, self_flag)
    log(f"start cmd=pdf target={target} self={is_self} account={info['e164']} logged_in={info['logged_in']}")
    enforce_send_gap()
    stamp_send()
    result = send_pdf(target, path, is_self)
    result.update(target=target, is_self=is_self, delivered=delivered_from(result))
    log(f"done cmd=pdf target={target} ok={result['ok']} seen={result['seen']} status={result['status']!r}")
    return result


def main(argv: list[str] | None = None) -> int:
    """Legacy send.py CLI (human-readable RESULT lines on stdout)."""
    p = argparse.ArgumentParser(description="Send via the WhatsApp Android app")
    sub = p.add_subparsers(dest="cmd", required=True)
    sub.add_parser("who", help="Print the phone's WhatsApp registered number")
    pt = sub.add_parser("text", help="Send a text")
    pt.add_argument("--self", action="store_true", help="Send to the phone's own WhatsApp number")
    pt.add_argument("target", nargs="?", default=None, help="International digits, or the word self")
    pt.add_argument("message", help="UTF-8 text, including Arabic")
    pp_ = sub.add_parser("pdf", help="Send a PDF (document attachment)")
    pp_.add_argument("--self", action="store_true", help="Send to the phone's own WhatsApp number")
    pp_.add_argument("target", nargs="?", default=None, help="International digits, or the word self")
    pp_.add_argument("file", help="Local path to a PDF on this machine")
    args = p.parse_args(argv)

    adb_reconnect()
    if args.cmd == "who":
        return cmd_who()
    if args.cmd == "text":
        result = run_text(args.target, args.message, args.self)
    else:
        result = run_pdf(args.target, args.file, args.self)

    print("RESULT ok={ok} seen={seen} status={status}".format(**{k: result[k] for k in ("ok", "seen", "status")}))
    if result.get("ui"):
        print("UI_PROOF_BEGIN")
        print(result["ui"])
        print("UI_PROOF_END")
    return 0 if result.get("ok") else 2


def cli() -> None:
    try:
        sys.exit(main())
    except SystemExit as e:
        code = e.code
        if code not in (0, None):
            try:
                log(f"exit {e}")
            except Exception:
                pass
        raise
    except Exception as e:
        try:
            log(f"crash {type(e).__name__}: {e}")
            emergency_home()
        except Exception:
            pass
        raise
