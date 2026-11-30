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
        hints: IdentityHints = IdentityHints(),
    ) = RawNotification(pkg, "0|$pkg|1|k|10", 999, title, text, conv, group, summary, style, msgs, true, hints)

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

    @Test fun directChatNumberAndJid() {
        val u = NotificationParser.parse(
            raw(
                hints = IdentityHints(
                    personUris = listOf("tel:+1 555-000-1111"),
                    shortcutId = "15550001111@s.whatsapp.net",
                ),
            ),
        )!!
        assertEquals("Alice", u.who)
        assertEquals("15550001111", u.number)
        assertEquals("15550001111@s.whatsapp.net", u.jid)
    }

    @Test fun unknownIdentityStaysNull() {
        val u = NotificationParser.parse(raw())!!
        assertNull(u.number)
        assertNull(u.jid)
    }

    @Test fun groupJidIgnoresParticipantPhone() {
        val u = NotificationParser.parse(
            raw(
                title = "Family", conv = "Family", group = true,
                hints = IdentityHints(
                    personUris = listOf("tel:+15550002222"),
                    personKeys = listOf("15550002222@s.whatsapp.net"),
                    shortcutId = "shortcut:120363123456789012@g.us",
                ),
            ),
        )!!
        assertEquals("Family", u.who)
        assertNull(u.number)
        assertEquals("120363123456789012@g.us", u.jid)
    }

    @Test fun telFillsNumberWhenOnlyALidIsKnown() {
        val u = NotificationParser.parse(
            raw(hints = IdentityHints(personUris = listOf("tel:+201277903148"), personKeys = listOf("123456789012345@lid"))),
        )!!
        assertEquals("201277903148", u.number)
        assertEquals("123456789012345@lid", u.jid)
    }

    @Test fun extraStringCanCarryTheConversationJid() {
        val u = NotificationParser.parse(
            raw(hints = IdentityHints(extras = listOf("hello", "jid=15550003333@s.whatsapp.net"))),
        )!!
        assertEquals("15550003333", u.number)
        assertEquals("15550003333@s.whatsapp.net", u.jid)
    }

    @Test fun zeroTimeFallsBackToPostTime() {
        val u = NotificationParser.parse(raw(msgs = listOf(RawMessage("Alice", "x", 0))))!!
        assertEquals(999, u.messages[0].time)
    }
}
