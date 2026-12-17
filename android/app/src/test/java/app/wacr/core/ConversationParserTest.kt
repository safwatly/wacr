package app.wacr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationParserTest {
    private fun n(
        id: String = "",
        text: String = "",
        desc: String = "",
        top: Int = 0,
        bottom: Int = 0,
        vararg kids: UiNode,
    ) = UiNode(
        id = if (id.isEmpty()) "" else "com.whatsapp:id/$id",
        text = text,
        desc = desc,
        top = top,
        bottom = bottom,
        children = kids.toList(),
        left = 10,
        right = 100,
    )

    private fun line(kind: String, text: String, time: String, fromMe: Boolean = false, sender: String? = null, duration: String? = null) =
        ChatLine(fromMe, sender, text, time, kind, duration)

    @Test fun textVoiceAndGroupSenderOldestFirst() {
        val root = n(
            "list",
            kids = arrayOf(
                n("conversation_row_date_divider", text = "Today", top = 10),
                n(
                    "conversation_row_text", top = 400,
                    kids = arrayOf(
                        n("name_in_group_tv", text = "Bob"),
                        n("message_text", text = "later"),
                        n("date", text = "19:50"),
                        n("status", desc = "Read"),
                    ),
                ),
                n(
                    "conversation_row_audio", top = 80,
                    kids = arrayOf(
                        n("control_btn", desc = "Play voice message"),
                        n("duration", text = "0:12"),
                        n("date", text = "19:41"),
                    ),
                ),
                n("image", desc = "avatar"),
            ),
        )
        val lines = ConversationParser.parse(root)
        assertEquals(2, lines.size)
        assertEquals("voice", lines[0].kind)
        assertEquals("0:12", lines[0].duration)
        assertEquals("", lines[0].text)
        assertFalse(lines[0].fromMe)
        assertEquals("text", lines[1].kind)
        assertEquals("later", lines[1].text)
        assertEquals("Bob", lines[1].sender)
        assertTrue(lines[1].fromMe)
        assertNull(lines[0].sender)
    }

    @Test fun mediaKindsAndDeleted() {
        val root = n(
            kids = arrayOf(
                n("conversation_row_image", top = 1, kids = arrayOf(n("image", desc = "Photo"), n("caption", text = "look"), n("date", text = "1:01"))),
                n("conversation_row_video", top = 2, kids = arrayOf(n("video_container", desc = "Video"), n("date", text = "1:02"))),
                n("conversation_row_document", top = 3, kids = arrayOf(n("document_title", text = "report.pdf"), n("date", text = "1:03"))),
                n("conversation_row_sticker", top = 4, kids = arrayOf(n("sticker_image", desc = "Sticker"), n("date", text = "1:04"))),
                n("conversation_text_row", top = 5, kids = arrayOf(n("message_text", text = "This message was deleted"), n("date", text = "1:05"))),
                n("conversation_row_location", top = 6, kids = arrayOf(n("place_name", text = "Cafe"), n("date", text = "1:06"))),
            ),
        )
        val kinds = ConversationParser.parse(root).map { it.kind to it.text }
        assertEquals(
            listOf(
                "image" to "look",
                "video" to "",
                "document" to "report.pdf",
                "sticker" to "",
                "deleted" to "This message was deleted",
                "other" to "Cafe",
            ),
            kinds,
        )
    }

    @Test fun quoteDoesNotStealBodyOrOutgoingFlag() {
        val root = n(
            "main_layout", top = 20,
            kids = arrayOf(
                n(
                    "quoted_message_holder",
                    kids = arrayOf(n("message_text", text = "old"), n("status", desc = "Read")),
                ),
                n("message_text", text = "new reply"),
                n("date", text = "2:00"),
            ),
        )
        val line = ConversationParser.parse(n(kids = arrayOf(root))).single()
        assertEquals("new reply", line.text)
        assertFalse(line.fromMe)
        assertEquals("text", line.kind)
    }

    @Test fun unnamedBubbleStillParsedAndReadMoreStripped() {
        val bubble = n(
            top = 30,
            kids = arrayOf(
                n("message_text", text = "hello there\nRead more"),
                n("date", text = "3:00"),
            ),
        )
        val line = ConversationParser.parse(n(kids = arrayOf(bubble))).single()
        assertEquals("hello there", line.text)
        assertEquals("text", line.kind)
    }

    @Test fun readMoreNeverMatchesSend() {
        assertTrue(ReadMore.isControl(n("read_more", text = "Read more")))
        assertTrue(ReadMore.isControl(n("message_text", text = "long one Read more")))
        assertTrue(ReadMore.isControl(n(text = "اقرأ المزيد")))
        assertFalse(ReadMore.isControl(n("send", text = "Read more")))
        assertFalse(ReadMore.isControl(n("entry", text = "Read more")))
        assertFalse(ReadMore.isControl(n(desc = "Send")))
        assertFalse(ReadMore.isControl(n("message_text", text = "please read more carefully")))
        assertTrue(ReadMore.exactLabel(n(text = "Read more")))
        assertFalse(ReadMore.exactLabel(n("message_text", text = "hello Read more")))
    }

    @Test fun mergeScrollUpAndExpandedText() {
        val page1 = listOf(
            line("text", "c", "19:03"),
            line("text", "d…", "19:04"),
            line("text", "e", "19:05", fromMe = true),
        )
        val page2 = listOf(
            line("text", "a", "19:01"),
            line("text", "b", "19:02"),
            line("text", "c", "19:03"),
            line("text", "d… Read more was expanded into the full sentence", "19:04"),
        )
        val merged = ConversationParser.merge(page1, page2)
        assertEquals(listOf("a", "b", "c", "d… Read more was expanded into the full sentence", "e"), merged.map { it.text })
        assertTrue(merged.last().fromMe)
    }

    @Test fun mergeWithNoOverlapPrependsOlderPage() {
        val acc = listOf(line("voice", "", "19:10", duration = "0:01"))
        val older = listOf(line("text", "way up", "18:00"))
        assertEquals(listOf("way up", ""), ConversationParser.merge(acc, older).map { it.text })
    }
}
