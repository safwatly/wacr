package app.wacr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiParsersTest {
    private fun n(id: String = "", text: String = "", desc: String = "", bottom: Int = 0, vararg kids: UiNode) =
        UiNode(if (id.isEmpty()) "" else "com.whatsapp:id/$id", text, desc, 0, bottom, false, kids.toList())

    @Test fun tickStatuses() {
        assertEquals("read", TickParser.status("Read"))
        assertEquals("delivered", TickParser.status("Delivered"))
        assertEquals("sent", TickParser.status("Sent"))
        assertEquals("pending", TickParser.status("Pending"))
        assertEquals("delivered", TickParser.status("تم التسليم"))
        assertEquals("sent", TickParser.status("تم الإرسال"))
        assertEquals("pending", TickParser.status("يتم الإرسال"))
        assertNull(TickParser.status(""))
        assertNull(TickParser.status("Voice call"))
        assertTrue(TickParser.isDelivered("read"))
        assertFalse(TickParser.isDelivered("sent"))
    }

    @Test fun newestTickIsLowestOnScreen() {
        val root = n(
            "", "", "", 0,
            n("status", desc = "Read", bottom = 400),
            n("status", desc = "Delivered", bottom = 900),
            n("status", desc = "", bottom = 1000),
        )
        assertEquals("delivered" to "Delivered", TickParser.newest(root))
        assertEquals(3, TickParser.all(root).size)
    }

    private fun row(name: String, preview: String, count: String? = null, muted: Boolean = false): UiNode {
        val kids = mutableListOf(
            n("conversations_row_contact_name", text = name),
            n("single_msg_tv", text = preview),
            n("conversations_row_date", text = "09:12"),
        )
        if (count != null) kids.add(n("conversations_row_message_count", desc = count))
        if (muted) kids.add(n("mute_indicator"))
        return n("contact_row_container", "", "", 0, *kids.toTypedArray())
    }

    @Test fun chatListParsesRows() {
        val root = n(
            "conversations_coordinator_layout", "", "", 0,
            row("Alice", "see you", "3 unread messages"),
            row("Team", "ok", muted = true),
            row("Alice", "dup"),
        )
        val r = ChatListParser.parse(root)
        assertTrue(r.getBoolean("ok"))
        val chats = r.getJSONArray("chats")
        assertEquals(2, chats.length())
        assertEquals(3, chats.getJSONObject(0).getInt("unread"))
        assertEquals("09:12", chats.getJSONObject(0).getString("time"))
        assertTrue(chats.getJSONObject(1).getBoolean("muted"))
        assertEquals(0, chats.getJSONObject(1).getInt("unread"))
    }

    @Test fun chatListErrors() {
        assertEquals("not_logged_in", ChatListParser.parse(n(text = "Agree and continue")).getString("error"))
        assertEquals("no_chat_list", ChatListParser.parse(n(text = "something")).getString("error"))
    }

    @Test fun targets() {
        assertEquals(Target.Self, Targets.parse("self"))
        assertEquals(Target.Number("15550001111"), Targets.parse("+1 (555) 000-1111"))
        try {
            Targets.parse("Alice"); throw AssertionError()
        } catch (e: TargetError) {
            assertEquals("title_not_supported", e.error)
        }
        try {
            Targets.parse("12345"); throw AssertionError()
        } catch (e: TargetError) {
        }
        assertTrue(Targets.allowed(Target.Number("15550001111"), emptyList()))
        assertTrue(Targets.allowed(Target.Self, listOf("1")))
        assertTrue(Targets.allowed(Target.Number("15550001111"), listOf("+1 555 000 1111")))
        assertFalse(Targets.allowed(Target.Number("15550002222"), listOf("15550001111")))
    }
}
