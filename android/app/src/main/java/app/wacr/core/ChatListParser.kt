package app.wacr.core

import org.json.JSONArray
import org.json.JSONObject

/** Port of wacr chatlist.parse: accessibility snapshot of the chat list -> wacdp scrape_chat_list shape. */
object ChatListParser {
    private val LIST_IDS = setOf("conversations_row_contact_name", "conversation_list_view_host", "conversations_coordinator_layout")
    private val LOGGED_OUT = Regex("verify your|enter your phone|agree and continue|welcome to whatsapp", RegexOption.IGNORE_CASE)
    private val MUTED = Regex("""\bmuted\b""", RegexOption.IGNORE_CASE)
    private val DIGITS = Regex("""(\d+)""")

    fun parse(root: UiNode, limit: Int = 80): JSONObject {
        val all = root.walk().toList()
        val ids = all.map { it.shortId }.toSet()
        if (ids.intersect(LIST_IDS).isEmpty()) {
            val blob = all.joinToString(" ") { "${it.text} ${it.desc}" }.trim()
            return JSONObject()
                .put("error", if (LOGGED_OUT.containsMatchIn(blob)) "not_logged_in" else "no_chat_list")
                .put("sample", blob.take(200))
        }
        val chats = JSONArray()
        val seen = HashSet<String>()
        for (row in all) {
            if (row.shortId != "contact_row_container") continue
            val f = LinkedHashMap<String, UiNode>()
            val descs = ArrayList<String>()
            for (d in row.walk()) {
                if (d.shortId.isNotEmpty() && d.shortId !in f) f[d.shortId] = d
                descs.add(d.desc)
            }
            val who = f["conversations_row_contact_name"]?.text?.trim().orEmpty()
            if (who.isEmpty() || !seen.add(who)) continue
            val preview = f["single_msg_tv"]?.text.orEmpty()
            val date = f["conversations_row_date"]?.text.orEmpty()
            var unread = 0
            f["conversations_row_message_count"]?.let { c ->
                unread = DIGITS.find(c.desc.ifEmpty { c.text })?.value?.toIntOrNull() ?: 1
            }
            val muted = f.keys.any { "mute" in it.lowercase() } || descs.any { MUTED.containsMatchIn(it) }
            chats.put(
                JSONObject().put("who", who).put("preview", preview.take(280)).put("unread", unread)
                    .put("muted", muted).put("time", date),
            )
            if (chats.length() >= limit) break
        }
        return JSONObject().put("ok", true).put("title", "WhatsApp").put("chats", chats)
    }
}
