"""Setup-copy checks. Subprocess from the repo root, no phone and no adb.

A missing serial is forced: every WACR_* variable is dropped, and WACR_CONFIG
points at a file that is not there, so config.json in the repo or the home
directory cannot supply adb_serial.
"""
import json
import os
import subprocess
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
NEW_SENTENCE = "Copy config.json.example and set adb_serial, or export WACR_ADB."

# Captured before this pass (no config.json, no WACR_* in the environment).
# Locks send_to_contact.py: the visual pass must not change this output.
SEND_CODE = 1
SEND_STDOUT = (
    '{"ok": false, "error": "title_not_supported", "detail": '
    '"phone-app transport resolves phone numbers (digits, +E.164) or \'self\', not chat titles", '
    '"contact": "Alice"}\n'
)
SEND_STDERR = ""


def run(args):
    env = os.environ.copy()
    for key in list(env):
        if key.startswith("WACR_"):
            del env[key]
    env["WACR_CONFIG"] = str(ROOT / "tests" / "fixtures" / "no-such-wacr-config.json")
    proc = subprocess.run(
        ["python3", *args],
        cwd=ROOT,
        env=env,
        capture_output=True,
        text=True,
    )
    return proc.returncode, proc.stdout, proc.stderr


class SurfaceCopy(unittest.TestCase):
    def test_ui_help_prints_usage(self):
        code, out, err = run(["ui.py", "--help"])
        self.assertEqual(code, 0, f"stdout={out!r} stderr={err!r}")
        self.assertIn("dump", out)
        self.assertIn("tap-text", out)
        self.assertNotIn("NO_ADB_SERIAL", out)
        self.assertNotIn("NO_ADB_SERIAL", err)

        code_h, out_h, err_h = run(["ui.py", "-h"])
        self.assertEqual(code_h, 0, f"stdout={out_h!r} stderr={err_h!r}")
        self.assertEqual(out_h, out)
        self.assertNotIn("NO_ADB_SERIAL", err_h)

    def test_ui_no_args_prints_usage_and_exits_2(self):
        code, out, err = run(["ui.py"])
        self.assertEqual(code, 2, f"stdout={out!r} stderr={err!r}")
        self.assertIn("dump", out)
        self.assertIn("tap-text", out)
        self.assertNotIn("NO_ADB_SERIAL", out)
        self.assertNotIn("NO_ADB_SERIAL", err)
        _, help_out, _ = run(["ui.py", "--help"])
        self.assertEqual(out, help_out)

    def test_ui_dump_no_serial_message_does_not_call_adb(self):
        code, out, err = run(["ui.py", "dump"])
        blob = out + err
        self.assertEqual(code, 1, f"stdout={out!r} stderr={err!r}")
        self.assertIn("NO_ADB_SERIAL", blob)
        self.assertIn(NEW_SENTENCE, blob)
        self.assertNotIn("uiautomator", blob)

    def test_scrape_still_exits_2_with_error(self):
        code, out, err = run(["scrape_chat_list.py"])
        self.assertEqual(code, 2, f"stdout={out!r} stderr={err!r}")
        payload = json.loads(out)
        self.assertIn("error", payload)
        detail = payload.get("detail", payload["error"])
        self.assertIn("NO_ADB_SERIAL", detail)

    def test_send_to_contact_title_unchanged(self):
        code, out, err = run(["send_to_contact.py", "--contact", "Alice", "--text", "hello"])
        self.assertEqual(code, SEND_CODE)
        self.assertEqual(out, SEND_STDOUT)
        self.assertEqual(err, SEND_STDERR)


if __name__ == "__main__":
    unittest.main()
