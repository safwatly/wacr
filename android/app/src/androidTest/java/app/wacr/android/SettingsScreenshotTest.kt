package app.wacr.android

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.text.Selection
import android.text.Spannable
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.wacr.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Renders MainActivity on a device. The host takes adb screencaps while [hold] waits.
 * scrolled.png is the lower half drawn from the live view hierarchy, because that
 * section is taller than one phone viewport.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class SettingsScreenshotTest {
    @After
    fun clearOverride() {
        MainActivity.statusOverride = null
        clearRelay()
    }

    @Test
    fun blocked() {
        clearRelay()
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        scenario.onActivity { activity ->
            assertEquals("Blocked", activity.findViewById<TextView>(R.id.verdict).text.toString())
            assertEquals("Notification access is off.", activity.findViewById<TextView>(R.id.reason).text.toString())
            assertEquals("Blocked: phone permission is off", activity.findViewById<TextView>(R.id.fact_call_guard).text.toString())
            assertEquals("http://127.0.0.1:8765", activity.findViewById<TextView>(R.id.fact_api).text.toString())
            assertEquals("0 waiting", activity.findViewById<TextView>(R.id.fact_queue).text.toString())
            assertEquals("No post yet", activity.findViewById<TextView>(R.id.fact_last).text.toString())
            assertEquals("Off", activity.findViewById<TextView>(R.id.fact_relay).text.toString())
            assertEquals("", activity.findViewById<TextView>(R.id.field_relay_url).text.toString())
            assertEquals(View.GONE, activity.findViewById<View>(R.id.fact_api_error_row).visibility)
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.header_action).visibility)
            assertEquals("Allow notification access", activity.findViewById<TextView>(R.id.header_action).text.toString())
            assertEquals("OFF", activity.findViewById<TextView>(R.id.chip_notification).text.toString())
            assertEquals("OFF", activity.findViewById<TextView>(R.id.chip_listener).text.toString())
            assertEquals("OFF", activity.findViewById<TextView>(R.id.chip_accessibility).text.toString())
            assertEquals("OFF", activity.findViewById<TextView>(R.id.chip_phone).text.toString())
            assertEquals("Not connected.", activity.findViewById<TextView>(R.id.support_listener).text.toString())
            assertEquals(View.GONE, activity.findViewById<View>(R.id.advanced_body).visibility)
            assertEquals(View.GONE, activity.findViewById<View>(R.id.token_block).visibility)
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.chevron_battery).visibility)
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.chevron_app_info).visibility)
            assertNoHolo(activity)
        }
        idle()
        saveFrame("blocked")
        hold("blocked")
        scenario.close()
    }

    @Test
    fun ready() {
        clearRelay()
        MainActivity.statusOverride = StatusOverride(
            notificationAccess = true,
            listenerConnected = true,
            accessibilityRunning = true,
            busyReason = null,
            serverError = null,
            queueSize = 2,
            lastWebhookStatus = "HTTP 200",
        )
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        scenario.onActivity { activity ->
            assertEquals("Ready", activity.findViewById<TextView>(R.id.verdict).text.toString())
            assertEquals("Listening on 127.0.0.1:8765.", activity.findViewById<TextView>(R.id.reason).text.toString())
            assertEquals("Idle", activity.findViewById<TextView>(R.id.fact_call_guard).text.toString())
            assertEquals(activity.getColor(R.color.ink), activity.findViewById<TextView>(R.id.fact_call_guard).currentTextColor)
            assertEquals("2 waiting", activity.findViewById<TextView>(R.id.fact_queue).text.toString())
            assertEquals(activity.getColor(R.color.ink), activity.findViewById<TextView>(R.id.fact_queue).currentTextColor)
            assertEquals("HTTP 200", activity.findViewById<TextView>(R.id.fact_last).text.toString())
            assertEquals(activity.getColor(R.color.ink), activity.findViewById<TextView>(R.id.fact_last).currentTextColor)
            assertEquals(View.GONE, activity.findViewById<View>(R.id.header_action).visibility)
            assertEquals("ON", activity.findViewById<TextView>(R.id.chip_notification).text.toString())
            assertEquals("ON", activity.findViewById<TextView>(R.id.chip_listener).text.toString())
            assertEquals("ON", activity.findViewById<TextView>(R.id.chip_accessibility).text.toString())
            assertEquals("ON", activity.findViewById<TextView>(R.id.chip_phone).text.toString())
            assertEquals("On.", activity.findViewById<TextView>(R.id.support_notification).text.toString())
            assertEquals("Connected.", activity.findViewById<TextView>(R.id.support_listener).text.toString())
            assertEquals("Running.", activity.findViewById<TextView>(R.id.support_accessibility).text.toString())
            assertEquals("Allowed.", activity.findViewById<TextView>(R.id.support_phone).text.toString())
            assertNoHolo(activity)
        }
        idle()
        saveFrame("ready")
        hold("ready")
        scenario.close()
    }

    @Test
    fun readySave() {
        clearRelay()
        MainActivity.statusOverride = StatusOverride(
            notificationAccess = true,
            listenerConnected = true,
            accessibilityRunning = true,
            busyReason = null,
            serverError = null,
            queueSize = 2,
            lastWebhookStatus = "HTTP 200",
        )
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        scrollSaveIntoView(scenario)
        scenario.onActivity { activity ->
            assertEquals("Ready", activity.findViewById<TextView>(R.id.verdict).text.toString())
            assertEquals(View.GONE, activity.findViewById<View>(R.id.header_action).visibility)
            val save = activity.findViewById<TextView>(R.id.save_button)
            assertEquals("Save and restart", save.text.toString())
            assertEquals(activity.getColor(R.color.white), save.currentTextColor)
            val loc = IntArray(2)
            save.getLocationOnScreen(loc)
            val screenH = activity.resources.displayMetrics.heightPixels
            assertTrue("save top ${loc[1]}", loc[1] >= 0)
            assertTrue("save bottom ${loc[1] + save.height} vs $screenH", loc[1] + save.height <= screenH)
            assertNoHolo(activity)
        }
        idle()
        saveFrame("ready-save")
        hold("ready-save")
        scenario.close()
    }

    @Test
    fun relay() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        target.getSharedPreferences("wacr", Context.MODE_PRIVATE)
            .edit()
            .putString("relay_url", "https://relay.example.test")
            .commit()
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        scrollRelayIntoView(scenario)
        scenario.onActivity { activity ->
            val field = activity.findViewById<TextView>(R.id.field_relay_url)
            assertEquals("https://relay.example.test", field.text.toString())
            val fact = activity.findViewById<TextView>(R.id.fact_relay).text.toString()
            assertTrue("relay fact was $fact", fact == "On" || fact.startsWith("On · "))
            assertEquals(activity.getColor(R.color.ink), activity.findViewById<TextView>(R.id.fact_relay).currentTextColor)
            field.setText("https://other.example.test")
            activity.findViewById<View>(R.id.save_button).performClick()
            assertEquals("https://other.example.test", Relay.get(activity).config.relayUrl)
            assertEquals("https://other.example.test", field.text.toString())
            val loc = IntArray(2)
            field.getLocationOnScreen(loc)
            val screenH = activity.resources.displayMetrics.heightPixels
            assertTrue("relay field top ${loc[1]}", loc[1] >= 0)
            assertTrue("relay field bottom ${loc[1] + field.height} vs $screenH", loc[1] + field.height <= screenH)
        }
        idle()
        val card = File(extDir(), "relay-card.png")
        val latch = CountDownLatch(1)
        scenario.onActivity { activity ->
            drawThrough(activity, activity.findViewById(R.id.forwarding_card), card)
            latch.countDown()
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertTrue(card.exists() && card.length() > 1000)
        saveFrame("relay")
        hold("relay")
        scenario.close()
    }

    @Test
    fun token() {
        clearRelay()
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        target.getSharedPreferences("wacr", Context.MODE_PRIVATE)
            .edit()
            .putString("api_token", FAKE_TOKEN)
            .commit()
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        scenario.onActivity { activity ->
            activity.findViewById<View>(R.id.token_show).performClick()
        }
        idle()
        scrollTokenIntoView(scenario)
        scenario.onActivity { activity ->
            val block = activity.findViewById<View>(R.id.token_block)
            assertEquals(View.VISIBLE, block.visibility)
            val prefix = activity.findViewById<TextView>(R.id.token_prefix)
            val value = activity.findViewById<TextView>(R.id.token_value)
            assertEquals("Authorization: Bearer", prefix.text.toString())
            assertEquals(FAKE_TOKEN, value.text.toString())
            assertFalse(prefix.text.toString().contains("\u200B"))
            assertFalse(value.text.toString().contains("\u200B"))
            assertFalse(value.text.toString().contains('\n'))
            assertNull(value.transformationMethod)
            assertFalse(prefix.isTextSelectable)
            assertTrue(value.isTextSelectable)
            val copied = selectAll(value)
            assertEquals(FAKE_TOKEN, copied)
            assertEquals("Hide API token", activity.findViewById<TextView>(R.id.token_show).text.toString())
            assertEquals(View.GONE, activity.findViewById<View>(R.id.token_replaced).visibility)
        }
        idle()
        saveFrame("token")
        hold("token")
        scenario.onActivity { activity ->
            activity.findViewById<View>(R.id.token_show).performClick()
            assertEquals(View.GONE, activity.findViewById<View>(R.id.token_block).visibility)
            assertEquals("Show API token", activity.findViewById<TextView>(R.id.token_show).text.toString())
            activity.findViewById<View>(R.id.token_replace).performClick()
            assertEquals(View.GONE, activity.findViewById<View>(R.id.token_block).visibility)
            val note = activity.findViewById<TextView>(R.id.token_replaced)
            assertEquals(View.VISIBLE, note.visibility)
            assertEquals(
                "Token replaced. The old token is dead. Show it to copy the new value.",
                note.text.toString(),
            )
        }
        scenario.close()
    }

    @Test
    fun scrolled() {
        clearRelay()
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        scenario.onActivity { activity ->
            activity.findViewById<View>(R.id.advanced_header).performClick()
        }
        idle()
        val file = File(extDir(), "scrolled.png")
        val latch = CountDownLatch(1)
        scenario.onActivity { activity ->
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.advanced_body).visibility)
            val gap = activity.findViewById<View>(R.id.field_min_send_gap_s)
            val cap = activity.findViewById<View>(R.id.field_daily_cap)
            val gy = IntArray(2)
            val cy = IntArray(2)
            gap.getLocationOnScreen(gy)
            cap.getLocationOnScreen(cy)
            assertTrue("gap and cap share a row", kotlin.math.abs(gy[1] - cy[1]) < 8)
            assertTrue(gy[0] < cy[0])
            assertEquals("127.0.0.1", activity.findViewById<TextView>(R.id.field_bind_host).text.toString())
            assertEquals("8765", activity.findViewById<TextView>(R.id.field_port).text.toString())
            assertEquals("90", activity.findViewById<TextView>(R.id.field_min_send_gap_s).text.toString())
            assertEquals("30", activity.findViewById<TextView>(R.id.field_daily_cap).text.toString())
            drawLower(activity, file)
            latch.countDown()
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertTrue(file.exists() && file.length() > 1000)
        hold("scrolled")
        scenario.close()
    }

    private fun selectAll(value: TextView): String {
        val text = value.text
        check(text is Spannable) { "token line is not a spannable" }
        Selection.selectAll(text)
        val start = Selection.getSelectionStart(text)
        val end = Selection.getSelectionEnd(text)
        check(start == 0 && end == text.length) { "select all covered $start..$end of ${text.length}" }
        val copied = text.subSequence(start, end).toString()
        Selection.removeSelection(text)
        return copied
    }

    private fun scrollSaveIntoView(scenario: ActivityScenario<MainActivity>) {
        val latch = CountDownLatch(1)
        scenario.onActivity { activity ->
            val scroll = activity.findViewById<ScrollView>(R.id.page)
            val save = activity.findViewById<View>(R.id.save_button)
            scroll.post {
                val viewport = scroll.height - scroll.paddingTop - scroll.paddingBottom
                val y = (save.top - (viewport - save.height) / 2).coerceAtLeast(0)
                scroll.scrollTo(0, y)
                latch.countDown()
            }
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        idle()
    }

    private fun scrollRelayIntoView(scenario: ActivityScenario<MainActivity>) {
        val latch = CountDownLatch(1)
        scenario.onActivity { activity ->
            val scroll = activity.findViewById<ScrollView>(R.id.page)
            val field = activity.findViewById<View>(R.id.field_relay_url)
            scroll.post {
                var y = 0
                var v = field
                while (v != scroll) {
                    y += v.top
                    val parent = v.parent
                    if (parent !is View) break
                    v = parent
                }
                val viewport = scroll.height - scroll.paddingTop - scroll.paddingBottom
                scroll.scrollTo(0, (y - (viewport - field.height) / 2).coerceAtLeast(0))
                latch.countDown()
            }
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        idle()
    }

    private fun scrollTokenIntoView(scenario: ActivityScenario<MainActivity>) {
        val latch = CountDownLatch(1)
        scenario.onActivity { activity ->
            val scroll = activity.findViewById<ScrollView>(R.id.page)
            val token = activity.findViewById<View>(R.id.token_card)
            scroll.post {
                val y = (token.top - (20 * activity.resources.displayMetrics.density).toInt()).coerceAtLeast(0)
                scroll.scrollTo(0, y)
                latch.countDown()
            }
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        idle()
    }

    /** Draws the live page from the top through [end], so a system dialog cannot cover the field. */
    private fun drawThrough(activity: Activity, end: View, file: File) {
        val scroll = activity.findViewById<ScrollView>(R.id.page)
        val content = scroll.getChildAt(0)
        val bottom = offsetIn(content, end) + end.height + scroll.paddingBottom
        val width = scroll.width
        check(width > 0 && bottom > 0) { "layout not ready w=$width h=$bottom" }
        val bmp = Bitmap.createBitmap(width, bottom, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.parseColor("#F8F4EE"))
        canvas.translate(scroll.paddingLeft.toFloat(), 0f)
        content.draw(canvas)
        FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun offsetIn(content: View, view: View): Int {
        var y = 0
        var v = view
        while (v != content) {
            y += v.top
            val parent = v.parent
            if (parent !is View) break
            v = parent
        }
        return y
    }

    private fun drawLower(activity: Activity, file: File) {
        val scroll = activity.findViewById<ScrollView>(R.id.page)
        val content = scroll.getChildAt(0)
        val advanced = activity.findViewById<View>(R.id.advanced_card)
        val density = activity.resources.displayMetrics.density
        val top = (advanced.top - (12 * density).toInt()).coerceAtLeast(0)
        val width = scroll.width
        val height = content.height - top + scroll.paddingBottom
        check(width > 0 && height > 0) { "layout not ready w=$width h=$height" }
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.parseColor("#F8F4EE"))
        canvas.translate(scroll.paddingLeft.toFloat(), -top.toFloat())
        content.draw(canvas)
        FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun saveFrame(name: String) {
        val bmp = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
            ?: error("framebuffer capture failed")
        val file = File(extDir(), "$name-frame.png")
        FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun hold(name: String) {
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.filesDir
        File(dir, "ready-$name").writeText("1")
        val done = File(dir, "done-$name")
        val deadline = System.currentTimeMillis() + 90_000
        while (!done.exists() && System.currentTimeMillis() < deadline) {
            Thread.sleep(200)
        }
    }

    private fun idle() {
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        Thread.sleep(400)
    }

    private fun extDir(): File {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        // Emulated storage can be UNMOUNTABLE. Internal files are still pullable with run-as.
        val dir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        dir.mkdirs()
        return dir
    }

    private fun clearRelay() {
        InstrumentationRegistry.getInstrumentation().targetContext
            .getSharedPreferences("wacr", Context.MODE_PRIVATE)
            .edit()
            .remove("relay_url")
            .commit()
    }

    private fun assertNoHolo(activity: Activity) {
        val green = activity.getColor(android.R.color.holo_green_dark)
        val red = activity.getColor(android.R.color.holo_red_dark)
        fun walk(v: View) {
            if (v is TextView) {
                val c = v.currentTextColor
                assertFalse("holo green on ${v.text}", c == green)
                assertFalse("holo red on ${v.text}", c == red)
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(activity.window.decorView)
    }

    companion object {
        const val FAKE_TOKEN = "00112233445566778899aabbccddeeff0011223344556677"
    }
}
