package app.wacr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeduperAndPayloadTest {
    private fun upd(vararg m: Pair<String, Long>, group: Boolean = false): ChatUpdate {
        val msgs = m.map { IncomingMessage("com.whatsapp", "k", "Chat", group, "Bob", it.first, it.second) }
        return ChatUpdate("com.whatsapp", "k", "Chat", group, msgs.size, msgs.last().text, msgs.last().time, msgs)
    }

    @Test fun repostedHistoryYieldsOnlyNewMessages() {
        val d = Deduper()
        assertEquals(1, d.fresh(upd("a" to 1))!!.messages.size)
        assertNull(d.fresh(upd("a" to 1)))
        val second = d.fresh(upd("a" to 1, "b" to 2))!!
        assertEquals(listOf("b"), second.messages.map { it.text })
        assertEquals("b", second.preview)
    }

    @Test fun groupPreviewKeepsSender() {
        assertEquals("Bob: hey", Deduper().fresh(upd("hey" to 5, group = true))!!.preview)
    }

    @Test fun capacityBoundsAndRestoreFromSnapshot() {
        val d = Deduper(capacity = 3)
        (1L..5L).forEach { d.fresh(upd("m$it" to it)) }
        assertEquals(3, d.snapshot().size)
        val restored = Deduper(3, d.snapshot())
        assertNull(restored.fresh(upd("m5" to 5)))
        assertNotNull(restored.fresh(upd("m1" to 1)))
    }

    @Test fun unreadPayloadMatchesWacdpShape() {
        val p = Payload.unread(listOf(upd("hello" to 1)))
        assertEquals("unread", p.getString("event"))
        val c = p.getJSONArray("chats").getJSONObject(0)
        assertEquals(setOf("who", "preview", "unread", "muted", "number", "jid"), c.keys().asSequence().toSet())
        assertEquals("Chat", c.getString("who"))
        assertEquals("hello", c.getString("preview"))
        assertEquals(1, c.getInt("unread"))
        assertFalse(c.getBoolean("muted"))
        assertTrue(c.isNull("number"))
        assertTrue(c.isNull("jid"))
    }

    @Test fun unreadPayloadAddsIdentityWithoutDroppingWacdpKeys() {
        val u = upd("hello" to 1).copy(number = "15550001111", jid = "15550001111@s.whatsapp.net")
        val c = Payload.unread(listOf(u)).getJSONArray("chats").getJSONObject(0)
        assertEquals("Chat", c.getString("who"))
        assertEquals("hello", c.getString("preview"))
        assertEquals(1, c.getInt("unread"))
        assertFalse(c.getBoolean("muted"))
        assertEquals("15550001111", c.getString("number"))
        assertEquals("15550001111@s.whatsapp.net", c.getString("jid"))
        val detail = Payload.detail(u)
        assertEquals("15550001111", detail.getString("number"))
        assertEquals("k", detail.getString("chat_key"))
    }

    @Test fun wedgePayload() {
        val p = Payload.wedge("x")
        assertEquals("wedge", p.getString("event"))
        assertEquals(0, p.getJSONArray("chats").length())
    }

    @Test fun denylistSubstringCaseInsensitive() {
        assertTrue(Payload.isDenied("Some Noisy Group", listOf("noisy")))
        assertFalse(Payload.isDenied("Alice", listOf("noisy", " ")))
    }
}
