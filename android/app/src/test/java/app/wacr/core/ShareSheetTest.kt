package app.wacr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareSheetTest {
    private val screen = ScreenBox(1080, 1920)

    private fun n(
        id: String = "",
        text: String = "",
        desc: String = "",
        top: Int = 0,
        bottom: Int = 0,
        left: Int = 0,
        right: Int = 0,
        clickable: Boolean = false,
        visible: Boolean = true,
        scrollable: Boolean = false,
        selected: Boolean = false,
        className: String = "",
        vararg kids: UiNode,
    ) = UiNode(
        id = id,
        text = text,
        desc = desc,
        top = top,
        bottom = bottom,
        clickable = clickable,
        children = kids.toList(),
        left = left,
        right = right,
        scrollable = scrollable,
        visible = visible,
        selected = selected,
        className = className,
    )

    private fun app(label: String, left: Int, top: Int, visible: Boolean = true) = n(
        id = "android:id/text1",
        text = label,
        top = top,
        bottom = top + 80,
        left = left,
        right = left + 160,
        clickable = true,
        visible = visible,
    )

    @Test fun visibleWacrIsTheOnlyTapTarget() {
        val root = n(
            id = "com.android.intentresolver:id/resolver_list",
            top = 900, bottom = 1900, left = 0, right = 1080, scrollable = true,
            kids = arrayOf(
                app("WhatsApp", 40, 1000),
                app("Drive", 240, 1000),
                app("wacr", 440, 1000),
                app("Send", 640, 1000),
            ),
        )
        val hit = ShareSheet.visibleTarget(root, inWhatsApp = false, screen)
        assertEquals("wacr", hit!!.text)
        assertEquals(520, (hit.left + hit.right) / 2)
        assertNull(ShareSheet.hiddenTarget(root, false, screen))
    }

    @Test fun chatBubbleNamedWacrIsNotAShareTarget() {
        val root = n(
            id = "com.whatsapp:id/list",
            kids = arrayOf(
                n(id = "com.whatsapp:id/message_text", text = "wacr", top = 200, bottom = 260, left = 40, right = 200),
                n(id = "com.whatsapp:id/entry", text = "wacr", top = 1700, bottom = 1800, left = 40, right = 800),
            ),
        )
        assertNull(ShareSheet.visibleTarget(root, inWhatsApp = true, screen))
        assertFalse(ShareSheet.canReveal("com.whatsapp", "com.whatsapp"))
    }

    @Test fun sendAndOtherAppsAreNeverChosen() {
        val root = n(
            top = 1000, bottom = 1900, left = 0, right = 1080,
            kids = arrayOf(app("Send", 40, 1100), app("Drive", 240, 1100), app("Messages", 440, 1100)),
        )
        assertNull(ShareSheet.visibleTarget(root, false, screen))
        val plan = ShareSheet.planReveal(root, screen, attempt = 0)
        assertTrue(plan is ShareReveal.Accessibility)
        if (plan is ShareReveal.Tap) {
            assertFalse(plan.x in 40..200 && plan.y in 1100..1180)
        }
    }

    @Test fun collapsedSheetHidesWacrUntilExpanded() {
        val collapsed = n(
            id = "android:id/contentPanel",
            top = 1400, bottom = 1920, left = 0, right = 1080, scrollable = true,
            kids = arrayOf(
                n(id = "android:id/drag_handle", desc = "Drag handle", top = 1410, bottom = 1440, left = 480, right = 600, clickable = true),
                app("WhatsApp", 40, 1500),
                app("Drive", 240, 1500),
                app("wacr", 440, 1980, visible = false),
            ),
        )
        assertNull(ShareSheet.visibleTarget(collapsed, false, screen))
        assertNotNull(ShareSheet.hiddenTarget(collapsed, false, screen))
        val first = ShareSheet.planReveal(collapsed, screen, attempt = 0)
        assertTrue(first is ShareReveal.Accessibility || first is ShareReveal.Swipe)

        val expanded = n(
            id = "android:id/contentPanel",
            top = 400, bottom = 1920, left = 0, right = 1080, scrollable = true,
            kids = arrayOf(
                app("WhatsApp", 40, 500),
                app("Drive", 240, 500),
                app("wacr", 440, 900),
            ),
        )
        assertEquals("wacr", ShareSheet.visibleTarget(expanded, false, screen)!!.text)
        assertNull(ShareSheet.hiddenTarget(expanded, false, screen))
    }

    @Test fun dragHandleIsTappedOnceThenTheSheetIsSwiped() {
        val collapsed = n(
            top = 1400, bottom = 1920, left = 0, right = 1080,
            kids = arrayOf(
                n(id = "com.android.intentresolver:id/drag_handle", desc = "Drag handle", top = 1412, bottom = 1444, left = 490, right = 590, clickable = true),
                app("Drive", 40, 1500),
                app("Files", 240, 1500),
            ),
        )
        val tap = ShareSheet.planReveal(collapsed, screen, attempt = 0)
        assertTrue(tap is ShareReveal.Tap)
        tap as ShareReveal.Tap
        assertTrue(tap.handle)
        assertEquals(540, tap.x)
        val next = ShareSheet.planReveal(collapsed, screen, attempt = 1, handleTapped = true)
        assertTrue(next is ShareReveal.Accessibility || next is ShareReveal.Swipe)
        assertFalse(next is ShareReveal.Tap)
    }

    @Test fun miuiSingleRowPlansAHorizontalSwipe() {
        val row = n(
            top = 1600, bottom = 1880, left = 0, right = 1080, scrollable = true,
            kids = arrayOf(
                app("WhatsApp", 20, 1640),
                app("Gallery", 220, 1640),
                app("Drive", 420, 1640),
                app("Files", 620, 1640),
            ),
        )
        assertNull(ShareSheet.visibleTarget(row, false, screen))
        val swipe = ShareSheet.planReveal(row, screen, attempt = 2, handleTapped = true, expandTapped = true)
        assertTrue(swipe is ShareReveal.Swipe)
        swipe as ShareReveal.Swipe
        assertTrue(swipe.x1 > swipe.x2)
        assertEquals(swipe.y1, swipe.y2)
        val rtl = ShareSheet.planReveal(row, screen, attempt = 2, rtl = true, handleTapped = true, expandTapped = true)
        rtl as ShareReveal.Swipe
        assertTrue(rtl.x1 < rtl.x2)
    }

    @Test fun offscreenWacrToTheRightScrollsSideways() {
        val row = n(
            top = 1600, bottom = 1880, left = 0, right = 1080, scrollable = true,
            kids = arrayOf(
                app("WhatsApp", 20, 1640),
                app("wacr", 1200, 1640, visible = false),
            ),
        )
        assertNull(ShareSheet.visibleTarget(row, false, screen))
        val plan = ShareSheet.planReveal(row, screen, attempt = 0)
        assertTrue(plan is ShareReveal.Swipe)
        plan as ShareReveal.Swipe
        assertTrue(plan.x1 > plan.x2)
    }

    @Test fun revealsStopAfterTheBoundAndWhatsAppIsNeverRevealed() {
        val row = n(kids = arrayOf(app("Drive", 40, 1500), app("Files", 240, 1500)))
        assertNull(ShareSheet.planReveal(row, screen, attempt = ShareSheet.MAX_REVEALS))
        assertNull(ShareSheet.planReveal(row, screen, attempt = -1))
        assertFalse(ShareSheet.canReveal("com.whatsapp", "com.whatsapp"))
        assertFalse(ShareSheet.canReveal("app.wacr", "com.whatsapp"))
        assertTrue(ShareSheet.canReveal("com.android.intentresolver", "com.whatsapp"))
        assertTrue(ShareSheet.looksLikeShareSheet(row, "com.android.intentresolver"))
        assertFalse(ShareSheet.looksLikeShareSheet(row, "com.whatsapp"))
    }

    @Test fun expandControlIsTappedAndSendIsIgnored() {
        val sheet = n(
            top = 1200, bottom = 1920, left = 0, right = 1080,
            kids = arrayOf(
                n(text = "See all", top = 1220, bottom = 1280, left = 800, right = 1040, clickable = true),
                n(text = "Send", desc = "Send", top = 1700, bottom = 1800, left = 800, right = 1040, clickable = true),
                app("Drive", 40, 1400),
            ),
        )
        val tap = ShareSheet.planReveal(sheet, screen, attempt = 0, handleTapped = true)
        assertTrue(tap is ShareReveal.Tap)
        tap as ShareReveal.Tap
        assertFalse(tap.handle)
        assertEquals(920, tap.x)
        assertEquals(1250, tap.y)
    }

    private fun tab(label: String, left: Int, selected: Boolean) = n(
        text = label, top = 1100, bottom = 1200, left = left, right = left + 300, clickable = true, selected = selected,
    )

    /** Chooser with Personal/Work tabs in a profile_pager; wacr is hidden below the fold. */
    private fun profiledSheet(personalSelected: Boolean, wacrLeft: Int = 440, wacrVisible: Boolean = false) = n(
        id = "android:id/contentPanel", top = 1000, bottom = 1920, left = 0, right = 1080,
        kids = arrayOf(
            n(
                id = "android:id/profile_tabs", top = 1100, bottom = 1200, left = 0, right = 1080,
                kids = arrayOf(tab("Personal", 100, personalSelected), tab("Work", 600, !personalSelected)),
            ),
            n(
                id = "android:id/profile_pager", className = "androidx.viewpager.widget.ViewPager",
                top = 1200, bottom = 1920, left = 0, right = 1080, scrollable = true,
                kids = arrayOf(
                    n(
                        id = "android:id/resolver_list", top = 1200, bottom = 1920, left = 0, right = 1080, scrollable = true,
                        kids = arrayOf(
                            app("Drive", 40, 1300),
                            app("Files", 240, 1300),
                            app("wacr", wacrLeft, 1300, visible = wacrVisible),
                        ),
                    ),
                ),
            ),
        ),
    )

    private fun isSideways(p: ShareReveal?) = p is ShareReveal.Swipe && p.y1 == p.y2 && p.x1 != p.x2

    @Test fun profileTabsAreDetected() {
        assertTrue(ShareSheet.hasProfileTabs(profiledSheet(personalSelected = true)))
        val plain = n(kids = arrayOf(app("Drive", 40, 1500), app("wacr", 240, 1500)))
        assertFalse(ShareSheet.hasProfileTabs(plain))
        val pagerOnly = n(
            id = "android:id/contentPanel",
            kids = arrayOf(
                n(
                    id = "android:id/profile_pager",
                    className = "com.android.internal.app.ResolverViewPager",
                    kids = arrayOf(app("Drive", 40, 1500), app("Files", 240, 1500)),
                ),
            ),
        )
        assertFalse(ShareSheet.hasProfileTabs(pagerOnly))
    }

    @Test fun pagerWithoutWorkTabsStillPlansSidewaysSwipe() {
        val row = n(
            id = "android:id/profile_pager",
            className = "com.android.internal.app.ResolverViewPager",
            top = 1600, bottom = 1880, left = 0, right = 1080, scrollable = true,
            kids = arrayOf(
                app("WhatsApp", 20, 1640),
                app("Gallery", 220, 1640),
                app("Drive", 420, 1640),
                app("Files", 620, 1640),
            ),
        )
        val swipe = ShareSheet.planReveal(row, screen, attempt = 2, handleTapped = true, expandTapped = true)
        assertTrue(swipe is ShareReveal.Swipe)
        swipe as ShareReveal.Swipe
        assertTrue(swipe.x1 > swipe.x2)
        assertEquals(swipe.y1, swipe.y2)
    }

    @Test fun profiledSheetNeverPlansSidewaysSwipe() {
        val sheet = profiledSheet(personalSelected = true)
        for (attempt in 0 until ShareSheet.MAX_REVEALS) {
            val plan = ShareSheet.planReveal(sheet, screen, attempt, handleTapped = true, expandTapped = true)
            assertFalse("attempt $attempt planned $plan", isSideways(plan))
        }
        for (rtl in listOf(false, true)) {
            for (attempt in 0 until ShareSheet.MAX_REVEALS) {
                val plan = ShareSheet.planReveal(sheet, screen, attempt, rtl = rtl, handleTapped = true, expandTapped = true)
                assertFalse("rtl=$rtl attempt $attempt planned $plan", isSideways(plan))
            }
        }
    }

    @Test fun profiledSheetUsesVerticalScrollOrExpand() {
        val sheet = profiledSheet(personalSelected = true)
        val plan = ShareSheet.planReveal(sheet, screen, attempt = 1, handleTapped = true, expandTapped = true)
        assertTrue(plan is ShareReveal.Swipe)
        plan as ShareReveal.Swipe
        assertEquals(plan.x1, plan.x2)
        assertTrue(plan.y1 > plan.y2)
        assertFalse(isSideways(ShareSheet.planReveal(sheet, screen, attempt = 5, handleTapped = true, expandTapped = true)))
    }

    @Test fun wacrOffscreenToTheRightInProfiledSheetDoesNotSwipeSideways() {
        val sheet = profiledSheet(personalSelected = true, wacrLeft = 1200)
        val plan = ShareSheet.planReveal(sheet, screen, attempt = 0)
        assertNotNull(plan)
        assertFalse(isSideways(plan))
    }

    @Test fun workTabSelectedTapsPersonalTab() {
        val sheet = profiledSheet(personalSelected = false)
        assertTrue(ShareSheet.needsPersonalTab(sheet, screen))
        val plan = ShareSheet.planReveal(sheet, screen, attempt = 2)
        assertTrue(plan is ShareReveal.Tap)
        plan as ShareReveal.Tap
        assertTrue(plan.profile)
        assertEquals(250, plan.x)
        assertEquals(1150, plan.y)
        assertFalse(ShareSheet.needsPersonalTab(profiledSheet(personalSelected = true), screen))
    }

    @Test fun horizontalPagersAreSkippedByScroll() {
        assertTrue(ShareSheet.isHorizontalPager("android:id/profile_pager", ""))
        assertTrue(ShareSheet.isHorizontalPager("", "androidx.viewpager.widget.ViewPager"))
        assertTrue(ShareSheet.isHorizontalPager("", "androidx.viewpager2.widget.ViewPager2"))
        assertFalse(ShareSheet.isHorizontalPager("android:id/resolver_list", "android.widget.ListView"))
        assertFalse(ShareSheet.isHorizontalPager("android:id/resolver_grid", "android.widget.GridView"))
    }
}
