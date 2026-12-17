package app.wacr.core

import org.json.JSONObject
import java.util.IdentityHashMap

/** A voice-note bubble. [top] orders it on screen; [pressX]/[pressY] is where a long-press selects it. */
data class VoiceBubble(
    val time: String,
    val duration: String?,
    val top: Int,
    val pressX: Int,
    val pressY: Int,
)

/** One bubble scraped from an open WhatsApp conversation. [top] is screen position, not sent on the API. */
data class ChatLine(
    val fromMe: Boolean,
    val sender: String?,
    val text: String,
    val time: String,
    val kind: String,
    val duration: String?,
    val top: Int = 0,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("from_me", fromMe)
        .put("sender", sender ?: JSONObject.NULL)
        .put("text", text)
        .put("time", time)
        .put("kind", kind)
        .put("duration", if (kind == "voice") (duration ?: JSONObject.NULL) else JSONObject.NULL)
}

/** "Read more" folds. Send and the compose box are never a fold, even if a label collides. */
object ReadMore {
    val EXACT = listOf("read more", "اقرأ المزيد", "قراءة المزيد", "عرض المزيد")
    private val DO_NOT_TAP = setOf(
        "send", "send_container", "conversation_send_button", "entry",
        "voice_note_btn", "conversation_entry_action_button",
    )
    private val TRAILING = Regex(
        """(?:\s|\u2026|\.{3})*(?:read more|اقرأ المزيد|قراءة المزيد|عرض المزيد)\s*$""",
        RegexOption.IGNORE_CASE,
    )

    fun isControl(n: UiNode): Boolean {
        if (n.shortId in DO_NOT_TAP) return false
        if (ActionLabels.matches(n.text, ActionLabels.SEND) || ActionLabels.matches(n.desc, ActionLabels.SEND)) return false
        if (n.shortId == "read_more" || n.shortId == "read_more_button") return true
        val t = ActionLabels.norm(n.text)
        val d = ActionLabels.norm(n.desc)
        if (t in EXACT || d in EXACT) return true
        return EXACT.any { label ->
            (t.endsWith(label) && t.length > label.length + 1) ||
                (d.endsWith(label) && d.length > label.length + 1)
        }
    }

    /** True when the fold label is the whole node, so a centre tap hits it. A suffix sits at the bottom. */
    fun exactLabel(n: UiNode): Boolean {
        val t = ActionLabels.norm(n.text)
        val d = ActionLabels.norm(n.desc)
        return n.shortId == "read_more" || n.shortId == "read_more_button" || t in EXACT || d in EXACT
    }

    fun strip(text: String): String = TRAILING.replace(text.trimEnd(), "").trimEnd()
}

/**
 * Accessibility snapshot of an open chat -> message lines, oldest (top of the screen) first.
 * Knows the row ids WhatsApp has used (`conversation_row_*`, `conversation_text_row`, `main_layout`)
 * and falls back to the smallest node that holds both a payload and a timestamp.
 */
object ConversationParser {
    private val MEDIA_IDS = setOf(
        "control_btn", "audio_seekbar", "voice_note", "document_title", "document_container",
        "sticker_image", "image", "thumb", "image_holder", "video_container", "media_container", "caption",
    )
    private val SENDER_IDS = setOf(
        "name_in_group", "name_in_group_tv", "conversation_row_name", "participant_name", "author_name",
    )
    private val DURATION_IDS = setOf("duration", "audio_time", "voice_duration", "ptt_duration", "description")
    private val DELETED = Regex(
        """this message was deleted|you deleted this message|message deleted|تم حذف هذه الرسالة|لقد حذفت هذه الرسالة|تم حذف الرسالة""",
        RegexOption.IGNORE_CASE,
    )
    private val CLOCK = Regex("""\d{1,2}:\d{2}(?::\d{2})?""")

    fun parse(root: UiNode): List<ChatLine> {
        val rows = ArrayList<UiNode>()
        fun walk(n: UiNode) {
            if (isDivider(n)) return
            if (isBubble(n)) {
                rows.add(n)
                return
            }
            n.children.forEach { walk(it) }
        }
        walk(root)
        return rows.mapNotNull { parseRow(it) }.sortedBy { it.top }
    }

    /** Voice bubbles currently on screen, oldest (top) first. */
    fun voiceBubbles(root: UiNode): List<VoiceBubble> {
        val rows = ArrayList<UiNode>()
        fun walk(n: UiNode) {
            if (isDivider(n)) return
            if (isBubble(n)) {
                rows.add(n)
                return
            }
            n.children.forEach { walk(it) }
        }
        walk(root)
        return rows.mapNotNull { voiceBubble(it) }.sortedBy { it.top }
    }

    private fun voiceBubble(row: UiNode): VoiceBubble? {
        val line = parseRow(row) ?: return null
        if (line.kind != "voice") return null
        val body = row.walk().firstOrNull {
            it.shortId in setOf("audio_seekbar", "voice_note", "duration") && it.right > it.left && it.bottom > it.top
        }
        val target = body ?: row
        val pressX = if (body != null) {
            (target.left + target.right) / 2
        } else {
            target.left + (target.right - target.left) * 2 / 3
        }
        val pressY = (target.top + target.bottom) / 2
        return VoiceBubble(line.time, line.duration, row.top, pressX, pressY)
    }

    /**
     * Fold [page] (top-to-bottom) into [acc] (oldest-first). Overlap keeps the longer text, so a
     * "Read more" expand replaces the folded copy. A page with no overlap is older: we scrolled up.
     */
    fun merge(acc: List<ChatLine>, page: List<ChatLine>): List<ChatLine> {
        if (page.isEmpty()) return acc
        if (acc.isEmpty()) return page
        var bestA = -1
        var bestP = -1
        var best = 0
        for (i in acc.indices) {
            for (j in page.indices) {
                var len = 0
                while (i + len < acc.size && j + len < page.size && same(acc[i + len], page[j + len])) len++
                if (len > best) {
                    best = len
                    bestA = i
                    bestP = j
                }
            }
        }
        if (best == 0) {
            val fresh = page.filter { p -> acc.none { same(it, p) } }
            return fresh + acc
        }
        val older = page.take(bestP).filter { p -> acc.none { same(it, p) } }
        val overlap = (0 until best).map { k -> prefer(acc[bestA + k], page[bestP + k]) }
        val newer = page.drop(bestP + best).filter { p -> acc.none { same(it, p) } }
        val head = acc.take(bestA).filter { a -> older.none { same(it, a) } && overlap.none { same(it, a) } }
        val tail = acc.drop(bestA + best).filter { a -> newer.none { same(it, a) } && overlap.none { same(it, a) } }
        return head + older + overlap + tail + newer
    }

    private fun same(a: ChatLine, b: ChatLine): Boolean {
        if (a.kind != b.kind || a.fromMe != b.fromMe || a.time != b.time || a.sender != b.sender) return false
        if (a.kind == "voice" && !a.duration.isNullOrEmpty() && !b.duration.isNullOrEmpty() && a.duration != b.duration) {
            return false
        }
        if (a.text == b.text) return true
        if (a.text.isEmpty() || b.text.isEmpty()) return a.kind != "text"
        return a.text.startsWith(b.text) || b.text.startsWith(a.text)
    }

    private fun prefer(a: ChatLine, b: ChatLine): ChatLine = if (b.text.length > a.text.length) b else a

    private fun parseRow(row: UiNode): ChatLine? {
        val parts = outsideQuote(row)
        val textNodes = parts.filter { it.shortId == "message_text" && it.text.isNotBlank() }
        val body = textNodes.lastOrNull()?.text.orEmpty()
        val kind = kindOf(parts, body)
        val text = ReadMore.strip(textOf(parts, kind, body).trim())
        val time = parts.firstOrNull { it.shortId == "date" || it.shortId == "message_date" }?.text?.trim().orEmpty()
        if (kind == "text" && text.isBlank()) return null
        if (kind == "other" && text.isBlank() && time.isBlank()) return null
        val sender = parts.firstOrNull { it.shortId in SENDER_IDS && it.text.isNotBlank() }?.text?.trim()
        val duration = if (kind == "voice") durationOf(parts) else null
        val fromMe = parts.any { it.shortId == "status" }
        return ChatLine(fromMe, sender?.ifBlank { null }, text, time, kind, duration, row.top)
    }

    private fun textOf(parts: List<UiNode>, kind: String, body: String): String {
        val caption = parts.firstOrNull { it.shortId == "caption" && it.text.isNotBlank() }?.text
        val doc = parts.firstOrNull { it.shortId == "document_title" && it.text.isNotBlank() }?.text
            ?: parts.firstOrNull { it.shortId == "title" && it.text.isNotBlank() }?.text
        return when (kind) {
            "document" -> doc ?: caption ?: body
            "image", "video", "sticker" -> caption ?: body
            "voice" -> ""
            "deleted" -> body.ifBlank { parts.firstOrNull { DELETED.containsMatchIn(it.text) }?.text.orEmpty() }
            else -> body.ifBlank {
                caption ?: doc ?: parts.firstOrNull {
                    it.text.isNotBlank() && it.shortId != "date" && it.shortId != "message_date"
                }?.text.orEmpty()
            }
        }
    }

    private fun kindOf(parts: List<UiNode>, text: String): String {
        val ids = parts.map { it.shortId }
        val blob = parts.joinToString(" ") { "${it.shortId} ${it.desc}" }.lowercase()
        if (ids.any { "delet" in it || "revok" in it } || DELETED.containsMatchIn(text) || parts.any { DELETED.containsMatchIn(it.text) }) {
            return "deleted"
        }
        if (ids.any { it.contains("audio") || it.contains("voice") || it == "control_btn" || it == "audio_seekbar" } ||
            blob.contains("voice message") || blob.contains("رسالة صوتية")
        ) {
            return "voice"
        }
        if (ids.any { "sticker" in it } || blob.contains("sticker") || blob.contains("ملصق")) return "sticker"
        if (ids.any { "video" in it } || Regex("""\bvideo\b""").containsMatchIn(blob) || blob.contains("فيديو")) return "video"
        if (ids.any { it == "image" || it == "thumb" || it == "image_holder" || "photo" in it } ||
            Regex("""\b(photo|image)\b""").containsMatchIn(blob) || blob.contains("صورة")
        ) {
            return "image"
        }
        if (ids.any { "document" in it } || blob.contains("document") || blob.contains("مستند")) return "document"
        if (text.isNotBlank()) return "text"
        return "other"
    }

    private fun durationOf(parts: List<UiNode>): String? {
        val preferred = parts.firstOrNull { n ->
            n.shortId in DURATION_IDS && CLOCK.containsMatchIn(n.text.ifBlank { n.desc })
        }
        if (preferred != null) return CLOCK.find(preferred.text.ifBlank { preferred.desc })!!.value
        return parts.firstNotNullOfOrNull { n ->
            if (n.shortId == "date" || n.shortId == "message_date" || n.shortId == "message_text") null
            else CLOCK.find(n.desc)?.value
        }
    }

    private fun outsideQuote(row: UiNode): List<UiNode> {
        val quote = row.walk().firstOrNull { it.shortId == "quoted_message_holder" } ?: return row.walk().toList()
        val skip = IdentityHashMap<UiNode, Boolean>()
        quote.walk().forEach { skip[it] = true }
        return row.walk().filter { it === row || skip[it] != true }.toList()
    }

    private fun isDivider(n: UiNode): Boolean =
        n.shortId.endsWith("_date_divider") || n.shortId.endsWith("_selection")

    private fun isRowId(id: String): Boolean {
        if (id.isEmpty() || id.endsWith("_date_divider") || id.endsWith("_selection")) return false
        return id.startsWith("conversation_row_") || id.startsWith("conversation_text_row") || id == "main_layout"
    }

    private fun isPayload(n: UiNode): Boolean {
        val id = n.shortId
        if (id == "message_text" && n.text.isNotBlank()) return true
        if (id in MEDIA_IDS) return true
        return id.contains("voice") || id.contains("sticker") || id.contains("audio") || id.contains("document")
    }

    private fun hasPayload(n: UiNode) = n.walk().any { isPayload(it) }
    private fun hasTime(n: UiNode) = n.walk().any { it.shortId == "date" || it.shortId == "message_date" }

    private fun isBubble(n: UiNode): Boolean {
        if (isDivider(n)) return false
        val payload = hasPayload(n)
        val row = isRowId(n.shortId) && hasTime(n)
        if (!payload && !row) return false
        val tighter = n.children.any { c ->
            (hasPayload(c) && (hasTime(c) || isRowId(c.shortId))) || (isRowId(c.shortId) && hasTime(c))
        }
        if (tighter) return false
        return hasTime(n) || isRowId(n.shortId)
    }
}
