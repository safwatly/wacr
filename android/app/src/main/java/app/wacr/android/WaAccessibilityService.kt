package app.wacr.android

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import app.wacr.core.ShareSheet
import app.wacr.core.UiNode
import app.wacr.core.WA_PKGS

/**
 * Only reads the screen and taps when the local API asks for a send, a chat read, a voice note, or a chat-list read.
 * It does nothing on its own in response to events. A read never types and never taps Send.
 * [tapAt], [swipeShare], and [revealShareSheet] can land outside WhatsApp, and only while a voice-note
 * share sheet is open. They never tap another app or Send.
 */
class WaAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun rootPackage(): String? {
        val root = rootInActiveWindow ?: return null
        return try {
            root.packageName?.toString()
        } finally {
            recycleQuietly(root)
        }
    }

    /** Snapshot the active window into plain UiNodes. */
    fun snapshot(maxNodes: Int = 4000): UiNode? {
        val root = rootInActiveWindow ?: return null
        val count = intArrayOf(0)
        return try {
            convert(root, 0, count, maxNodes)
        } finally {
            recycleQuietly(root)
        }
    }

    private fun convert(
        n: AccessibilityNodeInfo,
        depth: Int,
        count: IntArray,
        max: Int,
        parentSelected: Boolean = false,
    ): UiNode {
        count[0]++
        val r = Rect()
        n.getBoundsInScreen(r)
        val kids = ArrayList<UiNode>()
        if (depth < 60) {
            for (i in 0 until n.childCount) {
                if (count[0] >= max) break
                val c = n.getChild(i) ?: continue
                try {
                    kids.add(convert(c, depth + 1, count, max, parentSelected || n.isSelected || n.isChecked))
                } finally {
                    recycleQuietly(c)
                }
            }
        }
        return UiNode(
            id = n.viewIdResourceName.orEmpty(),
            text = n.text?.toString().orEmpty(),
            desc = n.contentDescription?.toString().orEmpty(),
            top = r.top,
            bottom = r.bottom,
            clickable = n.isClickable,
            children = kids,
            left = r.left,
            right = r.right,
            scrollable = n.isScrollable,
            visible = n.isVisibleToUser,
            selected = parentSelected || n.isSelected || n.isChecked,
            className = n.className?.toString().orEmpty(),
        )
    }

    /**
     * Snapshot the share sheet when it is a separate window. Falls back to the active window.
     * WhatsApp and wacr windows are skipped so a collapsed sheet behind them is still found.
     */
    fun shareSurface(selfPackage: String = ShareSheet.SELF_PACKAGE): Pair<String?, UiNode?> {
        val wins = try {
            windows
        } catch (_: Exception) {
            null
        }
        if (!wins.isNullOrEmpty()) {
            var fallback: Pair<String?, UiNode?>? = null
            for (w in wins) {
                val root = w.root ?: continue
                try {
                    val pkg = root.packageName?.toString()
                    if (pkg.isNullOrBlank() || pkg in WA_PKGS || pkg == selfPackage) continue
                    val snap = convert(root, 0, intArrayOf(0), 4000)
                    if (ShareSheet.looksLikeShareSheet(snap, pkg)) return pkg to snap
                    if (pkg == "com.android.systemui" || pkg.contains("inputmethod")) continue
                    if (fallback == null) fallback = pkg to snap
                } finally {
                    recycleQuietly(root)
                }
            }
            if (fallback != null) return fallback
        }
        return rootPackage() to snapshot()
    }

    fun findById(fullId: String): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        try {
            val found = root.findAccessibilityNodeInfosByViewId(fullId) ?: return null
            val hit = found.firstOrNull { it.isVisibleToUser }
            found.forEach { if (it !== hit) recycleQuietly(it) }
            return hit
        } finally {
            recycleQuietly(root)
        }
    }

    /** Click a node or its nearest clickable ancestor. Recycles ancestor nodes it walks, not [node]. */
    fun click(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        val obtained = ArrayList<AccessibilityNodeInfo>()
        try {
            while (n != null) {
                if (n.isClickable && n.isEnabled) return n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                val parent = n.parent ?: break
                obtained.add(parent)
                n = parent
            }
            return false
        } finally {
            obtained.forEach { recycleQuietly(it) }
        }
    }

    fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    /** Find a Send button by id, falling back to its content-desc (EN/AR). Not the chat-list FAB. */
    fun findSend(pkg: String): AccessibilityNodeInfo? {
        for (id in SEND_IDS) findById("$pkg:id/$id")?.let { return it }
        val root = rootInActiveWindow ?: return null
        try {
            for (label in listOf("Send", "إرسال", "ارسال")) {
                val hits = root.findAccessibilityNodeInfosByText(label) ?: continue
                val hit = hits.firstOrNull {
                    it.isVisibleToUser && it.contentDescription?.toString()?.equals(label, true) == true
                }
                hits.forEach { if (it !== hit) recycleQuietly(it) }
                if (hit != null) return hit
            }
        } finally {
            recycleQuietly(root)
        }
        return null
    }

    /** Conversation title in the WhatsApp action bar, or null if this is not a chat window. */
    fun conversationHeader(pkg: String): String? {
        for (id in HEADER_IDS) {
            val n = findById("$pkg:id/$id") ?: continue
            val t = n.text?.toString()?.trim().orEmpty().ifEmpty { n.contentDescription?.toString()?.trim().orEmpty() }
            recycleQuietly(n)
            if (t.isNotEmpty()) return t
        }
        return null
    }

    fun home() = performGlobalAction(GLOBAL_ACTION_HOME)

    /** True when WhatsApp (or Business) is the active window. */
    fun whatsappInFront(): Boolean = rootPackage() in WA_PKGS

    /** Dispatch a one-finger gesture and wait for it to finish. Needs canPerformGestures. */
    private fun gesture(x: Int, y: Int, durationMs: Long): Boolean {
        if (!whatsappInFront()) return false
        return gestureRaw(x, y, durationMs)
    }

    private fun gestureRaw(x: Int, y: Int, durationMs: Long): Boolean =
        strokeRaw(x, y, x, y, durationMs)

    private fun strokeRaw(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
        if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0) return false
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            if (x1 != x2 || y1 != y2) lineTo(x2.toFloat(), y2.toFloat())
        }
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, durationMs)).build()
        val done = CountDownLatch(1)
        var ok = false
        val accepted = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) { ok = true; done.countDown() }
            override fun onCancelled(gestureDescription: GestureDescription?) { done.countDown() }
        }, null)
        if (!accepted) return false
        done.await(5, TimeUnit.SECONDS)
        return ok
    }

    fun tap(x: Int, y: Int) = gesture(x, y, 60)
    fun tapCenter(xy: Pair<Int, Int>) = tap(xy.first, xy.second)
    fun longPress(x: Int, y: Int) = gesture(x, y, 900)

    /**
     * Tap outside WhatsApp. The voice-note flow uses this only after it has found a node labeled wacr
     * in the share sheet, or a drag handle / expand control on that sheet. Every other tap goes
     * through [tap], which stays inside WhatsApp.
     */
    fun tapAt(x: Int, y: Int) = gestureRaw(x, y, 60)

    /**
     * Expand or scroll the share sheet. Refuses to swipe while WhatsApp is the only window,
     * so a conversation cannot be scrolled by this path.
     */
    fun swipeShare(x1: Int, y1: Int, x2: Int, y2: Int, selfPackage: String = ShareSheet.SELF_PACKAGE): Boolean {
        if (!shareSheetShowing(selfPackage)) return false
        return strokeRaw(x1, y1, x2, y2, 280)
    }

    /**
     * Ask the share drawer or its app list to expand or scroll. Uses accessibility actions only,
     * and only on a window that is not WhatsApp.
     */
    fun revealShareSheet(selfPackage: String = ShareSheet.SELF_PACKAGE): Boolean {
        if (!shareSheetShowing(selfPackage)) return false
        val roots = shareRoots(selfPackage)
        try {
            val ordered = roots.sortedByDescending { scoreShareRoot(it) }
            for (root in ordered) {
                if (expandOrScroll(root)) return true
            }
            return false
        } finally {
            roots.forEach { recycleQuietly(it) }
        }
    }

    fun shareSheetShowing(selfPackage: String = ShareSheet.SELF_PACKAGE): Boolean {
        val pkg = shareSurface(selfPackage).first
        return pkg != null && pkg !in WA_PKGS && pkg != selfPackage &&
            pkg != "com.android.systemui" && !pkg.contains("inputmethod")
    }

    private fun shareRoots(selfPackage: String): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        val wins = try {
            windows
        } catch (_: Exception) {
            null
        }
        if (!wins.isNullOrEmpty()) {
            for (w in wins) {
                val root = w.root ?: continue
                val pkg = root.packageName?.toString()
                if (pkg.isNullOrBlank() || pkg in WA_PKGS || pkg == selfPackage ||
                    pkg == "com.android.systemui" || pkg.contains("inputmethod")
                ) {
                    recycleQuietly(root)
                    continue
                }
                out.add(root)
            }
        }
        if (out.isEmpty()) {
            val root = rootInActiveWindow ?: return emptyList()
            val pkg = root.packageName?.toString()
            if (pkg.isNullOrBlank() || pkg in WA_PKGS || pkg == selfPackage) {
                recycleQuietly(root)
                return emptyList()
            }
            out.add(root)
        }
        return out
    }

    private fun scoreShareRoot(root: AccessibilityNodeInfo): Int {
        val id = root.viewIdResourceName.orEmpty()
        return if ("resolver" in id || "chooser" in id || "contentPanel" in id) 2 else 1
    }

    private fun expandOrScroll(root: AccessibilityNodeInfo): Boolean {
        val obtained = ArrayList<AccessibilityNodeInfo>()
        try {
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            stack.add(root)
            var seen = 0
            val candidates = ArrayList<AccessibilityNodeInfo>()
            while (stack.isNotEmpty() && seen < 3000) {
                val n = stack.removeLast()
                seen++
                if (n.isScrollable || n.isVisibleToUser) candidates.add(n)
                for (i in 0 until n.childCount) {
                    n.getChild(i)?.let {
                        obtained.add(it)
                        stack.add(it)
                    }
                }
            }
            val ranked = candidates.sortedByDescending { n ->
                val id = n.viewIdResourceName.orEmpty()
                var score = 0
                if (n.isScrollable) score += 4
                if ("resolver" in id || "chooser" in id || "contentPanel" in id || "drag" in id) score += 3
                score
            }
            for (n in ranked) {
                // Never scroll the Personal/Work profile pager or any horizontal pager.
                if (ShareSheet.isHorizontalPager(n.viewIdResourceName.orEmpty(), n.className?.toString().orEmpty())) continue
                if (n.performAction(AccessibilityNodeInfo.ACTION_EXPAND)) return true
                if (n.isScrollable && !scrollsHorizontally(n) &&
                    n.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                ) return true
            }
            return false
        } finally {
            obtained.forEach { recycleQuietly(it) }
        }
    }

    /** A scrollable whose items sit side by side (a row or pager) rather than stacked vertically. */
    private fun scrollsHorizontally(n: AccessibilityNodeInfo): Boolean {
        val info = n.collectionInfo
        if (info != null && info.columnCount > 1 && info.rowCount <= 1) return true
        val rects = ArrayList<android.graphics.Rect>()
        for (i in 0 until minOf(n.childCount, 12)) {
            val c = n.getChild(i) ?: continue
            try {
                val r = android.graphics.Rect()
                c.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0) rects.add(r)
            } finally {
                recycleQuietly(c)
            }
        }
        if (rects.size < 2) return false
        val sameRow = rects.zipWithNext().all { (a, b) -> a.top < b.bottom && b.top < a.bottom && (a.left != b.left) }
        return sameRow
    }

    fun back() = performGlobalAction(GLOBAL_ACTION_BACK)

    /** First visible node matching [pred]; the caller recycles it. Does not recycle the returned node. */
    fun findNode(pred: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val obtained = ArrayList<AccessibilityNodeInfo>()
        var hit: AccessibilityNodeInfo? = null
        try {
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            stack.add(root)
            var seen = 0
            while (stack.isNotEmpty() && seen < 3000) {
                val n = stack.removeLast()
                seen++
                if (pred(n)) {
                    hit = n
                    break
                }
                for (i in 0 until n.childCount) {
                    n.getChild(i)?.let {
                        obtained.add(it)
                        stack.add(it)
                    }
                }
            }
            return hit
        } finally {
            val keep = hit
            obtained.forEach { if (it !== keep) recycleQuietly(it) }
            if (root !== keep) recycleQuietly(root)
        }
    }

    /** Scroll the conversation list towards older messages. */
    fun scrollConversationUp(pkg: String): Boolean {
        val list = findById("$pkg:id/list") ?: return false
        return try {
            list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        } finally {
            recycleQuietly(list)
        }
    }

    companion object {
        @Volatile var instance: WaAccessibilityService? = null
        val SEND_IDS = listOf("send", "send_container", "conversation_send_button")
        val HEADER_IDS = listOf("conversation_contact_name", "conversation_contact", "toolbar_title", "action_bar_title")

        fun recycleQuietly(n: AccessibilityNodeInfo) {
            try {
                n.recycle()
            } catch (_: Exception) {
            }
        }
    }
}
