package app.wacr.core

import org.json.JSONObject
import java.text.Normalizer

/** Message-level and chat-level actions beyond send. Implemented over the accessibility service. */
interface ActionBackend {
    /** Quote the message matching [needle] and send [text] as the reply. Sets send_pressed. */
    fun replyToMessage(target: Target, needle: String, text: String): JSONObject
    /** React to the message matching [needle] with [emoji]. Sets action_pressed. */
    fun reactToMessage(target: Target, needle: String, emoji: String): JSONObject
    /** Replace the text of one of our own recent messages. Sets send_pressed. */
    fun editOutgoing(target: Target, needle: String, text: String): JSONObject
    /** Delete a message. [forMe] forces delete-for-me; [forMeOk] allows falling back to it. Sets action_pressed. */
    fun deleteOutgoing(target: Target, needle: String, forMe: Boolean, forMeOk: Boolean): JSONObject
    /** Forward the message matching [needle] in [from] to [to]. Sets send_pressed. */
    fun forwardMessage(from: Target, needle: String, to: Target): JSONObject
    /** Archive or unarchive the chat with [target]. Sets action_pressed. */
    fun archiveChat(target: Target, unarchive: Boolean): JSONObject
}

/** Menu labels WhatsApp shows (content-desc / text), English and Arabic. Matching is exact, never "startsWith". */
object ActionLabels {
    val REPLY = setOf("reply", "رد", "الرد", "الرد على الرسالة")
    val EDIT = setOf("edit", "تعديل", "تحرير", "تعديل الرسالة")
    val DELETE = setOf("delete", "حذف", "مسح")
    val FORWARD = setOf("forward", "إعادة توجيه", "اعادة توجيه", "توجيه")
    val DELETE_FOR_EVERYONE = setOf("delete for everyone", "حذف للجميع", "حذف لدى الجميع", "مسح للجميع")
    val DELETE_FOR_ME = setOf("delete for me", "حذف لدي", "حذف لي", "حذف من عندي", "حذف بالنسبة لي", "مسح لدي")
    val ARCHIVE = setOf("archive chat", "archive", "أرشفة المحادثة", "ارشفة المحادثة", "أرشفة")
    val UNARCHIVE = setOf("unarchive chat", "unarchive", "إلغاء أرشفة المحادثة", "الغاء ارشفة المحادثة", "إلغاء الأرشفة", "إلغاء أرشفة")
    val SEND = setOf("send", "إرسال", "ارسال")
    val SEARCH = setOf("search", "بحث")
    val ARCHIVED_ROW = setOf("archived", "المؤرشفة", "المحادثات المؤرشفة", "الأرشيف")
    val SELF_STATUS = setOf("message yourself", "رسالة لنفسك", "رسائل لنفسك")
    private val SELF_MARK = Regex("""\((you|أنت|انت)\)""", RegexOption.IGNORE_CASE)

    fun norm(s: String?): String =
        Normalizer.normalize(s.orEmpty(), Normalizer.Form.NFKC)
            .replace(Regex("[\\u200b-\\u200f\\u202a-\\u202e]"), "")
            .trim().lowercase()

    fun matches(s: String?, labels: Set<String>): Boolean = norm(s) in labels.map { norm(it) }

    fun isSelfMarker(s: String?): Boolean {
        val n = norm(s)
        return SELF_MARK.containsMatchIn(n) || SELF_STATUS.any { norm(it) in n }
    }
}

/** A message bubble located in a conversation snapshot. */
data class MessageRef(
    val text: String,
    val time: String,
    val outgoing: Boolean,
    val top: Int,
    val bottom: Int,
    val left: Int,
    val right: Int,
    val id: String,
) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
}

object MessageFinder {
    private fun isRow(n: UiNode): Boolean {
        val s = n.shortId
        return s.startsWith("conversation_row_") && !s.endsWith("_date_divider") && !s.endsWith("_selection")
    }

    /** All text message bubbles currently on screen, oldest (top) first. */
    fun messages(root: UiNode): List<MessageRef> {
        val out = ArrayList<MessageRef>()
        for (row in root.walk().filter { isRow(it) }) {
            val parts = row.walk().toList()
            val body = parts.firstOrNull { it.shortId == "message_text" && it.text.isNotBlank() } ?: continue
            val time = parts.firstOrNull { it.shortId == "date" }?.text.orEmpty()
            val outgoing = parts.any { it.shortId == "status" }
            out.add(
                MessageRef(
                    text = body.text, time = time, outgoing = outgoing,
                    top = body.top, bottom = body.bottom, left = body.left, right = body.right, id = row.shortId,
                ),
            )
        }
        return out.sortedBy { it.top }
    }

    /**
     * Newest message whose text equals [needle], else the newest that contains it (case-insensitive).
     * [time] (e.g. "19:50") narrows to that timestamp, [outgoing] to our own / incoming messages.
     */
    fun find(root: UiNode, needle: String, time: String? = null, outgoing: Boolean? = null): MessageRef? {
        val n = ActionLabels.norm(needle)
        if (n.isEmpty()) return null
        var all = messages(root)
        if (outgoing != null) all = all.filter { it.outgoing == outgoing }
        if (!time.isNullOrBlank()) all = all.filter { it.time.trim() == time.trim() }
        return all.lastOrNull { ActionLabels.norm(it.text) == n } ?: all.lastOrNull { n in ActionLabels.norm(it.text) }
    }

    fun count(root: UiNode, needle: String): Int {
        val n = ActionLabels.norm(needle)
        return messages(root).count { n in ActionLabels.norm(it.text) }
    }
}

/**
 * The quick-reaction bar WhatsApp pops above a long-pressed message is not exposed in the accessibility
 * tree, so it is tapped by position. Order is WhatsApp's default six reactions.
 */
object EmojiBar {
    val ORDER = listOf("👍", "❤", "😂", "😮", "😢", "🙏")
    /** Centre of each slot as a fraction of screen width, measured on a 1080 px wide screen. */
    private val X_FRACTION = listOf(0.195, 0.304, 0.408, 0.514, 0.618, 0.727)
    /** The bar's centre sits this far above the bubble's centre, in dp. */
    const val ABOVE_DP = 41

    private fun clean(e: String) = e.replace("\uFE0F", "").trim()

    fun slot(emoji: String): Int = ORDER.indexOf(clean(emoji))

    fun supported(emoji: String): Boolean = slot(emoji) >= 0

    fun xFor(emoji: String, widthPx: Int): Int? =
        slot(emoji).takeIf { it >= 0 }?.let { (X_FRACTION[it] * widthPx).toInt() }

    fun yAbove(bubbleCenterY: Int, density: Float): Int = bubbleCenterY - (ABOVE_DP * density).toInt()
    fun yBelow(bubbleCenterY: Int, density: Float): Int = bubbleCenterY + (ABOVE_DP * density).toInt()

    /** True when [UiNode] subtree of a message row shows [emoji] (text or content-desc). */
    fun shown(row: UiNode, emoji: String): Boolean {
        val e = clean(emoji)
        return row.walk().any { clean(it.text).contains(e) && it.shortId != "message_text" || clean(it.desc).contains(e) }
    }
}

/** Matching a chat-list or picker row to a target. */
object ChatMatch {
    fun rowMatches(name: String, desc: String, target: Target): Boolean = when (target) {
        Target.Self -> ActionLabels.isSelfMarker(name) || ActionLabels.isSelfMarker(desc)
        is Target.Number -> {
            val d = (name + " " + desc).filter { it.isDigit() }
            d.length >= 8 && (d.contains(target.digits) || target.digits.endsWith(d))
        }
    }

    /** True if a conversation header proves this is the chat for [target]. */
    fun headerMatches(header: String?, status: String?, target: Target, selfDigits: String): Boolean {
        val h = header.orEmpty()
        return when (target) {
            Target.Self -> ActionLabels.isSelfMarker(h) || ActionLabels.isSelfMarker(status) ||
                (selfDigits.isNotEmpty() && h.filter { it.isDigit() }.endsWith(selfDigits))
            is Target.Number -> {
                val d = h.filter { it.isDigit() }
                d.length >= 8 && (d == target.digits || target.digits.endsWith(d) || d.endsWith(target.digits))
            }
        }
    }
}
