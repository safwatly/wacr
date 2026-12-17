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
import app.wacr.core.UiNode
import app.wacr.core.WA_PKGS

/**
 * Only reads the screen and taps when the local API asks for a send, a chat read, a voice note, or a chat-list read.
 * It does nothing on its own in response to events. A read never types and never taps Send.
 * [tapAt] is the one gesture that can land outside WhatsApp, and only on the wacr share target.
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

    private fun convert(n: AccessibilityNodeInfo, depth: Int, count: IntArray, max: Int): UiNode {
        count[0]++
        val r = Rect()
        n.getBoundsInScreen(r)
        val kids = ArrayList<UiNode>()
        if (depth < 60) {
            for (i in 0 until n.childCount) {
                if (count[0] >= max) break
                val c = n.getChild(i) ?: continue
                try {
                    kids.add(convert(c, depth + 1, count, max))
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
        )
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

    private fun gestureRaw(x: Int, y: Int, durationMs: Long): Boolean {
        if (x < 0 || y < 0) return false
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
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
     * in the share sheet. Every other tap goes through [tap], which stays inside WhatsApp.
     */
    fun tapAt(x: Int, y: Int) = gestureRaw(x, y, 60)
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
