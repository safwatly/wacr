#!/usr/bin/env python3
"""Legacy entry point (same CLI as the original send.py).

  send.py who
  send.py text --self "message"
  send.py text <digits> "message"
  send.py pdf  --self /path/to/file.pdf
  send.py pdf  <digits> /path/to/file.pdf
"""
from wacr.pilot import cli

if __name__ == "__main__":
    cli()
