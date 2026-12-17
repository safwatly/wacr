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
import app.wacr.core.LocateResult
import app.wacr.core.MessageFinder
import app.wacr.core.MessageRef
import app.wacr.core.ScreenGate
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
            // A blocked background start never brought WhatsApp up; don't press Home on whatever is in front.
            if (c.out.optString("error") != "background_start_blocked") svc.home()
        }
    }

    // ---- shared UI helpers -------------------------------------------------------------------------

    private fun snap(svc: WaAccessibilityService): UiNode? = if (svc.rootPackage() == pkg) svc.snapshot() else null

    /** null when the intended chat is open. Otherwise an error code; nothing was typed. */
    private fun openChat(c: Ctx, target: Target, digits: String): String? {
        val svc = c.svc
        val before = svc.conversationHeader(pkg)
        var sawWa = false
        var sawHeader = false
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse("whatsapp://send?phone=$digits")).setPackage(pkg)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        )
        val ok = waitFor(12_000) {
            if (svc.rootPackage() == pkg) sawWa = true else return@waitFor null
            val root = snap(svc) ?: return@waitFor null
            val inChat = root.walk().any { it.shortId == "entry" } && root.walk().any { it.shortId == "list" }
            if (!inChat) return@waitFor null
            val header = root.walk().firstOrNull { it.shortId == "conversation_contact_name" }
            val status = root.walk().firstOrNull { it.shortId == "conversation_contact_status" }?.text
            val h = header?.text?.ifEmpty { header.desc }
            val verdict = ChatMatch.openedIntended(h, status, target, selfDigits(), before)
            if (verdict == true) return@waitFor true
            if (!h.isNullOrBlank()) sawHeader = true
            null
        }
        return when {
            ok == true -> null
            !sawWa -> "background_start_blocked"
            sawHeader -> "chat_not_verified"
            else -> "chat_not_opened"
        }
    }

    /** Map an [openChat] / launch error onto the response. Background-blocked leaves the current app alone. */
    private fun openFailure(c: Ctx, err: String?): JSONObject? {
        if (err == null) return null
        if (err == "background_start_blocked") {
            c.out.put("detail", ScreenGate.BACKGROUND_HINT)
            return c.out.put("ok", false).put("error", err)
        }
        return fail(c, err)
    }

    private fun findAt(svc: WaAccessibilityService, id: String): AccessibilityNodeInfo? = svc.findById("$pkg:id/$id")

    /** Long-press the message and wait for the selection toolbar. Returns the located message. */
    private fun selectMessage(c: Ctx, needle: String, outgoingOnly: Boolean?, time: String? = null): MessageRef? {
        val svc = c.svc
        var found: LocateResult = LocateResult.None
        for (attempt in 0..3) {
            cancelled()
            val root = snap(svc) ?: return null
            found = MessageFinder.locate(root, needle, time = time, outgoing = outgoingOnly)
            if (found is LocateResult.Found || found is LocateResult.Ambiguous) break
            if (!svc.scrollConversationUp(pkg)) break
            pause(700)
        }
        when (found) {
            is LocateResult.None -> return null
            is LocateResult.Ambiguous -> {
                c.out.put("error", "ambiguous_message")
                    .put("detail", "several messages match that needle; pass time to pick one, or a longer exact phrase")
                return null
            }
            is LocateResult.Found -> {}
        }
        val m = (found as LocateResult.Found).message
        c.out.put("matched", JSONObject().put("text", m.text).put("time", m.time).put("outgoing", m.outgoing))
        relay.guard.busyReason()?.let { throw LiveCall(it) }
        if (!svc.longPress(m.centerX, m.centerY)) return null
        val ok = waitFor(4_000) { snap(svc)?.walk()?.any { it.shortId == "action_mode_bar" } == true }
        if (ok != true) return null
        // exactly one message selected ("1" or "1 selected")
        val count = snap(svc)?.walk()?.firstOrNull { it.shortId == "action_bar_title" }?.text?.trim().orEmpty()
        if (count.isNotEmpty() && !count.matches(Regex("""1(\s+\S+)?"""))) return null
        return m
    }

    private fun failSelect(c: Ctx): JSONObject =
        fail(c, c.out.optString("error").ifEmpty { "message_not_found" }, c.out.optString("detail").ifEmpty { null })

    private class LiveCall(val reason: String) : Exception(reason)

    private fun closeSelection(svc: WaAccessibilityService) {
        if (snap(svc)?.walk()?.any { it.shortId == "action_mode_bar" } == true) svc.back()
    }

    /** A labelled control inside the selection / action-mode bar, tapped by its centre. */
    private fun toolbarHit(svc: WaAccessibilityService, labels: Set<String>): Pair<Int, Int>? {
        val root = snap(svc) ?: return null
        val bar = root.walk().firstOrNull { it.shortId == "action_mode_bar" } ?: return null
        val btn = bar.walk().firstOrNull {
            ActionLabels.matches(it.desc, labels) || ActionLabels.matches(it.text, labels)
        } ?: return null
        if (btn.right <= btn.left || btn.bottom <= btn.top) return null
        return ((btn.left + btn.right) / 2) to ((btn.top + btn.bottom) / 2)
    }

    private fun clickLabel(svc: WaAccessibilityService, labels: Set<String>): Boolean {
        val xy = waitFor(3_000) { toolbarHit(svc, labels) } ?: return false
        return svc.tapCenter(xy)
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

    override fun replyToMessage(target: Target, needle: String, text: String, time: String?): JSONObject =
        act("reply_to_message", target) { c, digits ->
            c.out.put("needle", needle).put("text", text)
            guarded(c) {
                openFailure(c, openChat(c, target, digits))?.let { return@guarded it }
                if (selectMessage(c, needle, null, time) == null) return@guarded failSelect(c)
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
                if (!quoted) {
                    c.out.put("ok", false).put("error", "quote_not_shown")
                }
                c.out
            }
        }

    override fun reactToMessage(target: Target, needle: String, emoji: String, time: String?): JSONObject =
        act("react_to_message", target) { c, digits ->
            c.out.put("needle", needle).put("emoji", emoji)
            val dm = ctx.resources.displayMetrics
            val x = EmojiBar.xFor(emoji, dm.widthPixels)
                ?: return@act c.out.put("ok", false).put("error", "emoji_not_supported")
                    .put("detail", "quick reactions only: " + EmojiBar.ORDER.joinToString(" "))
            guarded(c) {
                openFailure(c, openChat(c, target, digits))?.let { return@guarded it }
                val m = selectMessage(c, needle, null, time) ?: return@guarded failSelect(c)
                pause(600)
                relay.guard.busyReason()?.let { throw LiveCall(it) }
                val forbidden = forbiddenTapBands(c.svc)
                val ys = listOf(EmojiBar.yAbove(m.centerY, dm.density), EmojiBar.yBelow(m.centerY, dm.density))
                    .filter { y -> y >= 0 && forbidden.none { y in it } }
                var shown = false
                for (y in ys) {
                    if (dialogButtons(c.svc).isNotEmpty() || pickerVisible(c.svc)) {
                        closeDialog(c.svc, dialogButtons(c.svc))
                        return@guarded fail(c, "reaction_hit_wrong_control")
                    }
                    if (!c.svc.tap(x, y)) continue
                    c.out.put("action_pressed", true)
                    shown = waitFor(4_000) {
                        val root = snap(c.svc) ?: return@waitFor null
                        if (dialogButtons(c.svc).isNotEmpty() || pickerVisible(c.svc)) return@waitFor false
                        val gone = root.walk().none { it.shortId == "action_mode_bar" }
                        val row = matchingRow(root, m)
                        if (gone && row != null && EmojiBar.shown(row, emoji)) true else if (gone) false else null
                    } == true
                    if (shown) break
                    closeSelection(c.svc)
                    // try the other Y only if we did not land in a dangerous UI
                    if (dialogButtons(c.svc).isNotEmpty() || pickerVisible(c.svc)) {
                        closeDialog(c.svc, dialogButtons(c.svc))
                        return@guarded fail(c, "reaction_hit_wrong_control")
                    }
                }
                c.out.put("reaction_shown", shown).put("ok", shown)
                if (!shown) c.out.put("error", "reaction_not_confirmed")
                c.out
            }
        }

    override fun editOutgoing(target: Target, needle: String, text: String, time: String?): JSONObject =
        act("edit_outgoing", target) { c, digits ->
            c.out.put("needle", needle).put("text", text)
            guarded(c) {
                openFailure(c, openChat(c, target, digits))?.let { return@guarded it }
                if (selectMessage(c, needle, true, time) == null) return@guarded failSelect(c)
                if (!clickLabel(c.svc, ActionLabels.EDIT)) {
                    return@guarded fail(c, "edit_not_available", "only your own messages younger than about 15 minutes can be edited")
                }
                waitFor(6_000) {
                    if (snap(c.svc)?.walk()?.any { it.shortId == "edit_composer" || it.shortId == "message_bubble_container" } == true) true else null
                } ?: return@guarded fail(c, "edit_screen_not_shown")
                pause(600)
                if (!setEntryAndSend(c, text)) return@guarded fail(c, "edit_send_failed")
                c.out.put("send_pressed", true)
                val want = ActionLabels.norm(text)
                val done = waitFor(10_000) {
                    val root = snap(c.svc) ?: return@waitFor null
                    if (root.walk().none { it.shortId == "entry" } || root.walk().none { it.shortId == "list" }) return@waitFor null
                    if (MessageFinder.messages(root).any { it.outgoing && ActionLabels.norm(it.text) == want }) true else null
                }
                c.out.put("ok", done == true).put("edited_text_shown", done == true)
                if (done != true) c.out.put("error", "edit_not_confirmed")
                c.out
            }
        }

    override fun deleteOutgoing(target: Target, needle: String, forMe: Boolean, forMeOk: Boolean, time: String?): JSONObject =
        act("delete_outgoing", target) { c, digits ->
            c.out.put("needle", needle)
            guarded(c) {
                openFailure(c, openChat(c, target, digits))?.let { return@guarded it }
                val m = selectMessage(c, needle, if (forMe) null else true, time) ?: return@guarded failSelect(c)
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

    override fun forwardMessage(from: Target, needle: String, to: Target, time: String?): JSONObject =
        act("forward_message", from) { c, digits ->
            c.out.put("needle", needle)
                .put("to_contact", if (to is Target.Self) "self" else (to as Target.Number).digits)
            val toDigits = digitsFor(to) ?: return@act c.out.put("ok", false).put("error", "self_number_not_set")
            guarded(c) {
                openFailure(c, openChat(c, from, digits))?.let { return@guarded it }
                val fromTitle = snap(c.svc)?.walk()?.firstOrNull { it.shortId == "conversation_contact_name" }
                    ?.let { it.text.ifEmpty { it.desc } }
                val countBefore = snap(c.svc)?.let { MessageFinder.count(it, needle) } ?: 0
                val m = selectMessage(c, needle, null, time) ?: return@guarded failSelect(c)
                if (!clickLabel(c.svc, ActionLabels.FORWARD)) return@guarded fail(c, "forward_button_not_found")
                val picker = waitFor(6_000) { if (pickerVisible(c.svc)) true else null }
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
                    if (root.walk().none { it.shortId == "list" } || root.walk().none { it.shortId == "entry" }) return@waitFor null
                    val header = root.walk().firstOrNull { it.shortId == "conversation_contact_name" }
                    val status = root.walk().firstOrNull { it.shortId == "conversation_contact_status" }?.text
                    val h = header?.text?.ifEmpty { header.desc }
                    val toOk = ChatMatch.headerMatches(h, status, to, selfDigits())
                    val leftSource = from != to && h != null && fromTitle != null && h != fromTitle
                    if (from == to) {
                        if (MessageFinder.count(root, m.text) > countBefore) true else null
                    } else {
                        if (!toOk && !leftSource) return@waitFor null
                        if (MessageFinder.messages(root).any { ActionLabels.norm(it.text) == ActionLabels.norm(m.text) }) true else null
                    }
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

    private fun pickerVisible(svc: WaAccessibilityService): Boolean =
        snap(svc)?.walk()?.any { it.shortId == "contactpicker_row_container" || it.shortId == "menuitem_search" } == true

    private fun pickerRow(root: UiNode?, to: Target): Pair<Int, Int>? {
        root ?: return null
        val rows = root.walk().filter { it.shortId == "contactpicker_row_container" }.toList()
        fun center(r: UiNode) = ((r.left + r.right) / 2) to ((r.top + r.bottom) / 2)
        fun blob(r: UiNode) = r.walk().joinToString(" ") { it.text + " " + it.desc }
        val matched = rows.filter { r ->
            val name = r.walk().firstOrNull { it.shortId == "contactpicker_row_name" }?.text.orEmpty()
            ChatMatch.rowMatches(name, blob(r), to)
        }
        if (matched.size == 1) return center(matched[0])
        // After typing the full number, a single leftover row is the search hit (may be a saved name).
        if (matched.isEmpty() && rows.size == 1) return center(rows[0])
        return null
    }

    private fun matchingRow(root: UiNode, m: MessageRef): UiNode? =
        root.walk().filter { it.shortId.startsWith("conversation_row_") }.firstOrNull { row ->
            row.walk().any { it.shortId == "message_text" && ActionLabels.norm(it.text) == ActionLabels.norm(m.text) } &&
                (m.time.isEmpty() || row.walk().any { it.shortId == "date" && it.text.trim() == m.time.trim() })
        }

    /** Vertical bands we must not tap when aiming at the reaction bar (toolbar / compose). */
    private fun forbiddenTapBands(svc: WaAccessibilityService): List<IntRange> {
        val root = snap(svc) ?: return emptyList()
        val bands = ArrayList<IntRange>()
        root.walk().firstOrNull { it.shortId == "action_mode_bar" }?.let { bands.add(it.top..it.bottom) }
        root.walk().firstOrNull { it.shortId == "entry" }?.let { bands.add((it.top - 24)..(it.bottom + 24)) }
        return bands
    }

    override fun archiveChat(target: Target, unarchive: Boolean): JSONObject =
        act(if (unarchive) "unarchive_chat" else "archive_chat", target) { c, _ ->
            guarded(c) {
                openFailure(c, toChatList(c.svc))?.let { return@guarded it }
                if (unarchive && !openArchived(c.svc)) return@guarded fail(c, "archived_list_not_found")
                val row = waitFor(5_000) { chatRow(snap(c.svc), target) }
                    ?: return@guarded fail(c, if (unarchive) "chat_not_in_archive" else "chat_not_in_list")
                relay.guard.busyReason()?.let { throw LiveCall(it) }
                if (!c.svc.longPress(row.first, row.second)) return@guarded fail(c, "long_press_failed")
                val labels = if (unarchive) ActionLabels.UNARCHIVE else ActionLabels.ARCHIVE
                val idBtn = waitFor(4_000) { findAt(c.svc, "menuitem_conversations_archive") }
                if (idBtn != null) {
                    try {
                        val d = idBtn.contentDescription?.toString()
                        c.out.put("button_label", d ?: JSONObject.NULL)
                        if (d != null && !ActionLabels.matches(d, labels)) {
                            return@guarded fail(c, if (unarchive) "chat_is_not_archived" else "chat_already_archived", d)
                        }
                        if (!c.svc.click(idBtn)) return@guarded fail(c, "archive_click_failed")
                    } finally {
                        recycleQuietly(idBtn)
                    }
                } else {
                    val xy = waitFor(1_000) { toolbarHit(c.svc, labels) }
                        ?: return@guarded fail(c, "archive_button_not_found")
                    if (!c.svc.tapCenter(xy)) return@guarded fail(c, "archive_click_failed")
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
        val rows = root.walk().filter { it.shortId == "contact_row_container" }.toList()
        val matched = rows.filter { r ->
            val name = r.walk().firstOrNull { it.shortId == "conversations_row_contact_name" }
            val blob = r.walk().joinToString(" ") { it.text + " " + it.desc }
            ChatMatch.rowMatches(name?.text.orEmpty(), blob, target)
        }
        if (matched.size != 1) return null
        val r = matched[0]
        return ((r.left + r.right) / 2) to ((r.top + r.bottom) / 2)
    }

    /** null when the chat list is in front. */
    private fun toChatList(svc: WaAccessibilityService): String? {
        var sawWa = svc.rootPackage() == pkg
        for (i in 0..6) {
            val root = snap(svc)
            if (root != null && svc.rootPackage() == pkg &&
                root.walk().any { it.shortId == "conversations_row_contact_name" || it.shortId == "fab" } &&
                root.walk().none { it.shortId == "action_mode_bar" }
            ) return null
            if (root == null || svc.rootPackage() != pkg) {
                val intent = ctx.packageManager.getLaunchIntentForPackage(pkg)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ?: return "wa_not_installed"
                ctx.startActivity(intent)
                val front = waitFor(8_000) { if (svc.rootPackage() == pkg) true else null }
                if (front == true) sawWa = true else if (!sawWa) return "background_start_blocked"
                continue
            }
            svc.back()
            pause(900)
        }
        return if (sawWa) "chat_list_not_reached" else "background_start_blocked"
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
