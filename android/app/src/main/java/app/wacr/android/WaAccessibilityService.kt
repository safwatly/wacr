package app.wacr.android

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import app.wacr.core.UiNode

/**
 * Only reads the screen and taps when the local API asks for a send or a chat-list read.
 * It does nothing on its own in response to events.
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

    fun rootPackage(): String? = rootInActiveWindow?.packageName?.toString()

    /** Snapshot the active window into plain UiNodes. */
    fun snapshot(maxNodes: Int = 4000): UiNode? {
        val root = rootInActiveWindow ?: return null
        val count = intArrayOf(0)
        return convert(root, 0, count, maxNodes)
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
                kids.add(convert(c, depth + 1, count, max))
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
        )
    }

    fun findById(fullId: String): AccessibilityNodeInfo? =
        rootInActiveWindow?.findAccessibilityNodeInfosByViewId(fullId)?.firstOrNull { it.isVisibleToUser }

    /** Click a node or its nearest clickable ancestor. */
    fun click(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        while (n != null) {
            if (n.isClickable && n.isEnabled) return n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            n = n.parent
        }
        return false
    }

    fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    /** Find a Send button by id, falling back to its content-desc (EN/AR). */
    fun findSend(pkg: String): AccessibilityNodeInfo? {
        for (id in SEND_IDS) findById("$pkg:id/$id")?.let { return it }
        val root = rootInActiveWindow ?: return null
        for (label in listOf("Send", "إرسال", "ارسال")) {
            root.findAccessibilityNodeInfosByText(label)
                ?.firstOrNull { it.isVisibleToUser && it.contentDescription?.toString()?.equals(label, true) == true }
                ?.let { return it }
        }
        return null
    }

    fun home() = performGlobalAction(GLOBAL_ACTION_HOME)

    companion object {
        @Volatile var instance: WaAccessibilityService? = null
        val SEND_IDS = listOf("send", "send_container", "conversation_send_button", "next_btn", "fab")
    }
}
