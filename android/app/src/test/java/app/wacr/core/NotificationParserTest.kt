package app.wacr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationParserTest {
    private fun raw(
        pkg: String = "com.whatsapp",
        title: String? = "Alice",
        conv: String? = null,
        group: Boolean = false,
        summary: Boolean = false,
        style: Boolean = true,
        msgs: List<RawMessage> = listOf(RawMessage("Alice", "hi there", 1000)),
        text: String? = "hi there",
    ) = RawNotification(pkg, "0|$pkg|1|k|10", 999, title, text, conv, group, summary, style, msgs, true)

    @Test fun directMessage() {
        val u = NotificationParser.parse(raw())!!
        assertEquals("Alice", u.who)
        assertEquals("hi there", u.preview)
        assertEquals(1, u.unread)
        assertEquals(1000, u.lastTime)
        assertTrue(u.canReply)
    }

    @Test fun groupUsesConversationTitleAndSenderPrefix() {
        val u = NotificationParser.parse(
            raw(
                title = "Family: Bob", conv = "Family (3 messages)", group = true,
                msgs = listOf(RawMessage("Bob", "one", 1), RawMessage("Carol", "two", 2), RawMessage("Bob", "three", 3)),
            ),
        )!!
        assertEquals("Family", u.who)
        assertEquals("Bob: three", u.preview)
        assertEquals(3, u.unread)
    }

    @Test fun businessAppAccepted() {
        assertNotNull(NotificationParser.parse(raw(pkg = "com.whatsapp.w4b")))
    }

    @Test fun ignoresOtherPackagesSummariesAndNonMessaging() {
        assertNull(NotificationParser.parse(raw(pkg = "org.telegram.messenger")))
        assertNull(NotificationParser.parse(raw(summary = true)))
        assertNull(NotificationParser.parse(raw(style = false, title = "Checking for new messages")))
        assertNull(NotificationParser.parse(raw(title = "WhatsApp")))
    }

    @Test fun blankMessagesDropped() {
        assertNull(NotificationParser.parse(raw(msgs = listOf(RawMessage("Alice", "  ", 1)), text = "")))
    }

    @Test fun zeroTimeFallsBackToPostTime() {
        val u = NotificationParser.parse(raw(msgs = listOf(RawMessage("Alice", "x", 0))))!!
        assertEquals(999, u.messages[0].time)
    }
}
