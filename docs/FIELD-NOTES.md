# Field notes (from the first working text and PDF sends)

- Text: `https://wa.me/<digits>?text=<urlencoded>` via `am start -a VIEW -p com.whatsapp` prefills the chat; tap the real `com.whatsapp:id/send`.
  Fallback: `am start -a SEND -t text/plain --es jid <digits>@s.whatsapp.net`.
- PDF: SEND + jid often opens the chat with **no** attachment. Reliable path: Attach > Document > "Browse documents"
  (`com.whatsapp:id/browseOtherDocs`) > system picker > file > DocumentPreview > real Send.
- **Never** treat `conversation_entry_action_button` / `send_container` as Send when the entry is empty: it is the voice-note mic.
  Never cancel a recording based on the idle mic's content-desc ("slide to cancel...").
- Do not run "Continue" button matching inside an open conversation (the entry hint "Message" matches).
- Accept `Seen` as a tick. Dismiss a carrier STK popup (set `carrier_popup_marker`) whenever it covers the chat.
- If another app (Telegram) takes the screen mid-run, yield; don't fight for focus and don't press Home.
- Don't call `adb connect` when the device is already `device` - on a slow link it can hang. Reconnect only if missing.
- Slow links: dumpsys / uiautomator / the gate can take 15-40 s.
- Account facts are read from WhatsApp prefs with `su -c cat` (jid, registration_state, verify state); read-only.
- Chat list row ids: `contact_row_container`, `conversations_row_contact_name`, `conversations_row_date`,
  `single_msg_tv` (preview), `conversations_row_message_count` (content-desc "N unread messages").
