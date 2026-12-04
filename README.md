# wacr

**wacr: WhatsApp Android Control Relay. It controls the real WhatsApp app on your own Android phone over adb and relays messages both ways, so no WhatsApp Web session is needed.**

The on-phone app runs on the device and is set up from `android/README.md`. The adb CLI in this folder is the other way in: a computer drives that same WhatsApp app over adb.

Drive the **real WhatsApp Android app** on a rooted phone over `adb` (uiautomator + intents).
No WhatsApp Web, no CDP, no linked-device session. CLI names and JSON output mirror a WhatsApp Web / CDP
helper set called `wacdp` where the phone can do the same job, so callers can switch transport without
changing their code.

> Why: scripted WhatsApp **Web** use gets accounts restricted. The phone app is the one client WhatsApp
> expects to be driven by a human, so wacr drives that, slowly. Automating WhatsApp may still violate its
> terms of service. Use it only on your own account and at your own risk.

## Safety rules (read first)

1. **Gate every phone UI action** on `mCallState=0` (and, if you run a call hub, its `/health` `busy:false`).
   `gate.sh` does both (exit 0 = idle). `wacr/pilot.py` runs it plus an in-process check
   before each step and on the way out. Never act during a live call.
2. **Send slowly.** `min_send_gap_s` (default 90 s) is enforced between sends; a second send inside the
   window fails with `SEND_TOO_SOON`. Do not loop, do not bulk send. Accounts get restricted for
   automated use, and repeated restrictions can end in a ban.
3. **Existing chats only.** `wa.me` deep links will happily open a chat with any number, including one
   you never talked to. Starting new chats from automation is the classic trigger. Use
   `allowed_targets` in `config.json` to pin who may receive anything.
4. **No messages to anyone without an explicit human request.** Test with read-only commands
   (`scrape_chat_list.py`, `daemon.py --print`).
5. wacr never touches radio, SIM or network settings.
6. Secrets, phone numbers and logs stay out of git: `config.json`, `logs/`, `state/` are ignored.

## Setup

You need python3, adb, and curl. There are no pip packages.

1. Copy the example config.

   ```bash
   cp config.json.example config.json
   ```

   To keep the file out of the checkout, copy it to `~/.config/wacr/config.json` instead.

2. Set `adb_serial` in that file to the phone's `host:port` or USB serial. The phone has to be reachable, with `su` available so the gate can read WhatsApp prefs. `WACR_ADB` overrides the file.

3. Run the idle gate. Exit 0 means the phone is idle.

   ```bash
   bash gate.sh && echo idle
   ```

4. Run the unit tests. They stay offline and do not need a phone.

   ```bash
   python3 -m unittest discover -s tests
   ```

Config keys (env overrides: `WACR_ADB`, `WACR_HUB_HEALTH`, `WACR_GATE`, `WACR_WEBHOOK_KEY`, `WACR_CONFIG`):

| key | meaning |
|---|---|
| `adb_serial` | `host:port` or USB serial |
| `hub_health_url` | optional call-hub `/health`; gate needs `call.busy` false. Empty = only check `mCallState` |
| `gate_script` | default `./gate.sh` |
| `webhook_url`, `webhook_key` | receive watcher target. Prefer the key in env `WACR_WEBHOOK_KEY` |
| `denylist` | exact chat title or shade key the watcher ignores (case-insensitive) |
| `watch_interval_s` | watcher poll seconds (20) |
| `watch_skip_when_busy` | skip watcher ticks during a live call (true) |
| `min_send_gap_s` | minimum seconds between sends (90) |
| `allowed_targets` | digit allowlist for sends; empty = any. `self` is always allowed |
| `changelog` | optional file to append notes to |
| `carrier_popup_marker` | text of a carrier popup that covers WhatsApp; its OK button is tapped. Empty = off |

## Usage

All wacdp-style scripts print **one JSON line on stdout**; logs go to stderr and `logs/`.

```bash
python3 send_to_contact.py --contact 20XXXXXXXXXX --text "hello"      # or --contact self
python3 send_media_to_contact.py --contact self --file /path/doc.pdf  # one PDF per call
python3 scrape_chat_list.py                                          # WhatsApp chat list must be on screen
python3 scrape_chat_list.py --launch                                 # wake + open WhatsApp first (gated)
python3 open_chat.py --contact 20XXXXXXXXXX                          # untested on device
python3 send.py who | text <digits|self> "msg" | pdf <digits|self> file.pdf   # legacy CLI
python3 ui.py dump                                              # read-only UI dump (tap-* act: gate first)
```

Exit codes follow wacdp: `0` delivered, `2` sent but no delivery tick yet, `1` error (JSON has `error`).

## wacdp compatibility

| wacdp script | here | notes |
|---|---|---|
| `send_to_contact.py` `--contact --text [--allow-substring --no-search]` | **yes**, same args and JSON keys | `--contact` must be digits, `+E.164` or `self`. **Chat titles are not resolved** (`title_not_supported`). Substring/search flags accepted and ignored. `aria`/`svgs` are `null`; extra keys `transport`, `elapsed_ms`. `delivered_tick` is true when the bubble shows Sent/Delivered/Read/Seen |
| `send_media_to_contact.py` `--contact --file [--caption]` | **partial** | exactly **one `.pdf`** per call. Photos, multi-file and captions return `not_implemented`. `set`/`send_aria` are `null` |
| `scrape_chat_list.py` | **yes**, same shape `{ok,title,chats:[{who,preview,unread,muted,time}]}` | reads the on-screen list (about 8-10 rows, not 80). Errors `no_chat_list`, `not_logged_in` |
| `open_chat.py` | **partial**, untested | numbers/`self` only; returns Home afterwards (wacdp leaves the chat open) |
| `daemon.py` | **yes**, same webhook payload | source is notifications, see below |
| `reply_to_message.py` `--contact --needle --text` | **yes** | long-presses the matching message, taps Reply, sends. Needle matches the message text (exact, else contains, newest wins). Numbers or `self` only |
| `react_to_message.py` `--contact --needle --emoji` | **yes**, quick reactions only | 👍 ❤ 😂 😮 😢 🙏 (WhatsApp's default six; the picker bar is not in the accessibility tree, so it is tapped by position and the reaction bubble is checked afterwards). Reacting twice with the same emoji removes it |
| `edit_outgoing.py` `--contact --needle --text` | **yes** | your own text messages up to about 15 minutes old (WhatsApp's limit), else `edit_not_available` |
| `delete_outgoing.py` `--contact --needle [--for-me-ok]` | **yes** | prefers Delete for everyone. Falls back to Delete for me only with `for_me_ok` (or `for_me` to force it). Self chat only offers Delete for me |
| `forward_message.py` `--from-contact --needle --to-contact` | **yes** | destination must be on the allowlist (an empty allowlist means self only for forwards) |
| `archive_chat.py` `--contact [--unarchive]` | **yes** | acts on an existing chat row; unarchive goes through the Archived row |
| `delete_chat` | **stub** | prints `{"ok":false,"error":"not_implemented"}`, exit 3 |
| `wa_cdp.py`, `ensure.sh`, `supervise.sh` | not ported | CDP-only / service wrappers |

Other gaps: no group-chat sending, no title search, no voice notes, `needle`-based message targeting
(reply/react/edit/delete/forward) not possible yet, no image sending.

## Receive watcher (not installed, not pointed at a live webhook)

`daemon.py` reads `dumpsys notification --noredact` (one adb call per poll, **no screen polling, no UI
actions**). It keeps the active WhatsApp MessagingStyle notifications, skips group summaries and
non-message alerts, and POSTs the **same unread payload as wacdp's daemon**, one chat per request,
with the same headers (`Authorization: Bearer`, `X-Automation-Key`, `User-Agent: gate-wa-listen/1.0`).
Each unread POST also sends `X-Wacr-Delivery-Id`:

```json
{"event":"unread","chats":[{"who":"Chat or group title","preview":"[Sender: ]last text","unread":2,"muted":false}]}
{"event":"wedge","chats":[],"note":"adb/notifications: ..."}
```

`state/watcher-queue.json` is the copy. A shade entry disappearing does not drop it, and the record
stays in the file after a successful POST and after give-up. The snooze runs only after that save.
If the process dies after the webhook returns success and before the ack is written, the next tick
sends that copy once more with the same `X-Wacr-Delivery-Id`. If the webhook cannot be reached,
retries last until 24 hours from receipt; the row is then marked `given_up`. Acked, rejected, and
given-up rows are removed 7 days after receipt, and a repeated snapshot after that prune is a new
delivery. Hiding is a 2-minute `cmd notification snooze`. A returning entry is
hidden again. This is not a screen tap and it does not change notification settings. WhatsApp
notifications stay enabled. While the hub reports a live call the watcher does not read or snooze;
a copy already saved can still be posted.

```bash
python3 daemon.py --print                 # show what's parsed right now; no queue, no snooze
python3 daemon.py --seed                  # save the current shade as already handled (no POST, no snooze)
python3 daemon.py --once --dry-run        # one tick; prints would_post and would_dismiss; writes nothing
# LIVE, only when you decide to (needs webhook_url + WACR_WEBHOOK_KEY):
nohup env WACR_WEBHOOK_KEY=... python3 daemon.py >> logs/watcher.out 2>&1 &
```

Limits: the watcher only learns about a chat while WhatsApp puts it on the shade. Muted chats usually
post no notification (so `muted` is always `false`). Do Not Disturb can keep a message off the shade,
so it is never copied. Notification text can be long-redacted on locked screens; `--noredact` needs
shell/adb privileges.

## Layout

```
wacr/pilot.py          driver: gate, unlock, intents, uiautomator, send text/pdf (from send.py)
wacr/notifications.py  dumpsys notification parser
wacr/chatlist.py       chat-list uiautomator parser
wacr/webhook.py        webhook POST (wacdp-compatible)
wacr/config.py         config.json + env
*.py (root)                wacdp-named CLIs, send.py legacy CLI, ui.py, daemon.py
gate.sh                    idle gate
tests/                     offline parser tests (synthetic fixtures)
docs/FIELD-NOTES.md        lessons from getting the UI flows to work
```

## Contributing

Issues and pull requests are welcome.

- Keep it dependency-free (python3 stdlib, adb, curl). No pip packages.
- Run `python3 -m unittest discover -s tests` before sending a PR; add a fixture-based test for any parser change.
  Fixtures must be synthetic: **never commit real chats, phone numbers, contact names, IPs, tokens, webhook
  URLs or logs.** `config.json`, `logs/` and `state/` are gitignored; keep it that way.
- Any new phone action must go through the idle gate (`require_idle`) and the send-gap rules above.
  Read-only features (notifications, uiautomator dumps) are preferred over new tap flows.
- UI ids and labels change between WhatsApp versions and locales. When fixing a flow, note the WhatsApp
  version in the PR and keep the old match as a fallback where possible.
- Do not add features that bulk-message, scrape other people's chats, or evade WhatsApp's limits.

## License

MIT. See [LICENSE](LICENSE).
