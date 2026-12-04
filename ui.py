#!/usr/bin/env python3
"""Small UI helper:  ui.py dump | tap-text "Text" | tap-id suffix | tap-desc "desc"
`dump` is read-only. The tap-* commands act on the phone: run gate.sh first (caller must gate)."""
import re
import subprocess
import sys

from wacr.config import CFG, require_device


def adb_shell():
    return [CFG["adb_bin"], "-s", require_device(), "shell"]


def dump():
    shell = adb_shell()
    subprocess.run(shell + ["uiautomator", "dump", "/sdcard/wacr-ui.xml"], capture_output=True)
    x = subprocess.run(shell + ["cat", "/sdcard/wacr-ui.xml"], capture_output=True, text=True).stdout
    out = []
    for n in re.findall(r"<node [^>]*>", x):
        def g(k):
            m = re.search(r'\s' + k + r'="([^"]*)"', n)
            return m.group(1) if m else ""
        b = list(map(int, re.findall(r"\d+", g("bounds"))))
        out.append(dict(t=g("text"), d=g("content-desc"), r=g("resource-id"), c=g("checked"), k=g("clickable"), b=b))
    return out


def _usage(code: int) -> None:
    print(__doc__)
    sys.exit(code)


if __name__ == "__main__":
    if len(sys.argv) < 2:
        _usage(2)
    if sys.argv[1] in ("-h", "--help"):
        _usage(0)
    cmd = sys.argv[1]
    nodes = dump()
    if cmd == "dump":
        for n in nodes:
            if n["t"] or n["d"] or n["r"]:
                print(repr(n["t"][:50]), repr(n["d"][:40]), n["r"][-35:], "chk=" + n["c"], n["b"])
        sys.exit()
    key = {"tap-text": "t", "tap-id": "r", "tap-desc": "d"}[cmd]
    v = sys.argv[2]
    for n in nodes:
        if (n[key].endswith(v) if key == "r" else n[key] == v) and len(n["b"]) == 4:
            x = (n["b"][0] + n["b"][2]) // 2
            y = (n["b"][1] + n["b"][3]) // 2
            subprocess.run(adb_shell() + ["input", "tap", str(x), str(y)])
            print("tapped", v, x, y)
            sys.exit()
    print("NOTFOUND", v)
    sys.exit(1)
