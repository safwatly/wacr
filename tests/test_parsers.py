"""Offline parser tests on synthetic fixtures (no phone needed):  python3 -m unittest discover -s tests"""
import os
import sys
import unittest
from pathlib import Path

os.environ.setdefault("WACR_ADB", "192.0.2.1:5555")
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from wacr import chatlist, notifications  # noqa: E402

FX = Path(__file__).parent / "fixtures"


class Notif(unittest.TestCase):
    def test_parse(self):
        chats = notifications.parse((FX / "notification_sample.txt").read_text(encoding="utf-8"))
        self.assertEqual([c["who"] for c in chats], ["Alice Example", "Team Chat"])  # summary + other pkg skipped
        a, g = chats
        self.assertEqual(a["unread"], 2)
        self.assertFalse(a["group"])
        self.assertEqual(a["preview"], "see you, ok?")  # comma inside text kept
        self.assertEqual(a["last_time"], 1700000005000)
        self.assertTrue(g["group"])
        self.assertEqual(g["preview"], "Bob: lunch?")
        self.assertEqual(notifications.wacdp_chats(chats)[0], {"who": "Alice Example", "preview": "see you, ok?", "unread": 2, "muted": False})

    def test_key_with_wrapped_tag(self):
        a = notifications.parse((FX / "notification_sample.txt").read_text(encoding="utf-8"))[0]
        self.assertTrue(a["key"].startswith("0|com.whatsapp|1|TAGAAAA="))


class ChatList(unittest.TestCase):
    def test_parse(self):
        d = chatlist.parse((FX / "chatlist_sample.xml").read_text(encoding="utf-8"))
        self.assertTrue(d["ok"])
        self.assertEqual([c["who"] for c in d["chats"]], ["Alice Example", "Team Chat"])
        self.assertEqual(d["chats"][0]["unread"], 2)
        self.assertFalse(d["chats"][0]["muted"])
        self.assertTrue(d["chats"][1]["muted"])

    def test_not_chat_list(self):
        self.assertEqual(chatlist.parse("<hierarchy><node text='x' resource-id=''/></hierarchy>")["error"], "no_chat_list")


if __name__ == "__main__":
    unittest.main()


class TickDetection(unittest.TestCase):
    """Regression: 'Delivered' on id/status was missed because emoji arrive as &#128591; in the XML."""

    XML = (
        "<hierarchy>"
        '<node text="hello &#128591; &amp; bye" content-desc="" resource-id="com.whatsapp:id/message_text" class="android.widget.TextView" clickable="false" focused="false" bounds="[100,1500][900,1700]"/>'
        '<node text="" content-desc="Delivered" resource-id="com.whatsapp:id/status" class="android.widget.ImageView" clickable="false" focused="false" bounds="[950,1690][1000,1730]"/>'
        '<node text="" content-desc="Read" resource-id="com.whatsapp:id/status" class="android.widget.ImageView" clickable="false" focused="false" bounds="[950,900][1000,940]"/>'
        "</hierarchy>"
    )

    def test_entities_and_status(self):
        os.environ.setdefault("WACR_ADB", "192.0.2.1:5555")
        from wacr import pilot

        nodes = pilot.parse_nodes(self.XML)
        hits = pilot.message_visible("hello \U0001F64F & bye", nodes)
        self.assertEqual(len(hits), 1)
        st = pilot.nearby_status(hits, nodes)
        self.assertIn("Delivered", st)
        self.assertTrue(pilot.TICK_RE.search(st) and not pilot.PENDING_RE.search(st))
        self.assertEqual(pilot.status_sig(nodes), ["Read", "Delivered"])
        self.assertEqual(pilot.bottom_status(nodes), "Delivered")
