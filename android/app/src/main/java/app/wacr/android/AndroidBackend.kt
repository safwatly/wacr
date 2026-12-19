package app.wacr.android

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.app.RemoteInput
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.FileProvider
import app.wacr.android.WaAccessibilityService.Companion.recycleQuietly
import app.wacr.core.ActionBackend
import app.wacr.core.ActionLabels
import app.wacr.core.Backend
import app.wacr.core.ChatLine
import app.wacr.core.ChatListParser
import app.wacr.core.ChatMatch
import app.wacr.core.ChatUpdate
import app.wacr.core.ConversationParser
import app.wacr.core.Payload
import app.wacr.core.ReadMore
import app.wacr.core.ReadOpen
import app.wacr.core.ScreenBox
import app.wacr.core.ScreenGate
import app.wacr.core.ScreenProbe
import app.wacr.core.ShareReveal
import app.wacr.core.ShareSheet
import app.wacr.core.Target
import app.wacr.core.TickParser
import app.wacr.core.UiNode
import app.wacr.core.VoiceBubble
import app.wacr.core.VoiceNotePicker
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Drives WhatsApp through the accessibility service. One UI action at a time. */
class AndroidBackend(
    private val ctx: Context,
    private val relay: Relay,
    private val screen: ScreenProbe,
) : Backend, ActionBackend {
    private val ui = Executors.newSingleThreadExecutor()
    private val driver = ActionDriver(ctx, relay, ::pause, ::cancelled)
    private val voiceFiles = WhatsAppVoiceStore()

    override fun replyToMessage(target: Target, needle: String, text: String, time: String?) =
        screenProblem() ?: onUi(150) { driver.replyToMessage(target, needle, text, time) }
    override fun reactToMessage(target: Target, needle: String, emoji: String, time: String?) =
        screenProblem() ?: onUi(90) { driver.reactToMessage(target, needle, emoji, time) }
    override fun editOutgoing(target: Target, needle: String, text: String, time: String?) =
        screenProblem() ?: onUi(120) { driver.editOutgoing(target, needle, text, time) }
    override fun deleteOutgoing(target: Target, needle: String, forMe: Boolean, forMeOk: Boolean, time: String?) =
        screenProblem() ?: onUi(90) { driver.deleteOutgoing(target, needle, forMe, forMeOk, time) }
    override fun forwardMessage(from: Target, needle: String, to: Target, time: String?) =
        screenProblem() ?: onUi(150) { driver.forwardMessage(from, needle, to, time) }
    override fun archiveChat(target: Target, unarchive: Boolean) =
        screenProblem() ?: onUi(90) { driver.archiveChat(target, unarchive) }

    /** Locked or asleep: return before any activity starts. */
    private fun screenProblem(): JSONObject? {
        val reason = ScreenGate.blockReason(screen.read()) ?: return null
        return JSONObject().put("ok", false).put("error", reason)
    }

    private fun <T> onUi(timeoutS: Long, f: () -> T): T {
        val fut = ui.submit(Callable { f() })
        return try {
            fut.get(timeoutS, TimeUnit.SECONDS)
        } catch (e: TimeoutException) {
            fut.cancel(true)
            throw e
        }
    }

    override fun health(): JSONObject {
        val pm = ctx.packageManager
        val installed = JSONObject()
        for (p in listOf("com.whatsapp", "com.whatsapp.w4b")) {
            installed.put(p, try { pm.getPackageInfo(p, 0); true } catch (_: Exception) { false })
        }
        val rate = JSONObject()
        relay.limiter.status().forEach { (k, v) -> rate.put(k, v) }
        val busy = relay.guard.busyReason()
        return JSONObject()
            .put("ok", true)
            .put("transport", "android-app")
            .put("version", appVersion())
            .put("listener_connected", relay.listenerConnected)
            .put("notification_access", notificationAccess(ctx))
            .put("accessibility_enabled", WaAccessibilityService.instance != null)
            .put("call_idle", busy == null)
            .put("call_detail", busy ?: JSONObject.NULL)
            .put("queue_depth", relay.queue.size())
            .put("webhook", JSONObject().put("configured", relay.config.webhookUrl.isNotEmpty()).put("last", relay.lastWebhookStatus))
            .put("rate", rate)
            .put("self_number_set", relay.config.selfNumber.isNotEmpty())
            .put("wa_package", relay.config.waPackage)
            .put("wa_installed", installed)
            .put("screen_interactive", screen.read().interactive)
            .put("keyguard_locked", screen.read().keyguardLocked)
    }

    override fun findChat(chatKey: String): ChatUpdate? =
        relay.recentChats().firstOrNull { it.chatKey == chatKey }

    override fun notifications(): JSONObject {
        val arr = JSONArray()
        relay.recentChats().forEach { arr.put(Payload.detail(it)) }
        return JSONObject().put("ok", true).put("chats", arr)
    }

    override fun replyWho(chatKey: String): String? =
        relay.recentChats().firstOrNull { it.chatKey == chatKey }?.who

    override fun reply(chatKey: String, text: String): JSONObject {
        val action = relay.replyFor(chatKey)
            ?: return JSONObject().put("ok", false).put("error", "no_reply_action")
                .put("detail", "no live notification with a reply box for that chat_key")
        val inputs = action.remoteInputs?.filter { it.allowFreeFormInput }.orEmpty()
        if (inputs.isEmpty()) return JSONObject().put("ok", false).put("error", "no_reply_action")
        val intent = Intent()
        val results = android.os.Bundle()
        inputs.forEach { results.putCharSequence(it.resultKey, text) }
        RemoteInput.addResultsToIntent(inputs.toTypedArray(), intent, results)
        return try {
            action.actionIntent.send(ctx, 0, intent)
            JSONObject().put("ok", true).put("send_pressed", true).put("chat_key", chatKey).put("text", text)
                .put("transport", "android-notification-reply")
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", "reply_failed").put("detail", e.javaClass.simpleName)
        }
    }

    override fun listChats(launch: Boolean): JSONObject {
        if (launch) screenProblem()?.let { return it }
        return onUi(30) {
            val svc = WaAccessibilityService.instance ?: return@onUi notEnabled()
            val pkg = relay.config.waPackage
            if (launch) {
                val i = ctx.packageManager.getLaunchIntentForPackage(pkg)
                    ?: return@onUi JSONObject().put("ok", false).put("error", "wa_not_installed")
                ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                val front = waitFor(8_000) { if (svc.rootPackage() == pkg) true else null }
                if (front != true) return@onUi blockedStart(JSONObject())
            }
            cancelled()
            val root = svc.snapshot()
            val out = if (root == null || svc.rootPackage() != pkg) {
                JSONObject().put("error", "no_chat_list").put("sample", "WhatsApp is not in front")
            } else {
                ChatListParser.parse(root)
            }
            if (launch) svc.home()
            out
        }
    }

    override fun sendText(target: Target, text: String): JSONObject {
        screenProblem()?.let { return it }
        return onUi(75) { sendTextOnUi(target, text) }
    }

    private fun sendTextOnUi(target: Target, text: String): JSONObject {
        val t0 = SystemClock.elapsedRealtime()
        val svc = WaAccessibilityService.instance ?: return notEnabled()
        val digits = digitsFor(target) ?: return selfMissing()
        val pkg = relay.config.waPackage
        val uri = Uri.parse("whatsapp://send?phone=$digits&text=" + URLEncoder.encode(text, "UTF-8").replace("+", "%20"))
        val intent = Intent(Intent.ACTION_VIEW, uri).setPackage(pkg)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val out = JSONObject().put("contact", if (target is Target.Self) "self" else digits)
            .put("resolved_title", if (target is Target.Self) "self" else digits)
            .put("text", text).put("transport", "android-app").put("aria", JSONObject.NULL).put("svgs", JSONObject.NULL)
        var beforeTicks: List<String> = emptyList()
        var sawWa = false
        try {
            val beforeHeader = svc.conversationHeader(pkg)
            ctx.startActivity(intent)
            val entry = waitFor(12_000) {
                if (svc.rootPackage() == pkg) sawWa = true
                if (svc.rootPackage() != pkg) null else svc.findById("$pkg:id/entry")
            } ?: return if (!sawWa) blockedStart(out) else fail(out, "chat_not_opened", svc)
            try {
                cancelled()
                if (!confirmChat(svc, pkg, digits, text, entry, beforeHeader)) {
                    return fail(out, "chat_not_verified", svc)
                }
                beforeTicks = svc.snapshot()?.let { TickParser.all(it) }.orEmpty()
                relay.guard.busyReason()?.let { return fail(out.put("detail", it), "LIVE_CALL", svc) }
                cancelled()
                val send = waitFor(5_000) {
                    if (svc.rootPackage() != pkg) null else svc.findSend(pkg)
                } ?: return fail(out, "no_send_button", svc)
                try {
                    cancelled()
                    if (!svc.click(send)) return fail(out, "send_click_failed", svc)
                } finally {
                    recycleQuietly(send)
                }
            } finally {
                recycleQuietly(entry)
            }
            out.put("send_pressed", true)
            val (status, desc) = waitTick(svc, beforeTicks, 15_000)
            val delivered = TickParser.isDelivered(status)
            out.put("ok", status != null).put("delivered_tick", delivered).put("tick", status ?: "no-tick-yet")
                .put("tick_desc", desc ?: JSONObject.NULL)
                .put(
                    "warning",
                    when {
                        delivered -> JSONObject.NULL
                        status != null -> "bubble visible but no delivery tick yet - may not have reached phone"
                        else -> "message not confirmed in chat"
                    },
                )
        } finally {
            if (out.optString("error") != "background_start_blocked") svc.home()
        }
        return out.put("elapsed_ms", SystemClock.elapsedRealtime() - t0)
    }

    override fun sendPdf(target: Target, fileName: String, bytes: ByteArray): JSONObject {
        screenProblem()?.let { return it }
        return onUi(90) { sendPdfOnUi(target, fileName, bytes) }
    }

    private fun sendPdfOnUi(target: Target, fileName: String, bytes: ByteArray): JSONObject {
        val t0 = SystemClock.elapsedRealtime()
        val svc = WaAccessibilityService.instance ?: return notEnabled()
        val digits = digitsFor(target) ?: return selfMissing()
        val pkg = relay.config.waPackage
        val dir = File(ctx.cacheDir, "outbox").apply { mkdirs() }
        val safe = fileName.replace(Regex("[^A-Za-z0-9._ -]"), "_").take(120).ifEmpty { "document.pdf" }
        val f = File(dir, safe)
        f.writeBytes(bytes)
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
        val send = Intent(Intent.ACTION_SEND).setType("application/pdf").setPackage(pkg)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra("jid", "$digits@s.whatsapp.net")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val out = JSONObject().put("contact", if (target is Target.Self) "self" else digits)
            .put("resolved_title", if (target is Target.Self) "self" else digits)
            .put("files", JSONArray().put(safe)).put("n", 1).put("caption", "").put("set", JSONObject.NULL)
            .put("send_aria", JSONObject.NULL).put("transport", "android-app")
        var beforeTicks: List<String> = emptyList()
        var sawWa = false
        try {
            ctx.startActivity(send)
            val btn = waitFor(15_000) {
                if (svc.rootPackage() == pkg) sawWa = true
                if (svc.rootPackage() != pkg) null else svc.findSend(pkg)
            } ?: return if (!sawWa) blockedStart(out) else fail(out, "no_send_button_or_picker_shown", svc)
            try {
                cancelled()
                relay.guard.busyReason()?.let { return fail(out.put("detail", it), "LIVE_CALL", svc) }
                beforeTicks = svc.snapshot()?.let { TickParser.all(it) }.orEmpty()
                if (!svc.click(btn)) return fail(out, "send_click_failed", svc)
            } finally {
                recycleQuietly(btn)
            }
            out.put("send_pressed", true)
            val (status, _) = waitTick(svc, beforeTicks, 20_000)
            out.put("ok", status != null)
                .put("verify", JSONObject().put("text", JSONObject.NULL).put("imageThumb", false).put("imgs", 0)
                    .put("sticker", false).put("tick", status ?: "no-tick-yet"))
            if (status == null) out.put("error", "send_not_verified")
        } finally {
            if (out.optString("error") != "background_start_blocked") svc.home()
            f.delete()
        }
        return out.put("elapsed_ms", SystemClock.elapsedRealtime() - t0)
    }

    override fun readChat(target: Target, limit: Int): JSONObject {
        screenProblem()?.let { return it }
        return onUi(120) { readChatOnUi(target, limit) }
    }

    /**
     * Open the chat with a bare whatsapp://send?phone= URI (no text). A saved contact's header is a
     * name, so a read accepts it when this intent is what brought the conversation up. A chat that
     * was already on screen still has to match by digits. Scroll up, expand "Read more", then leave.
     * Never calls setText and never clicks Send.
     */
    private fun readChatOnUi(target: Target, limit: Int): JSONObject {
        val svc = WaAccessibilityService.instance ?: return notEnabled()
        val digits = digitsFor(target) ?: return selfMissing()
        val pkg = relay.config.waPackage
        val contact = if (target is Target.Self) "self" else digits
        val out = JSONObject().put("contact", contact).put("transport", "android-app")
        val before = svc.conversationHeader(pkg)
        var sawWa = false
        var sawHeader = false
        var lastHeader: String? = null
        var verifiedBy: String? = null
        try {
            ctx.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(ChatMatch.readUri(digits))).setPackage(pkg)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            )
            val title = waitFor(12_000) {
                if (svc.rootPackage() == pkg) sawWa = true else return@waitFor null
                val root = svc.snapshot() ?: return@waitFor null
                val inChat = root.walk().any { it.shortId == "entry" || it.shortId == "list" }
                if (!inChat) return@waitFor null
                val header = svc.conversationHeader(pkg) ?: return@waitFor null
                lastHeader = header
                sawHeader = true
                val status = root.walk().firstOrNull { it.shortId == "conversation_contact_status" }?.text
                when (val v = ChatMatch.readOpened(header, status, target, relay.config.selfNumber, before)) {
                    is ReadOpen.Ok -> {
                        verifiedBy = v.verifiedBy
                        header
                    }
                    else -> null
                }
            }
            if (title == null) {
                lastHeader?.let { out.put("title", it) }
                return when {
                    !sawWa -> blockedStart(out)
                    sawHeader -> fail(out, "chat_not_verified", svc)
                    else -> fail(out, "chat_not_opened", svc)
                }
            }
            out.put("title", title).put("verified_by", verifiedBy)
            val lines = try {
                collectLines(svc, pkg, limit)
            } catch (e: LiveCall) {
                return fail(out.put("detail", e.reason), "LIVE_CALL", svc)
            }
            val arr = JSONArray()
            lines.forEach { arr.put(it.toJson()) }
            return out.put("ok", true).put("messages", arr)
        } finally {
            if (out.optString("error") != "background_start_blocked") svc.home()
        }
    }

    override fun voiceNote(target: Target, index: Int, time: String?): JSONObject {
        screenProblem()?.let { return it }
        return onUi(90) { voiceNoteOnUi(target, index, time) }
    }

    /**
     * Same open and [ChatMatch.readOpened] check as [readChat]. Long-presses the voice bubble and
     * taps Share, never Forward and never Send. wacr's own share activity copies the audio.
     * If Share is not there, a readable voice-note folder is tried once; otherwise that fallback is skipped.
     */
    private fun voiceNoteOnUi(target: Target, index: Int, time: String?): JSONObject {
        val svc = WaAccessibilityService.instance ?: return notEnabled()
        val digits = digitsFor(target) ?: return selfMissing()
        val pkg = relay.config.waPackage
        val contact = if (target is Target.Self) "self" else digits
        val out = JSONObject().put("contact", contact).put("transport", "android-app")
        val before = svc.conversationHeader(pkg)
        var sawWa = false
        var sawHeader = false
        var lastHeader: String? = null
        var verifiedBy: String? = null
        var armed = false
        try {
            ctx.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(ChatMatch.readUri(digits))).setPackage(pkg)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            )
            val title = waitFor(12_000) {
                if (svc.rootPackage() == pkg) sawWa = true else return@waitFor null
                val root = svc.snapshot() ?: return@waitFor null
                val inChat = root.walk().any { it.shortId == "entry" || it.shortId == "list" }
                if (!inChat) return@waitFor null
                val header = svc.conversationHeader(pkg) ?: return@waitFor null
                lastHeader = header
                sawHeader = true
                val status = root.walk().firstOrNull { it.shortId == "conversation_contact_status" }?.text
                when (val v = ChatMatch.readOpened(header, status, target, relay.config.selfNumber, before)) {
                    is ReadOpen.Ok -> {
                        verifiedBy = v.verifiedBy
                        header
                    }
                    else -> null
                }
            }
            if (title == null) {
                lastHeader?.let { out.put("title", it) }
                return when {
                    !sawWa -> blockedStart(out)
                    sawHeader -> out.put("ok", false).put("error", "chat_not_verified")
                    else -> out.put("ok", false).put("error", "chat_not_opened")
                }
            }
            out.put("title", title).put("verified_by", verifiedBy)
            relay.guard.busyReason()?.let {
                return out.put("ok", false).put("error", "LIVE_CALL").put("detail", it)
            }
            val root = svc.snapshot()
            val bubbles = if (root != null && svc.rootPackage() == pkg) ConversationParser.voiceBubbles(root) else emptyList()
            val bubble = VoiceNotePicker.pick(bubbles, index, time)
            if (bubble == null) {
                val which = if (time.isNullOrBlank()) "index $index" else "index $index at $time"
                return out.put("ok", false).put("error", "no_voice_note").put("detail", "no voice note on screen at $which")
            }
            out.put("time", bubble.time)
            out.put("duration", bubble.duration ?: JSONObject.NULL)
            if (bubble.pressX <= 0 || bubble.pressY <= 0 || !svc.longPress(bubble.pressX, bubble.pressY)) {
                return fromFolderOr(out, pkg, bubble, "share_unavailable")
            }
            val selected = waitFor(4_000) {
                if (svc.snapshot()?.walk()?.any { it.shortId == "action_mode_bar" } == true) true else null
            }
            if (selected != true) {
                svc.back()
                pause(300)
                return fromFolderOr(out, pkg, bubble, "share_unavailable")
            }
            val count = svc.snapshot()?.walk()?.firstOrNull { it.shortId == "action_bar_title" }?.text?.trim().orEmpty()
            if (count.isNotEmpty() && !count.matches(Regex("""1(\s+\S+)?"""))) {
                return fromFolderOr(out, pkg, bubble, "share_unavailable")
            }
            VoiceInbox.arm()
            armed = true
            if (!tapShare(svc, pkg)) return fromFolderOr(out, pkg, bubble, "share_unavailable")
            var tappedUs = false
            var reveals = 0
            var misses = 0
            var handleTapped = false
            var expandTapped = false
            val screen = screenBox()
            val rtl = ctx.resources.configuration.layoutDirection == android.view.View.LAYOUT_DIRECTION_RTL
            waitFor(10_000) {
                if (VoiceInbox.peek() != null) return@waitFor true
                // If the chooser flipped to the Work profile tab, go back to Personal before tapping.
                val wrongProfile = personalTabNeeded(svc, screen)
                val xy = if (wrongProfile) null else findWacr(svc, pkg, screen)
                if (xy != null) {
                    if (!tappedUs) tappedUs = tapPoint(svc, xy)
                    return@waitFor if (VoiceInbox.peek() != null) true else null
                }
                misses++
                if (misses >= 2 && reveals < ShareSheet.MAX_REVEALS) {
                    val revealed = revealShare(svc, pkg, screen, rtl, reveals, handleTapped, expandTapped)
                    if (revealed != null) {
                        reveals++
                        if (revealed is ShareReveal.Tap && revealed.handle) handleTapped = true
                        if (revealed is ShareReveal.Tap && !revealed.handle && !revealed.profile) expandTapped = true
                        pause(350)
                    }
                }
                null
            }
            val got = if (VoiceInbox.peek() != null || tappedUs) VoiceInbox.await(8_000) else null
            if (got != null) return audioOut(out, got.first, got.second, "share")
            return fromFolderOr(out, pkg, bubble, if (tappedUs) "timeout" else "share_unavailable")
        } finally {
            if (armed) VoiceInbox.cancel()
            if (out.optString("error") != "background_start_blocked") {
                clearSelection(svc)
                svc.home()
            }
        }
    }

    /** Share, or the overflow then Share. Never a Forward row. */
    private fun tapShare(svc: WaAccessibilityService, pkg: String): Boolean {
        val xy = waitFor(3_000) { sharePoint(svc, pkg) }
        if (xy != null) return svc.tap(xy.first, xy.second)
        val more = morePoint(svc, pkg) ?: return false
        if (!svc.tap(more.first, more.second)) return false
        pause(400)
        val again = waitFor(2_000) { sharePoint(svc, pkg) } ?: return false
        return svc.tap(again.first, again.second)
    }

    private fun sharePoint(svc: WaAccessibilityService, pkg: String): Pair<Int, Int>? {
        if (svc.rootPackage() != pkg) return null
        val root = svc.snapshot() ?: return null
        val bar = root.walk().firstOrNull { it.shortId == "action_mode_bar" }
        val inBar = bar?.walk()?.firstOrNull { shareNode(it) }
        val hit = inBar ?: root.walk().firstOrNull { shareNode(it) } ?: return null
        return center(hit)
    }

    private fun shareNode(n: UiNode): Boolean =
        (ActionLabels.isShare(n.text) || ActionLabels.isShare(n.desc)) && n.right > n.left && n.bottom > n.top

    private fun morePoint(svc: WaAccessibilityService, pkg: String): Pair<Int, Int>? {
        if (svc.rootPackage() != pkg) return null
        val root = svc.snapshot() ?: return null
        val hit = root.walk().firstOrNull { n ->
            val more = n.shortId == "menuitem_overflow" ||
                ActionLabels.matches(n.desc, ActionLabels.MORE) ||
                ActionLabels.matches(n.text, ActionLabels.MORE)
            more && n.right > n.left && n.bottom > n.top
        } ?: return null
        return center(hit)
    }

    /** The share sheet has Personal/Work tabs and the Work tab is selected. */
    private fun personalTabNeeded(svc: WaAccessibilityService, screen: ScreenBox): Boolean {
        val (_, root) = svc.shareSurface()
        if (root == null) return false
        return ShareSheet.needsPersonalTab(root, screen)
    }

    /** The wacr row in the share sheet. A chat bubble whose text is "wacr" is not a target. */
    private fun findWacr(svc: WaAccessibilityService, pkg: String, screen: ScreenBox): Pair<Int, Int>? {
        val (rootPkg, root) = svc.shareSurface()
        if (root == null) return null
        val inWa = rootPkg == pkg
        val hit = ShareSheet.visibleTarget(root, inWa, screen) ?: return null
        return center(hit)
    }

    /**
     * Expand or scroll a collapsed share sheet so wacr can come into view.
     * Only runs when WhatsApp is not the share surface. Never taps another app or Send.
     */
    private fun revealShare(
        svc: WaAccessibilityService,
        pkg: String,
        screen: ScreenBox,
        rtl: Boolean,
        attempt: Int,
        handleTapped: Boolean,
        expandTapped: Boolean,
    ): ShareReveal? {
        val (rootPkg, root) = svc.shareSurface()
        if (root == null || !ShareSheet.canReveal(rootPkg, pkg)) return null
        val plan = ShareSheet.planReveal(
            root, screen, attempt, rtl,
            inWhatsApp = rootPkg == pkg,
            handleTapped = handleTapped,
            expandTapped = expandTapped,
        ) ?: return null
        val ok = when (plan) {
            ShareReveal.Accessibility -> svc.revealShareSheet() || svc.swipeShare(
                screen.width / 2, screen.height * 4 / 5, screen.width / 2, screen.height / 3,
            )
            is ShareReveal.Tap -> svc.tapAt(plan.x, plan.y)
            is ShareReveal.Swipe -> svc.revealShareSheet() || svc.swipeShare(plan.x1, plan.y1, plan.x2, plan.y2)
        }
        return if (ok) plan else null
    }

    private fun screenBox(): ScreenBox {
        val dm = ctx.resources.displayMetrics
        return ScreenBox(dm.widthPixels, dm.heightPixels)
    }

    private fun center(n: UiNode) = (n.left + n.right) / 2 to (n.top + n.bottom) / 2

    private fun tapPoint(svc: WaAccessibilityService, xy: Pair<Int, Int>): Boolean =
        if (svc.whatsappInFront()) svc.tap(xy.first, xy.second) else svc.tapAt(xy.first, xy.second)

    private fun fromFolderOr(out: JSONObject, pkg: String, bubble: VoiceBubble, error: String): JSONObject {
        val file = voiceFiles.read(pkg, bubble.time)
        if (file != null) return audioOut(out, file.first, file.second, "media_dir")
        val detail = when (error) {
            "timeout" -> "the share did not arrive"
            else -> "WhatsApp did not offer Share, or wacr was not in the share sheet"
        }
        return out.put("ok", false).put("error", error).put("detail", detail)
    }

    private fun audioOut(out: JSONObject, bytes: ByteArray, mime: String, source: String): JSONObject {
        try {
            val dir = File(ctx.cacheDir, "voice")
            dir.mkdirs()
            dir.listFiles()?.forEach { it.delete() }
            val ext = when {
                "ogg" in mime || "opus" in mime -> "ogg"
                "mpeg" in mime || "mp3" in mime -> "mp3"
                "mp4" in mime || "m4a" in mime -> "m4a"
                else -> "bin"
            }
            File(dir, "note.$ext").writeBytes(bytes)
        } catch (_: Exception) {
        }
        return out.put("ok", true).put("source", source).put("mime", mime)
            .put("audio_base64", Base64.getEncoder().encodeToString(bytes))
    }

    /** Leave a selection or the share sheet, then the caller goes home. One back from a sheet is enough. */
    private fun clearSelection(svc: WaAccessibilityService) {
        val pkg = relay.config.waPackage
        repeat(3) {
            val rootPkg = svc.rootPackage()
            val selecting = rootPkg == pkg &&
                svc.snapshot()?.walk()?.any { it.shortId == "action_mode_bar" } == true
            if (!selecting && (rootPkg == pkg || rootPkg == null)) return
            svc.back()
            pause(350)
            if (!selecting) return
        }
    }

    private class LiveCall(val reason: String) : Exception(reason)

    private fun collectLines(svc: WaAccessibilityService, pkg: String, limit: Int): List<ChatLine> {
        var acc = emptyList<ChatLine>()
        var stuck = 0
        var scrolls = 0
        val maxScrolls = (limit / 2).coerceIn(4, 24)
        while (true) {
            cancelled()
            relay.guard.busyReason()?.let { throw LiveCall(it) }
            expandReadMores(svc, pkg)
            val root = svc.snapshot()
            val page = if (root != null && svc.rootPackage() == pkg) ConversationParser.parse(root) else emptyList()
            val merged = ConversationParser.merge(acc, page)
            stuck = if (merged.size == acc.size) stuck + 1 else 0
            acc = merged
            if (acc.size >= limit || stuck >= 2 || scrolls >= maxScrolls) break
            if (!svc.scrollConversationUp(pkg)) break
            scrolls++
            pause(700)
        }
        return if (acc.size > limit) acc.takeLast(limit) else acc
    }

    /** Tap "Read more" folds only. Send, the compose box, and the mic are never targets. */
    private fun expandReadMores(svc: WaAccessibilityService, pkg: String) {
        repeat(8) {
            cancelled()
            if (svc.rootPackage() != pkg) return
            val root = svc.snapshot() ?: return
            val entry = root.walk().firstOrNull { it.shortId == "entry" }
            val node = root.walk().firstOrNull { n ->
                ReadMore.isControl(n) && n.right > n.left && n.bottom > n.top &&
                    (entry == null || (n.top + n.bottom) / 2 !in entry.top..entry.bottom)
            } ?: return
            val x = (node.left + node.right) / 2
            val y = if (ReadMore.exactLabel(node)) (node.top + node.bottom) / 2 else (node.bottom - 12).coerceAtLeast(node.top)
            if (!svc.tap(x, y)) return
            pause(450)
            if (svc.snapshot()?.walk()?.any { it.shortId == "action_mode_bar" } == true) {
                svc.back()
                pause(300)
                if (svc.rootPackage() != pkg) return
            }
        }
    }

    private fun blockedStart(out: JSONObject): JSONObject =
        out.put("ok", false).put("error", "background_start_blocked").put("detail", ScreenGate.BACKGROUND_HINT)

    /**
     * Refuse to type into or send from a chat we did not just open. If the URI prefilled the text,
     * WhatsApp opened the intended chat. If it did not, we only fill the box when the header is the
     * target number or the conversation clearly changed after the intent (a named contact switch).
     * A failed intent that leaves the previous chat in front is rejected instead of being overwritten.
     */
    private fun confirmChat(
        svc: WaAccessibilityService,
        pkg: String,
        digits: String,
        text: String,
        entry: AccessibilityNodeInfo,
        beforeHeader: String?,
    ): Boolean {
        if (svc.rootPackage() != pkg) return false
        val header = svc.conversationHeader(pkg) ?: return false
        val prefilled = entry.text?.toString()?.trim() == text.trim()
        if (prefilled) return true
        val headerDigits = header.filter { it.isDigit() }
        val numberInHeader = headerDigits.length >= 8 &&
            (headerDigits == digits || digits.endsWith(headerDigits) || headerDigits.endsWith(digits))
        val switched = header != beforeHeader
        if (!numberInHeader && !switched) return false
        return svc.setText(entry, text)
    }

    private fun waitTick(svc: WaAccessibilityService, before: List<String>, ms: Long): Pair<String?, String?> {
        val end = SystemClock.elapsedRealtime() + ms
        var last: Pair<String, String>? = null
        while (SystemClock.elapsedRealtime() < end) {
            cancelled()
            val root = svc.snapshot()
            if (root != null && TickParser.all(root) != before) {
                last = TickParser.newest(root)
                if (last != null && TickParser.isDelivered(last.first)) break
            }
            pause(700)
        }
        return last?.first to last?.second
    }

    private fun <T> waitFor(ms: Long, f: () -> T?): T? {
        val end = SystemClock.elapsedRealtime() + ms
        while (SystemClock.elapsedRealtime() < end) {
            cancelled()
            f()?.let { return it }
            pause(400)
        }
        return null
    }

    private fun pause(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedException("cancelled")
        }
    }

    private fun cancelled() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("cancelled")
    }

    private fun digitsFor(t: Target): String? = when (t) {
        is Target.Number -> t.digits
        Target.Self -> relay.config.selfNumber.ifEmpty { null }
    }

    private fun fail(out: JSONObject, error: String, svc: WaAccessibilityService): JSONObject {
        svc.home()
        return out.put("ok", false).put("error", error)
    }

    private fun notEnabled() = JSONObject().put("ok", false).put("error", "accessibility_not_enabled")
    private fun selfMissing() = JSONObject().put("ok", false).put("error", "self_number_not_set")

    private fun appVersion(): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?"
    } catch (_: Exception) {
        "?"
    }

    companion object {
        fun notificationAccess(ctx: Context): Boolean {
            val flat = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners").orEmpty()
            val me = ComponentName(ctx, WaNotificationListener::class.java)
            return flat.split(':').mapNotNull { ComponentName.unflattenFromString(it) }.any { it == me }
        }
    }
}
