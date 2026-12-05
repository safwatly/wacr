package app.wacr.core

import org.json.JSONArray
import org.json.JSONObject

/** Webhook bodies, identical in shape to the wacdp daemon / wacr daemon.py. */
object Payload {
    fun unread(chats: List<ChatUpdate>): JSONObject {
        val arr = JSONArray()
        for (c in chats) {
            arr.put(
                JSONObject()
                    .put("who", c.who)
                    .put("preview", c.preview)
                    .put("unread", c.unread)
                    .put("muted", false)
                    .put("number", c.number ?: JSONObject.NULL)
                    .put("jid", c.jid ?: JSONObject.NULL),
            )
        }
        return JSONObject().put("event", "unread").put("chats", arr)
    }

    fun wedge(note: String): JSONObject =
        JSONObject().put("event", "wedge").put("chats", JSONArray()).put("note", note)

    /** Richer view for the local API's /notifications (not sent to the webhook). */
    fun detail(c: ChatUpdate): JSONObject = JSONObject()
        .put("who", c.who)
        .put("preview", c.preview)
        .put("unread", c.unread)
        .put("muted", false)
        .put("group", c.group)
        .put("chat_key", c.chatKey)
        .put("pkg", c.pkg)
        .put("last_time", c.lastTime)
        .put("can_reply", c.canReply)
        .put("number", c.number ?: JSONObject.NULL)
        .put("jid", c.jid ?: JSONObject.NULL)
        .put(
            "messages",
            JSONArray().apply {
                c.messages.forEach { put(JSONObject().put("sender", it.sender).put("text", it.text).put("time", it.time)) }
            },
        )

    fun isDenied(who: String, deny: Collection<String>): Boolean {
        val w = who.lowercase()
        return deny.map { it.trim().lowercase() }.any { it.isNotEmpty() && (it in w || w in it) }
    }
}
