"""Parse the WhatsApp Android chat list from a uiautomator dump (list-only; never opens a chat)."""
from __future__ import annotations

import re
from xml.etree import ElementTree as ET

PFX = "com.whatsapp:id/"


def _rid(n: ET.Element) -> str:
    r = n.attrib.get("resource-id", "")
    return r[len(PFX):] if r.startswith(PFX) else r


def parse(xml: str) -> dict:
    """Return the wacdp scrape_chat_list shape: {ok, title, chats:[{who,preview,unread,muted,time}]}
    or {error: ...}. Rows are 'contact_row_container' nodes."""
    try:
        root = ET.fromstring(xml)
    except ET.ParseError as e:
        return {"error": "bad_xml", "detail": str(e)[:120]}
    ids = {_rid(n) for n in root.iter("node")}
    if not ids & {"conversations_row_contact_name", "conversation_list_view_host", "conversations_coordinator_layout"}:
        blob = " ".join((n.attrib.get("text", "") + " " + n.attrib.get("content-desc", "")) for n in root.iter("node"))
        if re.search(r"verify your|enter your phone|agree and continue|welcome to whatsapp", blob, re.I):
            return {"error": "not_logged_in", "sample": blob[:200]}
        return {"error": "no_chat_list", "sample": blob[:200]}
    chats, seen = [], set()
    for row in root.iter("node"):
        if _rid(row) != "contact_row_container":
            continue
        f: dict[str, ET.Element] = {}
        desc_blob = []
        for d in row.iter("node"):
            r = _rid(d)
            if r and r not in f:
                f[r] = d
            desc_blob.append((r, d.attrib.get("content-desc", "")))
        name = f.get("conversations_row_contact_name")
        who = (name.attrib.get("text", "") if name is not None else "").strip()
        if not who or who in seen:
            continue
        seen.add(who)
        preview = f["single_msg_tv"].attrib.get("text", "") if "single_msg_tv" in f else ""
        date = f["conversations_row_date"].attrib.get("text", "") if "conversations_row_date" in f else ""
        unread = 0
        cnt = f.get("conversations_row_message_count")
        if cnt is not None:
            m = re.search(r"(\d+)", cnt.attrib.get("content-desc", "") or cnt.attrib.get("text", ""))
            unread = int(m.group(1)) if m else 1
        muted = any("mute" in r.lower() for r in f) or any(re.search(r"\bmuted\b", d, re.I) for _, d in desc_blob)
        chats.append({"who": who, "preview": preview[:280], "unread": unread, "muted": muted, "time": date})
        if len(chats) >= 80:
            break
    return {"ok": True, "title": "WhatsApp", "chats": chats}
