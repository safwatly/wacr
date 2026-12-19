package app.wacr.core

/** Screen size used to decide whether a share-sheet node is actually tappable. */
data class ScreenBox(val width: Int, val height: Int)

/** One step that tries to bring a hidden wacr share target into view. */
sealed class ShareReveal {
    /** Ask the share window to expand or scroll through accessibility actions. */
    object Accessibility : ShareReveal()
    data class Tap(val x: Int, val y: Int, val handle: Boolean) : ShareReveal()
    data class Swipe(val x1: Int, val y1: Int, val x2: Int, val y2: Int) : ShareReveal()
}

/**
 * Finds wacr on the system share sheet and plans a bounded expand/scroll when the sheet
 * opens collapsed. Matching is exact: only a node labeled wacr is a tap target.
 */
object ShareSheet {
    const val MAX_REVEALS = 8
    const val SELF_PACKAGE = "app.wacr"

    private val CHAT_IDS = setOf("message_text", "entry", "conversation_contact_name")
    private val SHEET_IDS = setOf(
        "resolver_list", "resolver_grid", "contentPanel", "chooser_header",
        "profile_pager", "drag_handle", "chooser_header_container",
    )
    private val HANDLE_IDS = setOf("drag_handle", "drag", "handle")
    private val EXPAND_LABELS = setOf(
        "expand", "show more", "see all", "all apps", "more apps",
        "عرض المزيد", "عرض الكل", "كل التطبيقات",
    )
    private val HANDLE_LABELS = setOf(
        "drag handle", "drag", "expand", "expand share sheet",
        "مقبض السحب",
    )

    fun canReveal(rootPackage: String?, waPackage: String, selfPackage: String = SELF_PACKAGE): Boolean {
        if (rootPackage.isNullOrBlank()) return false
        if (rootPackage == waPackage || rootPackage in WA_PKGS) return false
        if (rootPackage == selfPackage) return false
        return true
    }

    fun looksLikeShareSheet(root: UiNode, rootPackage: String?): Boolean {
        if (rootPackage.isNullOrBlank() || rootPackage in WA_PKGS || rootPackage == SELF_PACKAGE) return false
        if (root.walk().any { it.shortId in SHEET_IDS }) return true
        if (root.walk().any { ActionLabels.isShare(it.text) || ActionLabels.isShare(it.desc) }) return true
        val labels = root.walk().count { namedApp(it) }
        return labels >= 2
    }

    /** A tappable wacr row. Off-screen, hidden, Send, and chat-bubble hits are ignored. */
    fun visibleTarget(root: UiNode, inWhatsApp: Boolean, screen: ScreenBox): UiNode? =
        targets(root, inWhatsApp).firstOrNull { onScreen(it, screen) }

    /** wacr is in the tree but not tappable yet, so the sheet still needs expand or scroll. */
    fun hiddenTarget(root: UiNode, inWhatsApp: Boolean, screen: ScreenBox): UiNode? =
        targets(root, inWhatsApp).firstOrNull { !onScreen(it, screen) }

    /**
     * Next reveal after wacr was not visible. [attempt] is 0-based and stops at [MAX_REVEALS].
     * Never returns a tap on another app or on Send.
     */
    fun planReveal(
        root: UiNode,
        screen: ScreenBox,
        attempt: Int,
        rtl: Boolean = false,
        inWhatsApp: Boolean = false,
        handleTapped: Boolean = false,
        expandTapped: Boolean = false,
    ): ShareReveal? {
        if (attempt < 0 || attempt >= MAX_REVEALS) return null
        if (screen.width <= 0 || screen.height <= 0) return null
        hiddenTarget(root, inWhatsApp, screen)?.let { hidden ->
            return revealToward(root, hidden, screen, rtl, attempt)
        }
        if (!handleTapped) handleTap(root, screen)?.let { return it }
        if (!expandTapped) expandTap(root, screen)?.let { return it }
        return when (attempt) {
            0 -> ShareReveal.Accessibility
            1 -> swipeUp(root, screen)
            2 -> swipeSide(root, screen, rtl)
            3 -> ShareReveal.Accessibility
            4 -> swipeUp(root, screen)
            5 -> swipeSide(root, screen, rtl, reverse = true)
            6 -> swipeSide(root, screen, rtl)
            else -> swipeUp(root, screen)
        }
    }

    fun onScreen(n: UiNode, screen: ScreenBox): Boolean {
        if (!n.visible || n.right <= n.left || n.bottom <= n.top) return false
        val cx = (n.left + n.right) / 2
        val cy = (n.top + n.bottom) / 2
        return cx in 0 until screen.width && cy in 0 until screen.height
    }

    private fun targets(root: UiNode, inWhatsApp: Boolean): Sequence<UiNode> =
        root.walk().filter { n ->
            if (n.shortId in CHAT_IDS) return@filter false
            val named = ActionLabels.norm(n.text) == "wacr" || ActionLabels.norm(n.desc) == "wacr"
            if (!named || n.right <= n.left || n.bottom <= n.top) return@filter false
            if (!inWhatsApp) return@filter true
            n.clickable || "share" in n.shortId || "app" in n.shortId
        }

    private fun namedApp(n: UiNode): Boolean {
        val label = ActionLabels.norm(n.text).ifEmpty { ActionLabels.norm(n.desc) }
        return label.isNotEmpty() && n.right > n.left && n.bottom > n.top && n.visible
    }

    private fun revealToward(
        root: UiNode,
        hidden: UiNode,
        screen: ScreenBox,
        rtl: Boolean,
        attempt: Int,
    ): ShareReveal {
        val cx = (hidden.left + hidden.right) / 2
        if (cx >= screen.width || hidden.right > screen.width) {
            return swipeSide(root, screen, rtl)
        }
        if (cx < 0 || hidden.left < 0) {
            return swipeSide(root, screen, rtl, reverse = true)
        }
        return if (attempt % 2 == 0) ShareReveal.Accessibility else swipeUp(root, screen)
    }

    private fun handleTap(root: UiNode, screen: ScreenBox): ShareReveal.Tap? {
        val hit = root.walk().firstOrNull { n ->
            val idHit = n.shortId.lowercase() in HANDLE_IDS || "drag" in n.shortId.lowercase()
            val labelHit = ActionLabels.norm(n.desc) in HANDLE_LABELS || ActionLabels.norm(n.text) in HANDLE_LABELS
            (idHit || labelHit) && onScreen(n, screen)
        } ?: return null
        return ShareReveal.Tap((hit.left + hit.right) / 2, (hit.top + hit.bottom) / 2, handle = true)
    }

    private fun expandTap(root: UiNode, screen: ScreenBox): ShareReveal.Tap? {
        val hit = root.walk().firstOrNull { n ->
            val label = ActionLabels.matches(n.text, EXPAND_LABELS) || ActionLabels.matches(n.desc, EXPAND_LABELS)
            label && onScreen(n, screen) && !ActionLabels.matches(n.text, ActionLabels.SEND) &&
                !ActionLabels.matches(n.desc, ActionLabels.SEND)
        } ?: return null
        return ShareReveal.Tap((hit.left + hit.right) / 2, (hit.top + hit.bottom) / 2, handle = false)
    }

    private fun sheetBox(root: UiNode, screen: ScreenBox): ScreenBox {
        val top = root.walk().filter { it.visible && it.bottom > it.top }.minOfOrNull { it.top } ?: 0
        val bottom = root.walk().filter { it.visible && it.bottom > it.top }.maxOfOrNull { it.bottom } ?: screen.height
        val height = (bottom - top).coerceAtLeast(screen.height / 4)
        return ScreenBox(screen.width, height.coerceAtMost(screen.height))
    }

    private fun swipeUp(root: UiNode, screen: ScreenBox): ShareReveal.Swipe {
        val box = sheetBox(root, screen)
        val top = root.walk().filter { it.visible && it.bottom > it.top }.minOfOrNull { it.top } ?: (screen.height / 2)
        val x = screen.width / 2
        val y1 = (top + box.height - 24).coerceIn(screen.height / 3, screen.height - 8)
        val y2 = (top + 24).coerceAtMost(y1 - 40).coerceAtLeast(8)
        return ShareReveal.Swipe(x, y1, x, y2)
    }

    private fun swipeSide(
        root: UiNode,
        screen: ScreenBox,
        rtl: Boolean,
        reverse: Boolean = false,
    ): ShareReveal.Swipe {
        val y = appRowY(root, screen)
        val left = screen.width / 6
        val right = screen.width * 5 / 6
        val swipeLeft = (!rtl && !reverse) || (rtl && reverse)
        return if (swipeLeft) ShareReveal.Swipe(right, y, left, y) else ShareReveal.Swipe(left, y, right, y)
    }

    private fun appRowY(root: UiNode, screen: ScreenBox): Int {
        val rows = root.walk().filter { namedApp(it) && onScreen(it, screen) }.toList()
        if (rows.isEmpty()) return screen.height * 3 / 4
        return rows.map { (it.top + it.bottom) / 2 }.average().toInt().coerceIn(8, screen.height - 8)
    }
}
