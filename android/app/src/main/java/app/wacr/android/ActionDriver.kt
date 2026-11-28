package app.wacr.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import app.wacr.android.WaAccessibilityService.Companion.recycleQuietly
import app.wacr.core.ActionBackend
import app.wacr.core.ActionLabels
import app.wacr.core.ChatMatch
import app.wacr.core.EmojiBar
import app.wacr.core.MessageFinder
import app.wacr.core.MessageRef
import app.wacr.core.Target
import app.wacr.core.TickParser
import app.wacr.core.UiNode
import org.json.JSONObject

/**
 * Message and chat actions by long-pressing / tapping through WhatsApp's own UI. Every flow opens the chat
 * from a whatsapp://send intent, checks the header, acts, verifies the result on screen, then goes home.
 * Labels are matched exactly in English and Arabic, and ids are preferred over labels where WhatsApp has them.
 */
class ActionDriver(
    private val ctx: Context,
    private val relay: Relay,
    private val pause: (Long) -> Unit,
    private val cancelled: () -> Unit,
) : ActionBackend {

    private val pkg get() = relay.config.waPackage
    private fun selfDigits() = relay.config.selfNumber

    private fun digitsFor(t: Target): String? = when (t) {
        is Target.Number -> t.digits
        Target.Self -> selfDigits().ifEmpty { null }
    }

    private class Ctx(val svc: WaAccessibilityService, val out: JSONObject)

    private fun <T> waitFor(ms: Long, f: () -> T?): T? {
        val end = SystemClock.elapsedRealtime() + ms
        while (SystemClock.elapsedRealtime() < end) {
            cancelled()
            f()?.let { return it }
            pause(350)
        }
        return null
    }

    private fun base(action: String, target: Target, digits: String) = JSONObject()
        .put("action", action).put("transport", "android-app")
        .put("contact", if (target is Target.Self) "self" else digits)

    private fun fail(c: Ctx, error: String, detail: String? = null): JSONObject {
        closeSelection(c.svc)
        c.svc.home()
        detail?.let { c.out.put("detail", it) }
        return c.out.put("ok", false).put("error", error)
    }

    private inline fun act(action: String, target: Target, f: (Ctx, String) -> JSONObject): JSONObject {
        val svc = WaAccessibilityService.instance
            ?: return JSONObject().put("ok", false).put("error", "accessibility_not_enabled")
        val digits = digitsFor(target) ?: return JSONObject().put("ok", false).put("error", "self_number_not_set")
        val t0 = SystemClock.elapsedRealtime()
        val c = Ctx(svc, base(action, target, digits))
        return try {
            f(c, digits).put("elapsed_ms", SystemClock.elapsedRealtime() - t0)
        } finally {
            svc.home()
        }
    }

    // ---- shared UI helpers -------------------------------------------------------------------------

    private fun snap(svc: WaAccessibilityService): UiNode? = if (svc.rootPackage() == pkg) svc.snapshot() else null

    private fun openChat(c: Ctx, target: Target, digits: String): Boolean {
        val svc = c.svc
        val before = svc.conversationHeader(pkg)
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse("whatsapp://send?phone=$digits")).setPackage(pkg)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        )
        val ok = waitFor(12_000) {
            val root = snap(svc) ?: return@waitFor null
            val inChat = root.walk().any { it.shortId == "entry" } && root.walk().any { it.shortId == "list" }
            if (!inChat) return@waitFor null
            val header = root.walk().firstOrNull { it.shortId == "conversation_contact_name" }
            val status = root.walk().firstOrNull { it.shortId == "conversation_contact_status" }?.text
            val h = header?.text?.ifEmpty { header.desc }
            if (h == null) return@waitFor null
            if (ChatMatch.headerMatches(h, status, target, selfDigits())) true
            else if (h != before) false else null
        }
        return ok == true
    }

    private fun findAt(svc: WaAccessibilityService, id: String): AccessibilityNodeInfo? = svc.findById("$pkg:id/$id")

    /** Long-press the message and wait for the selection toolbar. Returns the located message. */
    private fun selectMessage(c: Ctx, needle: String, outgoingOnly: Boolean?): MessageRef? {
        val svc = c.svc
        var ref: MessageRef? = null
        for (attempt in 0..3) {
            val root = snap(svc) ?: return null
            ref = MessageFinder.find(root, needle, outgoing = outgoingOnly)
            if (ref != null) break
            if (!svc.scrollConversationUp(pkg)) break
            pause(700)
        }
        val m = ref ?: return null
        c.out.put("matched", JSONObject().put("text", m.text).put("time", m.time).put("outgoing", m.outgoing))
        relay.guard.busyReason()?.let { throw LiveCall(it) }
        if (!svc.longPress(m.centerX, m.centerY)) return null
        val ok = waitFor(4_000) { snap(svc)?.walk()?.any { it.shortId == "action_mode_bar" } == true }
        if (ok != true) return null
        // exactly one message selected
        val count = snap(svc)?.walk()?.firstOrNull { it.shortId == "action_bar_title" }?.text?.trim()
        if (count != null && count != "1") return null
        return m
    }

    private class LiveCall(val reason: String) : Exception(reason)

    private fun closeSelection(svc: WaAccessibilityService) {
        if (snap(svc)?.walk()?.any { it.shortId == "action_mode_bar" } == true) svc.back()
    }

    /** Toolbar button by exact content-desc (selection bar sits above y=300). */
    private fun toolbarButton(svc: WaAccessibilityService, labels: Set<String>): AccessibilityNodeInfo? =
        svc.findNode { n ->
            val d = n.contentDescription?.toString()
            d != null && ActionLabels.matches(d, labels) && n.isVisibleToUser && boundsTop(n) < 300
        }

    private fun boundsTop(n: AccessibilityNodeInfo): Int {
        val r = android.graphics.Rect()
        n.getBoundsInScreen(r)
        return r.top
    }

    private fun clickLabel(svc: WaAccessibilityService, labels: Set<String>): Boolean {
        val n = waitFor(3_000) { toolbarButton(svc, labels) } ?: return false
        return try {
            svc.click(n)
        } finally {
            recycleQuietly(n)
        }
    }

    private fun clickId(svc: WaAccessibilityService, id: String): Boolean {
        val n = waitFor(3_000) { findAt(svc, id) } ?: return false
        return try {
            svc.click(n)
        } finally {
            recycleQuietly(n)
        }
    }

    private fun tickBefore(svc: WaAccessibilityService) = snap(svc)?.let { TickParser.all(it) }.orEmpty()

    private fun setEntryAndSend(c: Ctx, text: String): Boolean {
        val svc = c.svc
        val entry = waitFor(5_000) { findAt(svc, "entry") } ?: return false
        try {
            if (!svc.setText(entry, text)) return false
        } finally {
            recycleQuietly(entry)
        }
        pause(500)
        val send = waitFor(5_000) { svc.findSend(pkg) } ?: return false
        try {
            cancelled()
            relay.guard.busyReason()?.let { throw LiveCall(it) }
            return svc.click(send)
        } finally {
            recycleQuietly(send)
        }
    }

    private fun tickResult(svc: WaAccessibilityService, c: Ctx, before: List<String>) {
        val end = SystemClock.elapsedRealtime() + 15_000
        var last: Pair<String, String>? = null
        while (SystemClock.elapsedRealtime() < end) {
            cancelled()
            val root = snap(svc)
            if (root != null && TickParser.all(root) != before) {
                last = TickParser.newest(root)
                if (last != null && TickParser.isDelivered(last.first)) break
            }
            pause(700)
        }
        val delivered = TickParser.isDelivered(last?.first)
        c.out.put("ok", last != null).put("delivered_tick", delivered).put("tick", last?.first ?: "no-tick-yet")
            .put("tick_desc", last?.second ?: JSONObject.NULL)
    }

    private inline fun guarded(c: Ctx, f: () -> JSONObject): JSONObject = try {
        f()
    } catch (e: LiveCall) {
        fail(c, "LIVE_CALL", e.reason)
    }

    // ---- actions ----------------------------------------------------------------------------------

    override fun replyToMessage(target: Target, needle: String, text: String): JSONObject =
        act("reply_to_message", target) { c, digits ->
            c.out.put("needle", needle).put("text", text)
            guarded(c) {
                if (!openChat(c, target, digits)) return@guarded fail(c, "chat_not_opened")
                if (selectMessage(c, needle, null) == null) return@guarded fail(c, "message_not_found")
                if (!clickLabel(c.svc, ActionLabels.REPLY)) return@guarded fail(c, "reply_button_not_found")
                waitFor(3_000) { if (snap(c.svc)?.walk()?.any { it.shortId == "entry" } == true) true else null }
                val before = tickBefore(c.svc)
                if (!setEntryAndSend(c, text)) return@guarded fail(c, "send_failed")
                c.out.put("send_pressed", true)
                tickResult(c.svc, c, before)
                val quoted = snap(c.svc)?.let { root ->
                    root.walk().filter { it.shortId.startsWith("conversation_row_") }.any { row ->
                        row.walk().any { it.shortId == "message_text" && ActionLabels.norm(it.text) == ActionLabels.norm(text) } &&
                            row.walk().any { it.shortId == "quoted_message_holder" }
                    }
                } == true
                c.out.put("quote_shown", quoted)
                c.out
            }
        }

    override fun reactToMessage(target: Target, needle: String, emoji: String): JSONObject =
        act("react_to_message", target) { c, digits ->
            c.out.put("needle", needle).put("emoji", emoji)
            val dm = ctx.resources.displayMetrics
            val x = EmojiBar.xFor(emoji, dm.widthPixels)
                ?: return@act c.out.put("ok", false).put("error", "emoji_not_supported")
                    .put("detail", "quick reactions only: " + EmojiBar.ORDER.joinToString(" "))
            guarded(c) {
                if (!openChat(c, target, digits)) return@guarded fail(c, "chat_not_opened")
                val m = selectMessage(c, needle, null) ?: return@guarded fail(c, "message_not_found")
                pause(600)
                relay.guard.busyReason()?.let { throw LiveCall(it) }
                val ys = listOf(EmojiBar.yAbove(m.centerY, dm.density), EmojiBar.yBelow(m.centerY, dm.density))
                var shown = false
                for (y in ys) {
                    if (!c.svc.tap(x, y)) continue
                    c.out.put("action_pressed", true)
                    shown = waitFor(4_000) {
                        val root = snap(c.svc) ?: return@waitFor null
                        val gone = root.walk().none { it.shortId == "action_mode_bar" }
                        val row = root.walk().filter { it.shortId.startsWith("conversation_row_") }
                            .firstOrNull { r -> r.walk().any { it.shortId == "message_text" && ActionLabels.norm(it.text) == ActionLabels.norm(m.text) } }
                        if (gone && row != null && EmojiBar.shown(row, emoji)) true else if (gone) false else null
                    } == true
                    if (shown) break
                    closeSelection(c.svc)
                    break
                }
                c.out.put("reaction_shown", shown).put("ok", shown)
                if (!shown) c.out.put("error", "reaction_not_confirmed")
                c.out
            }
        }

    override fun editOutgoing(target: Target, needle: String, text: String): JSONObject =
        act("edit_outgoing", target) { c, digits ->
            c.out.put("needle", needle).put("text", text)
            guarded(c) {
                if (!openChat(c, target, digits)) return@guarded fail(c, "chat_not_opened")
                if (selectMessage(c, needle, true) == null) return@guarded fail(c, "message_not_found")
                if (!clickLabel(c.svc, ActionLabels.EDIT)) {
                    return@guarded fail(c, "edit_not_available", "only your own messages younger than about 15 minutes can be edited")
                }
                waitFor(6_000) {
                    if (snap(c.svc)?.walk()?.any { it.shortId == "edit_composer" || it.shortId == "message_bubble_container" } == true) true else null
                } ?: return@guarded fail(c, "edit_screen_not_shown")
                pause(600)
                if (!setEntryAndSend(c, text)) return@guarded fail(c, "edit_send_failed")
                c.out.put("send_pressed", true)
                val done = waitFor(10_000) {
                    val root = snap(c.svc) ?: return@waitFor null
                    if (root.walk().none { it.shortId == "entry" } || root.walk().none { it.shortId == "list" }) return@waitFor null
                    MessageFinder.find(root, text, outgoing = true)
                }
                c.out.put("ok", done != null).put("edited_text_shown", done != null)
                if (done == null) c.out.put("error", "edit_not_confirmed")
                c.out
            }
        }

    override fun deleteOutgoing(target: Target, needle: String, forMe: Boolean, forMeOk: Boolean): JSONObject =
        act("delete_outgoing", target) { c, digits ->
            c.out.put("needle", needle)
            guarded(c) {
                if (!openChat(c, target, digits)) return@guarded fail(c, "chat_not_opened")
                val m = selectMessage(c, needle, if (forMe) null else true) ?: return@guarded fail(c, "message_not_found")
                if (!clickLabel(c.svc, ActionLabels.DELETE)) return@guarded fail(c, "delete_button_not_found")
                val dialog = waitFor(4_000) { dialogButtons(c.svc).takeIf { it.isNotEmpty() } }
                    ?: return@guarded fail(c, "delete_dialog_not_shown")
                val everyone = dialog.firstOrNull { ActionLabels.matches(it.label, ActionLabels.DELETE_FOR_EVERYONE) }
                val me = dialog.firstOrNull { ActionLabels.matches(it.label, ActionLabels.DELETE_FOR_ME) }
                val pick = when {
                    forMe -> me
                    everyone != null -> everyone
                    forMeOk -> me
                    else -> null
                }
                if (pick == null) {
                    closeDialog(c.svc, dialog)
                    return@guarded fail(c, "delete_for_everyone_unavailable", "pass for_me_ok=true to allow delete for me")
                }
                relay.guard.busyReason()?.let { throw LiveCall(it) }
                if (!c.svc.tapCenter(pick.xy)) return@guarded fail(c, "delete_click_failed")
                c.out.put("action_pressed", true).put("mode", if (pick === everyone) "everyone" else "me")
                val gone = waitFor(8_000) {
                    val root = snap(c.svc) ?: return@waitFor null
                    if (root.walk().none { it.shortId == "list" }) return@waitFor null
                    if (MessageFinder.messages(root).none { it.text == m.text && it.time == m.time }) true else null
                }
                c.out.put("ok", gone == true).put("message_gone", gone == true)
                if (gone != true) c.out.put("error", "delete_not_confirmed")
                c.out
            }
        }

    private class Btn(val xy: Pair<Int, Int>, val label: String)

    /** Visible AlertDialog buttons (button1..button3) with their centres. */
    private fun dialogButtons(svc: WaAccessibilityService): List<Btn> {
        val root = svc.snapshot() ?: return emptyList()
        return root.walk().filter { Regex("button[123]").matches(it.shortId) && it.text.isNotBlank() }
            .map { Btn(((it.left + it.right) / 2) to ((it.top + it.bottom) / 2), it.text) }.toList()
    }

    private fun closeDialog(svc: WaAccessibilityService, buttons: List<Btn>) {
        buttons.firstOrNull { ActionLabels.norm(it.label) in setOf("cancel", "إلغاء", "الغاء") }?.let { svc.tapCenter(it.xy) }
            ?: svc.back()
    }

    override fun forwardMessage(from: Target, needle: String, to: Target): JSONObject =
        act("forward_message", from) { c, digits ->
            c.out.put("needle", needle)
                .put("to_contact", if (to is Target.Self) "self" else (to as Target.Number).digits)
            val toDigits = digitsFor(to) ?: return@act c.out.put("ok", false).put("error", "self_number_not_set")
            guarded(c) {
                if (!openChat(c, from, digits)) return@guarded fail(c, "chat_not_opened")
                val countBefore = snap(c.svc)?.let { MessageFinder.count(it, needle) } ?: 0
                val m = selectMessage(c, needle, null) ?: return@guarded fail(c, "message_not_found")
                if (!clickLabel(c.svc, ActionLabels.FORWARD)) return@guarded fail(c, "forward_button_not_found")
                val picker = waitFor(6_000) { if (snap(c.svc)?.walk()?.any { it.shortId == "contactpicker_row_container" || it.shortId == "menuitem_search" } == true) true else null }
                    ?: return@guarded fail(c, "forward_picker_not_shown")
                // search for the destination by number, then tap the matching row
                val search = waitFor(3_000) { findSearchButton(c.svc) } ?: return@guarded fail(c, "picker_search_not_found")
                try { c.svc.click(search) } finally { recycleQuietly(search) }
                val box = waitFor(3_000) { findAt(c.svc, "search_src_text") } ?: return@guarded fail(c, "picker_search_box_not_found")
                try { c.svc.setText(box, toDigits) } finally { recycleQuietly(box) }
                pause(1500)
                val row = waitFor(5_000) { pickerRow(snap(c.svc), to) } ?: return@guarded fail(c, "forward_target_not_found")
                if (!c.svc.tapCenter(row)) return@guarded fail(c, "forward_row_click_failed")
                pause(800)
                relay.guard.busyReason()?.let { throw LiveCall(it) }
                val send = waitFor(4_000) { findAt(c.svc, "send") } ?: return@guarded fail(c, "forward_send_not_found")
                try {
                    cancelled()
                    if (!c.svc.click(send)) return@guarded fail(c, "forward_send_failed")
                } finally {
                    recycleQuietly(send)
                }
                c.out.put("send_pressed", true).put("picker_shown", picker)
                val ok = waitFor(12_000) {
                    val root = snap(c.svc) ?: return@waitFor null
                    if (root.walk().none { it.shortId == "list" }) return@waitFor null
                    if (from == to && MessageFinder.count(root, m.text) > countBefore) true
                    else if (from != to) true else null
                }
                c.out.put("ok", ok == true)
                if (from == to) c.out.put("copies_before", countBefore).put("copies_after", snap(c.svc)?.let { MessageFinder.count(it, m.text) } ?: -1)
                if (ok != true) c.out.put("error", "forward_not_confirmed")
                c.out
            }
        }

    private fun findSearchButton(svc: WaAccessibilityService): AccessibilityNodeInfo? =
        svc.findById("$pkg:id/menuitem_search") ?: svc.findNode { n ->
            ActionLabels.matches(n.contentDescription?.toString(), ActionLabels.SEARCH) && n.isVisibleToUser
        }

    private fun pickerRow(root: UiNode?, to: Target): Pair<Int, Int>? {
        root ?: return null
        for (r in root.walk().filter { it.shortId == "contactpicker_row_container" }) {
            val name = r.walk().firstOrNull { it.shortId == "contactpicker_row_name" }?.text.orEmpty()
            if (ChatMatch.rowMatches(name, r.desc, to)) return ((r.left + r.right) / 2) to ((r.top + r.bottom) / 2)
        }
        return null
    }

    override fun archiveChat(target: Target, unarchive: Boolean): JSONObject =
        act(if (unarchive) "unarchive_chat" else "archive_chat", target) { c, _ ->
            guarded(c) {
                if (!toChatList(c.svc)) return@guarded fail(c, "chat_list_not_reached")
                if (unarchive && !openArchived(c.svc)) return@guarded fail(c, "archived_list_not_found")
                val row = waitFor(5_000) { chatRow(snap(c.svc), target) }
                    ?: return@guarded fail(c, if (unarchive) "chat_not_in_archive" else "chat_not_in_list")
                relay.guard.busyReason()?.let { throw LiveCall(it) }
                if (!c.svc.longPress(row.first, row.second)) return@guarded fail(c, "long_press_failed")
                val labels = if (unarchive) ActionLabels.UNARCHIVE else ActionLabels.ARCHIVE
                val btn = waitFor(4_000) {
                    findAt(c.svc, "menuitem_conversations_archive")
                        ?: toolbarButton(c.svc, labels)
                } ?: return@guarded fail(c, "archive_button_not_found")
                try {
                    val d = btn.contentDescription?.toString()
                    c.out.put("button_label", d ?: JSONObject.NULL)
                    if (d != null && !ActionLabels.matches(d, labels)) {
                        return@guarded fail(c, if (unarchive) "chat_is_not_archived" else "chat_already_archived", d)
                    }
                    if (!c.svc.click(btn)) return@guarded fail(c, "archive_click_failed")
                } finally {
                    recycleQuietly(btn)
                }
                c.out.put("action_pressed", true)
                if (unarchive) {
                    // the archive screen empties and WhatsApp may leave it or not; get to the main list, then look for the row
                    pause(1500)
                    if (snap(c.svc)?.walk()?.none { it.shortId == "fab" } == true) c.svc.back()
                    val back = waitFor(8_000) {
                        val root = snap(c.svc) ?: return@waitFor null
                        if (root.walk().none { it.shortId == "fab" }) return@waitFor null
                        if (chatRow(root, target) != null) true else null
                    }
                    c.out.put("ok", back == true).put("chat_in_main_list", back == true)
                    if (back != true) c.out.put("error", "unarchive_not_confirmed")
                    return@guarded c.out
                }
                val gone = waitFor(6_000) {
                    val root = snap(c.svc) ?: return@waitFor null
                    if (root.walk().none { it.shortId == "conversations_row_contact_name" || it.shortId == "fab" }) return@waitFor null
                    if (chatRow(root, target) == null) true else null
                }
                c.out.put("ok", gone == true).put("chat_left_list", gone == true)
                if (gone != true) c.out.put("error", "archive_not_confirmed")
                c.out
            }
        }

    private fun chatRow(root: UiNode?, target: Target): Pair<Int, Int>? {
        root ?: return null
        for (r in root.walk().filter { it.shortId == "contact_row_container" }) {
            val name = r.walk().firstOrNull { it.shortId == "conversations_row_contact_name" }
            val label = name?.text.orEmpty()
            if (ChatMatch.rowMatches(label, name?.desc.orEmpty(), target)) {
                return ((r.left + r.right) / 2) to ((r.top + r.bottom) / 2)
            }
        }
        return null
    }

    private fun toChatList(svc: WaAccessibilityService): Boolean {
        for (i in 0..6) {
            val root = snap(svc)
            if (root != null && root.walk().any { it.shortId == "conversations_row_contact_name" || it.shortId == "fab" } &&
                root.walk().none { it.shortId == "action_mode_bar" }
            ) return true
            if (root == null) {
                ctx.startActivity(
                    ctx.packageManager.getLaunchIntentForPackage(pkg)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        ?: return false,
                )
                pause(2000)
                continue
            }
            svc.back()
            pause(900)
        }
        return false
    }

    private fun openArchived(svc: WaAccessibilityService): Boolean {
        val node = waitFor(4_000) {
            svc.findNode { n ->
                (ActionLabels.matches(n.text?.toString(), ActionLabels.ARCHIVED_ROW) ||
                    ActionLabels.matches(n.contentDescription?.toString(), ActionLabels.ARCHIVED_ROW)) && n.isVisibleToUser
            }
        } ?: return false
        val ok = try { svc.click(node) } finally { recycleQuietly(node) }
        pause(1500)
        return ok
    }
}
