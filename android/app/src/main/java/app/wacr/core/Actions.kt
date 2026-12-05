package app.wacr.core

import org.json.JSONObject
import java.text.Normalizer

/** Message-level and chat-level actions beyond send. Implemented over the accessibility service. */
interface ActionBackend {
    /** Quote the message matching [needle] and send [text] as the reply. Sets send_pressed. */
    fun replyToMessage(target: Target, needle: String, text: String, time: String? = null): JSONObject
    /** React to the message matching [needle] with [emoji]. Sets action_pressed. */
    fun reactToMessage(target: Target, needle: String, emoji: String, time: String? = null): JSONObject
    /** Replace the text of one of our own recent messages. Sets send_pressed. */
    fun editOutgoing(target: Target, needle: String, text: String, time: String? = null): JSONObject
    /** Delete a message. [forMe] forces delete-for-me; [forMeOk] allows falling back to it. Sets action_pressed. */
    fun deleteOutgoing(target: Target, needle: String, forMe: Boolean, forMeOk: Boolean, time: String? = null): JSONObject
    /** Forward the message matching [needle] in [from] to [to]. Sets send_pressed. */
    fun forwardMessage(from: Target, needle: String, to: Target, time: String? = null): JSONObject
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
    val SHARE = setOf("share", "مشاركة", "شارك")
    val MORE = setOf("more", "more options", "المزيد", "مزيد")
    val SEARCH = setOf("search", "بحث")
    val ARCHIVED_ROW = setOf("archived", "المؤرشفة", "المحادثات المؤرشفة", "الأرشيف")
    val SELF_STATUS = setOf("message yourself", "رسالة لنفسك", "رسائل لنفسك")
    private val SELF_MARK = Regex("""\((you|أنت|انت)\)""", RegexOption.IGNORE_CASE)

    fun norm(s: String?): String =
        Normalizer.normalize(s.orEmpty(), Normalizer.Form.NFKC)
            .replace(Regex("[\\u200b-\\u200f\\u202a-\\u202e]"), "")
            .trim().lowercase()

    fun matches(s: String?, labels: Set<String>): Boolean = norm(s) in labels.map { norm(it) }

    /** Exact Share label. Forward, Send, and "share to status" are not Share. */
    fun isShare(s: String?): Boolean {
        val n = norm(s).trimEnd('.', '…', ' ')
        if (n.isEmpty() || matches(n, FORWARD) || matches(n, SEND)) return false
        return SHARE.any { norm(it) == n }
    }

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

sealed class LocateResult {
    data class Found(val message: MessageRef) : LocateResult()
    object None : LocateResult()
    object Ambiguous : LocateResult()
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
     * Locate the message matching [needle].
     * Exact text matches: the newest exact match wins.
     * Contains fallback: only if exactly one visible message contains the needle (no exact match).
     * Several contains-only hits are [LocateResult.Ambiguous] so we never long-press the wrong bubble.
     * [time] (e.g. "19:50") narrows to that timestamp, [outgoing] to our own / incoming messages.
     */
    fun locate(root: UiNode, needle: String, time: String? = null, outgoing: Boolean? = null): LocateResult {
        val n = ActionLabels.norm(needle)
        if (n.isEmpty()) return LocateResult.None
        var all = messages(root)
        if (outgoing != null) all = all.filter { it.outgoing == outgoing }
        if (!time.isNullOrBlank()) all = all.filter { it.time.trim() == time.trim() }
        val exact = all.filter { ActionLabels.norm(it.text) == n }
        if (exact.isNotEmpty()) return LocateResult.Found(exact.last())
        val contains = all.filter { n in ActionLabels.norm(it.text) }
        return when (contains.size) {
            0 -> LocateResult.None
            1 -> LocateResult.Found(contains[0])
            else -> LocateResult.Ambiguous
        }
    }

    fun find(root: UiNode, needle: String, time: String? = null, outgoing: Boolean? = null): MessageRef? =
        (locate(root, needle, time, outgoing) as? LocateResult.Found)?.message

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

/** How [ChatMatch.readOpened] accepted a conversation. Sends do not use this. */
sealed class ReadOpen {
    data class Ok(val verifiedBy: String) : ReadOpen()
    object Waiting : ReadOpen()
    object NotVerified : ReadOpen()

    companion object {
        const val DIGITS = "digits"
        const val HEADER_CHANGED = "header_changed"
        const val FRESH_OPEN = "fresh_open"
    }
}

/** Matching a chat-list or picker row to a target. */
object ChatMatch {
    fun rowMatches(name: String, desc: String, target: Target): Boolean = when (target) {
        Target.Self -> ActionLabels.isSelfMarker(name) || ActionLabels.isSelfMarker(desc)
        is Target.Number -> digitsMatch(name + " " + desc, target.digits)
    }

    /** True if a conversation header proves this is the chat for [target]. */
    fun headerMatches(header: String?, status: String?, target: Target, selfDigits: String): Boolean {
        val h = header.orEmpty()
        return when (target) {
            Target.Self -> ActionLabels.isSelfMarker(h) || ActionLabels.isSelfMarker(status) ||
                (selfDigits.isNotEmpty() && digitsMatch(h + " " + status.orEmpty(), selfDigits))
            is Target.Number -> digitsMatch(h + " " + status.orEmpty(), target.digits)
        }
    }

    /**
     * After a whatsapp://send intent: true = this is the intended chat, false = a different chat,
     * null = still waiting. A header change with no digits is accepted: saved contacts show a name.
     * A named header with no previous header stays unproven. Sends rely on that, because they can
     * also check the prefilled text. Reads use [readOpened] instead.
     */
    fun openedIntended(header: String?, status: String?, target: Target, selfDigits: String, beforeHeader: String?): Boolean? {
        val h = header?.trim()?.ifEmpty { null } ?: return null
        if (headerMatches(h, status, target, selfDigits)) return true
        if (beforeHeader != null && h != beforeHeader) return true
        return null
    }

    /** Open a chat without prefilling the compose box. No `text` query key, so a read cannot type. */
    fun readUri(digits: String): String = "whatsapp://send?phone=$digits"

    /**
     * Read-only open check. The caller has already seen this intent bring WhatsApp to the foreground
     * and a conversation (`entry` / `list`) on screen. A saved contact's header is a name, and a read
     * has no prefilled text, so a non-empty header is accepted when nothing was open before
     * ([ReadOpen.FRESH_OPEN]) or when it replaced a different header ([ReadOpen.HEADER_CHANGED]).
     * The same named chat that was already open, with no digit match, is [ReadOpen.NotVerified].
     * [ReadOpen.Waiting] means the header is not on screen yet.
     */
    fun readOpened(header: String?, status: String?, target: Target, selfDigits: String, beforeHeader: String?): ReadOpen {
        val h = header?.trim()?.ifEmpty { null } ?: return ReadOpen.Waiting
        if (headerMatches(h, status, target, selfDigits)) return ReadOpen.Ok(ReadOpen.DIGITS)
        val before = beforeHeader?.trim()?.ifEmpty { null }
        if (before == null) return ReadOpen.Ok(ReadOpen.FRESH_OPEN)
        if (h != before) return ReadOpen.Ok(ReadOpen.HEADER_CHANGED)
        return ReadOpen.NotVerified
    }

    /**
     * Compare a displayed string with a target number. Digit runs and formatted phone chunks
     * are tested separately so two short numbers in a row are not concatenated into a false hit.
     * A suffix match is allowed only when the shared tail is at least 10 digits.
     */
    fun digitsMatch(displayed: String, targetDigits: String): Boolean {
        if (targetDigits.length < 8) return false
        return digitCandidates(displayed).any { d ->
            d == targetDigits || (minOf(d.length, targetDigits.length) >= 10 && (d.endsWith(targetDigits) || targetDigits.endsWith(d)))
        }
    }

    private val PHONE_CHUNK = Regex("""\+?\d[\d\s\-().]{6,}\d""")
    private val LONG_RUN = Regex("""\d{8,}""")

    internal fun digitCandidates(displayed: String): List<String> {
        val out = ArrayList<String>()
        val compact = displayed.filter { it.isDigit() }
        if (displayed.count { it.isLetter() } == 0 && compact.length >= 8) out.add(compact)
        for (m in PHONE_CHUNK.findAll(displayed)) {
            val d = m.value.filter { it.isDigit() }
            if (d.length >= 8) out.add(d)
        }
        for (m in LONG_RUN.findAll(displayed)) out.add(m.value)
        return out.distinct()
    }
}
