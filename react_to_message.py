#!/usr/bin/env python3
"""wacdp name kept for CLI parity. NOT implemented on the phone-app path yet."""
import json
import sys

print(json.dumps({"ok": False, "error": "not_implemented", "script": "react_to_message.py", "detail": "no phone-app implementation yet; see README gap table"}))
sys.exit(3)
