# wacr-android: on-phone mode

An Android app that runs **on the phone itself** and controls the real WhatsApp app, with **no adb and no
root**. It is the on-phone twin of the adb tools in the parent folder: same command names, same JSON.

- **Inbound:** a `NotificationListenerService` catches WhatsApp and WhatsApp Business message
  notifications, drops repeats, and POSTs them to your webhook in the wacdp daemon shape
  (`{"event":"unread","chats":[{"who","preview","unread","muted","number","jid"}]}`).
  `number` (digits) and `jid` are null when that notification did not carry them. Posts sit in a small on-disk
  queue and are retried with backoff (15 s doubling, max 1 h, 30 attempts, 500 items).
- **Quick reply:** through the notification's own reply box (RemoteInput), like a smartwatch does.
- **Outbound:** an `AccessibilityService` opens a chat with `whatsapp://send?phone=…&text=…`, taps Send,
  and reads the sent / delivered / read tick from `com.whatsapp:id/status`. PDFs go through
  `ACTION_SEND` to WhatsApp with the chat's jid, then Send is tapped.
- **Local HTTP API** (NanoHTTPD) for your computer to drive it, with a bearer token.

Kotlin, minSdk 26, targetSdk 35, no Google Play services. Plain Android views, no AppCompat.

## Build

```bash
cd android
echo "sdk.dir=$HOME/android-sdk" > local.properties   # needs platforms;android-35 and build-tools;35.0.0
./gradlew testDebugUnitTest assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

## Setup on the phone

1. Install the APK (`adb install app-debug.apk`, or copy it over and open it).
2. Open **wacr**. The relay starts as a foreground service (a small ongoing notification).
3. The blocked header pill is **Allow notification access**. Tap it and turn on *wacr WhatsApp listener*.
4. In the **Access** card, accessibility, phone state, battery, and app info are rows. Tap
   **Accessibility service** and turn on *wacr WhatsApp control*. Tap **Phone state**. Without it the
   call guard fails closed and every send is refused. Tap **Battery**, so Android does not kill the
   relay. Tap **App info** for the system page. **Android 13+ only:** sideloaded apps cannot turn on
   accessibility until you open the **App info** row, then *⋮ → Allow restricted settings*.
5. Webhook URL, webhook key, and command relay URL are in **Forwarding**. The webhook is optional. An empty command relay URL leaves the dial-out loop off. The phone uses the API token on this screen as `WACR_RELAY_TOKEN` on the computer that runs `relay.py`. There is no second token field.
6. Bind address, port, and your number (for `contact: "self"`) are under **Advanced**. Tap **Advanced**
   to open it.
7. Tap **Save and restart**.
8. Tap **Show API token** and copy the token line to the computer that will call the API. It is shown
   nowhere else and is never logged. It then reads **Hide API token**. **Replace API token** replaces it.

The API listens on `127.0.0.1:8765` by default, so only apps on the phone can reach it. To call it from
another machine, set the bind address to the phone's private VPN or LAN address (or `0.0.0.0`). The API
is plain HTTP: keep it on a private network. Only numeric addresses (and `localhost`) are accepted.
To change the bind address without the settings UI, from adb:

```bash
adb shell am start -n app.wacr/.android.BindHostActivity --es bind_host 127.0.0.1
```

That activity is not exported; other apps cannot start it. The launcher activity ignores bind extras.

## API

Every request needs `Authorization: Bearer <token>`. Responses are JSON, shaped like the wacr/wacdp
CLI output (`transport: "android-app"`).

| Method and path | Body / query | Does |
|---|---|---|
| `GET /health` | | Listener, accessibility, call guard, `screen_interactive`, `keyguard_locked`, queue depth, rate-limit state, WhatsApp installed |
| `GET /notifications` | | The last 50 chats seen in notifications, with `chat_key`, messages, `can_reply`, and `number` / `jid` when the notification carried them |
| `GET /scrape_chat_list` | `?launch=1` to bring WhatsApp to the front first | `{ok,title,chats:[{who,preview,unread,muted,time}]}` like `scrape_chat_list.py` |
| `GET /read_chat` | `?contact=<digits\|+E.164>&limit=30`, or `?chat_key=<from /notifications>` | Opens that chat read-only and returns the newest `limit` messages (1–100, default 30), oldest first |
| `GET /voice_note` | `?contact=` or `?chat_key=`, `&index=0`, optional `&time=19:50` | Opens that chat read-only and returns one voice note as audio bytes. Index 0 is the newest on screen |
| `POST /send_to_contact` | `{"contact":"+15550001111"\|"self","text":"…"}` | Like `send_to_contact.py`: `ok`, `delivered_tick`, `tick`, `warning`, `elapsed_ms` |
| `POST /send_media_to_contact` | `{"contact":…,"file_name":"x.pdf","pdf_base64":"…"}` | One PDF, like `send_media_to_contact.py` |
| `POST /reply` | `{"chat_key":"<from /notifications>","text":"…"}` | Reply through the notification's reply box |
| `POST /reply_to_message` | `{"contact":…,"needle":"…","text":"…"}` | Quote the matching message and send `text`. Reports `quote_shown` |
| `POST /react_to_message` | `{"contact":…,"needle":"…","emoji":"👍"}` | Quick reaction (👍 ❤ 😂 😮 😢 🙏). Reports `reaction_shown` |
| `POST /edit_outgoing` | `{"contact":…,"needle":"…","text":"new text"}` | Edit your own message (WhatsApp allows about 15 minutes). Reports `edited_text_shown` |
| `POST /delete_outgoing` | `{"contact":…,"needle":"…","for_me_ok":false,"for_me":false}` | Delete for everyone; `for_me_ok` allows Delete for me as a fallback, `for_me` forces it. Reports `mode` and `message_gone` |
| `POST /forward_message` | `{"from_contact":…,"needle":"…","to_contact":…}` | Forward to an allowlisted contact (`self` always OK) |
| `POST /archive_chat` | `{"contact":…,"unarchive":false}` | Archive or unarchive an existing chat |

`GET /read_chat` opens `whatsapp://send?phone=<digits>` with no `text` parameter, then scrolls up until
it has `limit` messages (or the top), and goes home. The response includes `title` (the header text) and
`verified_by`: `digits` when the header shows the number, `header_changed` when it replaced a different
conversation, or `fresh_open` when WhatsApp was not already in a chat. A saved contact's name is accepted
in that last case, because a read has no prefilled text to prove the intent. If that same named chat was
already on screen and the header has no digits, the result is `chat_not_verified` and still includes
`title`. Each message is
`{from_me, sender, text, time, kind, duration}`. `kind` is `text`, `voice`, `image`, `video`, `document`,
`sticker`, `deleted`, or `other`. `sender` is set for a group when WhatsApp shows the name, otherwise null.
`duration` is set for a voice note (for example `"0:12"`), otherwise null. A folded message is expanded by
tapping **Read more** (and the Arabic labels) before it is read. The call never types into the compose box
and never taps Send. It does not count toward the send gap or the daily cap. It does take the call guard
and the one-at-a-time lock shared with sends. `chat_key` uses the `number` stored from that notification;
a group key with no phone number returns `number_unknown` and does not open WhatsApp.

`GET /voice_note` opens the chat the same way and checks it with the same `verified_by` rules. It long-presses
the voice bubble (index 0 is the newest on screen; `time` keeps only bubbles showing that clock time), taps
**Share**, and never taps **Forward** or **Send**. The share sheet must target wacr, which has an
`ACTION_SEND` filter for `audio/*`. If the sheet opens collapsed and wacr is below the fold, wacr expands
or scrolls that sheet (stock Android and MIUI/OEM) until the wacr row is on screen, then taps only that
row. Sideways swipes are used only when the sheet has no Personal/Work tabs, so a work-profile pager is
not flipped. Expand and scroll are bounded; if wacr is still missing after that, the call fails with
`share_unavailable`. wacr copies that `content://` stream into its cache and answers with the
bytes (`audio/ogg`, or whatever type WhatsApp sent) plus `X-Wacr-Time`, `X-Wacr-Duration`, `X-Wacr-Title`,
`X-Wacr-Verified-By`, `X-Wacr-Source` (`share`), `X-Wacr-Contact`, and `Content-Disposition`. A share that arrives when no voice-note call is waiting
is ignored. If Share is not offered, or wacr is not in the sheet, and the process can already read
`Android/media/<package>/WhatsApp/Media/WhatsApp Voice Notes/`, the newest file whose clock matches the
bubble is used instead (`X-Wacr-Source: media_dir`). That folder is not readable without all-files access,
which wacr does not request, so the fallback is skipped and the error stays `share_unavailable` or `timeout`.
Other errors are `no_voice_note` and the same screen errors as a read. The call does not count toward the
send gap or the daily cap. It does take the call guard and the one-at-a-time lock, then leaves the chat.

Message actions long-press the bubble through the accessibility service (`dispatchGesture`), so the
service must be enabled. They locate the message by text on screen (scrolling up a few screens if
needed): an exact match uses the newest copy, a contains-match is used only when it is unique, and
several contains-only hits return `ambiguous_message`. Pass `"time":"19:50"` to pick one of several
identical messages. Menu entries are matched by exact label in English and Arabic, with view ids first,
and only inside the selection bar. They count against the same rate limit as sends, take the same call
guard and allowlist, and verify the result on screen before returning `ok`. `delete_chat` is still a stub.

```bash
TOKEN=…; PHONE=http://127.0.0.1:8765
curl -s -H "Authorization: Bearer $TOKEN" $PHONE/health
curl -s -H "Authorization: Bearer $TOKEN" -d '{"contact":"self","text":"test"}' $PHONE/send_to_contact
curl -s -D - -o note.ogg -H "Authorization: Bearer $TOKEN" "$PHONE/voice_note?contact=15550001111&index=0"
```

The local port returns those bytes with `Content-Type` set to the mime type. A relayed `GET /voice_note`
is the same route through `ApiRouter.handle`, and the posted JSON keeps `audio_base64` along with `ok`,
`contact`, `transport`, `title`, `verified_by`, `time`, `duration`, `source`, and `mime`. If that result's
canonical JSON is larger than 2 MiB, the phone posts `413` `{"ok":false,"error":"file_too_large"}` and
no audio. The local port still serves a note up to 8 MiB.

Errors: `401 unauthorized`, `400 title_not_supported` (chat names are not resolved, only numbers or
`self`), `400 not_implemented` (non-PDF files, captions), `400 bad_limit` / `bad_index` / `bad_time` /
`missing_contact` / `number_unknown`,
`404 unknown_chat_key`, `501` (backend without message actions), `403 target_not_allowed`, `409 LIVE_CALL`,
`409 screen_off` (display asleep), `409 screen_locked` (keyguard up). Those two are immediate: the body
is only `ok` and `error`, and WhatsApp is not opened. An asleep display is `screen_off` even when the
keyguard is also up. `409 background_start_blocked` means the screen gate already passed but WhatsApp
never reached the foreground; on MIUI allow **Display pop-up windows while running in the background**
for wacr.
`429 SEND_TOO_SOON` / `DAILY_CAP` / `SEND_IN_PROGRESS` with `retry_after_s`, `502` when WhatsApp did
not confirm the send. A send that cannot prove it opened the intended chat returns `chat_not_verified`.
A voice note that is not on screen is `no_voice_note`; Share missing is `share_unavailable`; a share that
was started but never arrived is `timeout`.

## Command relay

An empty command relay URL turns the dial-out loop off: it does not open a socket. The local API above is unchanged.

Run `relay.py` (repo root) with the token the app shows:

```bash
WACR_RELAY_TOKEN="$TOKEN" python3 relay.py --bind 127.0.0.1 --port 8787
```

`http://127.0.0.1:8787` is only useful when that process runs on the phone. From another machine, set a URL the phone can reach, and use https if the host is public. The phone polls and posts results. A command is the envelope `method`, `path`, `query`, `body` — not a named action.

```bash
curl -s -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"v":1,"id":"cmd-send-0001","method":"POST","path":"/send_to_contact","query":{},"body":{"contact":"15550001111","text":"hello"}}' \
  http://127.0.0.1:8787/v1/commands
curl -s -H "Authorization: Bearer $TOKEN" \
  "http://127.0.0.1:8787/v1/commands/cmd-send-0001?wait=25"
```

Regenerating the API token does not update a relay that is already running; polls stay unauthorized until `WACR_RELAY_TOKEN` matches.

## Safety

- A relayed command is `ApiRouter.handle` of the same route.
- **Call guard.** Every send, PDF, quick reply, message action, chat-list launch, `/read_chat`, and
  `/voice_note` is refused while a cellular call is ringing or active (`TelephonyManager`) or any app
  holds a call audio mode (catches WhatsApp and other VoIP calls). It is checked before opening the chat
  and again right before tapping Send. No phone-state permission = busy. A second UI action while one is
  still in flight is refused (`SEND_IN_PROGRESS`). `/read_chat` and `/voice_note` use that same lock.
- **Screen.** Sends, message actions, a launching scrape, `/read_chat`, and `/voice_note` return 409
  immediately when `PowerManager.isInteractive` is false (`screen_off`) or `KeyguardManager.isKeyguardLocked`
  is true (`screen_locked`). The body is only `ok` and `error`. An asleep display is `screen_off` even
  if the keyguard is also up. Nothing is opened, and the backend is not called. A client `wait_unlock`
  value is ignored. If the phone is already awake and unlocked but WhatsApp never reaches the foreground,
  the error is `background_start_blocked`. Its detail is exactly
  `WhatsApp never reached the foreground. On MIUI, allow "Display pop-up windows while running in the background" for wacr.`
  Notification quick reply (`POST /reply`) does not open the WhatsApp UI, so it has no screen gate.
- **Slow by default.** At least 90 s between sends (floor 10 s) and 30 sends a day. Quick replies and
  message actions count. `/read_chat` and `/voice_note` do not, even if a backend result says a button
  was pressed. WhatsApp restricts accounts that look automated, and repeated restrictions can end in a ban.
- **Allowlist.** Set *Allowed numbers* to pin who may receive anything, including notification
  replies (the chat's number must match; a name with no digits is refused). `self` is always allowed
  for `/send_to_contact`.
- **Existing chats.** `whatsapp://send` will open a chat with any number, including one you never
  talked to. Starting new chats from automation is a classic restriction trigger. Don't.
- **No picker tapping.** If WhatsApp shows a contact picker for a PDF instead of the chat, wacr stops
  and reports `no_send_button_or_picker_shown`. It never taps through lists.
- The accessibility service only acts when the API asks. Position taps stay inside WhatsApp, except the
  share-sheet work during `/voice_note`: expand or scroll that sheet if needed, then one tap on the wacr row.
- No numbers, hosts, keys or tokens are in the code. Settings live in the app's private storage.
- Automating WhatsApp may break its terms of service. Use it on your own account, at your own risk.

## Limits

- WhatsApp view ids (`entry`, `send`, `status`, `contact_row_container`, …) change between WhatsApp
  versions. When a send fails with `chat_not_opened` / `no_send_button`, check the ids first.
- Notifications only exist for chats that notify: muted chats and the chat you have open do not show up.
- Only the newest message's tick is read, and only if the tick list changed after Send.
- The screen must be on and unlocked for anything that opens WhatsApp. A locked or asleep phone returns
  `screen_locked` or `screen_off` immediately.
- The `jid` extra for PDFs is undocumented WhatsApp behaviour and may stop working.
- Android may still kill the listener on aggressive OEM builds. A watchdog asks for a rebind every 30 s.

## Layout

- `app/src/main/java/app/wacr/core/`: pure Kotlin (parsing, dedupe, payloads, queue, rate limit, API
  routing). Unit-tested on the JVM, no Android needed.
- `app/src/main/java/app/wacr/android/`: services, the accessibility driver, the HTTP adapter and the
  settings screen.

## Gestures permission

Message actions and `/voice_note` need the accessibility service flag canPerformGestures (long-press and
position taps). It is declared in the service config and only used when the API asks, never in the background.
The service is not limited to the WhatsApp package, so it can see the share sheet; it still refuses to tap
any other app except the wacr target of that sheet. A collapsed sheet may be expanded or scrolled first.
