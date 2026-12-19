package app.wacr.core

/** WhatsApp packages wacr listens to and drives. */
val WA_PKGS = setOf("com.whatsapp", "com.whatsapp.w4b")

/** One message line inside a MessagingStyle notification. */
data class RawMessage(val sender: String, val text: String, val time: Long)

/** Plain copy of the parts of a StatusBarNotification wacr needs. No Android types, so it is unit-testable. */
data class RawNotification(
    val pkg: String,
    val key: String,
    val postTime: Long,
    val title: String?,
    val text: String?,
    val conversationTitle: String?,
    val isGroup: Boolean,
    val isGroupSummary: Boolean,
    val hasMessagingStyle: Boolean,
    val messages: List<RawMessage>,
    val hasReplyAction: Boolean = false,
    val hints: IdentityHints = IdentityHints(),
)

data class IncomingMessage(
    val pkg: String,
    val chatKey: String,
    val who: String,
    val group: Boolean,
    val sender: String,
    val text: String,
    val time: Long,
)

/** One chat's notification state, wacdp-style (who / preview / unread). */
data class ChatUpdate(
    val pkg: String,
    val chatKey: String,
    val who: String,
    val group: Boolean,
    val unread: Int,
    val preview: String,
    val lastTime: Long,
    val messages: List<IncomingMessage>,
    val canReply: Boolean = false,
    /** Digits from the notification, or null when it did not carry a phone number. */
    val number: String? = null,
    /** Conversation jid from the notification, or null when it did not carry one. */
    val jid: String? = null,
)

/** Minimal accessibility-tree snapshot. id is the full view id, e.g. "com.whatsapp:id/status". */
data class UiNode(
    val id: String = "",
    val text: String = "",
    val desc: String = "",
    val top: Int = 0,
    val bottom: Int = 0,
    val clickable: Boolean = false,
    val children: List<UiNode> = emptyList(),
    val left: Int = 0,
    val right: Int = 0,
    val scrollable: Boolean = false,
    val visible: Boolean = true,
    /** Selected, or inside a selected ancestor (for example the active Personal/Work tab). */
    val selected: Boolean = false,
    /** View class name, e.g. "androidx.viewpager.widget.ViewPager". */
    val className: String = "",
) {
    fun walk(): Sequence<UiNode> = sequence {
        yield(this@UiNode)
        for (c in children) yieldAll(c.walk())
    }

    /** id with any "pkg:id/" prefix removed. */
    val shortId: String get() = id.substringAfter(":id/", id)
}
