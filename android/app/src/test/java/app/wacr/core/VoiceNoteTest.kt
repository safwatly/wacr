package app.wacr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class VoiceNoteTest {
    private fun n(
        id: String = "",
        text: String = "",
        desc: String = "",
        top: Int = 0,
        bottom: Int = 0,
        left: Int = 0,
        right: Int = 0,
        vararg kids: UiNode,
    ) = UiNode(
        id = if (id.isEmpty()) "" else "com.whatsapp:id/$id",
        text = text,
        desc = desc,
        top = top,
        bottom = bottom,
        left = left,
        right = right,
        children = kids.toList(),
    )

    private fun voice(top: Int, time: String, duration: String) = n(
        "conversation_row_audio", top = top, bottom = top + 80, left = 0, right = 400,
        kids = arrayOf(
            n("audio_seekbar", top = top + 20, bottom = top + 60, left = 80, right = 300),
            n("duration", text = duration, top = top + 20, bottom = top + 40, left = 80, right = 140),
            n("date", text = time, top = top + 50, bottom = top + 70, left = 250, right = 320),
        ),
    )

    @Test fun newestVoiceOnScreenIsIndexZero() {
        val root = n(
            "list",
            kids = arrayOf(
                voice(40, "19:41", "0:04"),
                n(
                    "conversation_row_text", top = 140, bottom = 200, left = 0, right = 400,
                    kids = arrayOf(n("message_text", text = "hello"), n("date", text = "19:42")),
                ),
                voice(220, "19:50", "0:12"),
            ),
        )
        val bubbles = ConversationParser.voiceBubbles(root)
        assertEquals(listOf("19:41", "19:50"), bubbles.map { it.time })
        val newest = VoiceNotePicker.pick(bubbles, 0, null)
        assertEquals("19:50", newest!!.time)
        assertEquals("0:12", newest.duration)
        assertEquals(190, newest.pressX)
        assertEquals(260, newest.pressY)
        assertEquals("19:41", VoiceNotePicker.pick(bubbles, 1, null)!!.time)
        assertNull(VoiceNotePicker.pick(bubbles, 2, null))
    }

    @Test fun timeNarrowsTheIndex() {
        val bubbles = listOf(
            VoiceBubble("19:50", "0:01", 10, 1, 1),
            VoiceBubble("19:10", "0:02", 40, 1, 1),
            VoiceBubble("19:50", "0:09", 80, 1, 1),
        )
        assertEquals("0:09", VoiceNotePicker.pick(bubbles, 0, "19:50")!!.duration)
        assertEquals("0:01", VoiceNotePicker.pick(bubbles, 1, "19:50")!!.duration)
        assertNull(VoiceNotePicker.pick(bubbles, 0, "18:00"))
        assertNull(VoiceNotePicker.pick(bubbles, -1, null))
    }

    @Test fun shareLabelIsNotForwardOrSend() {
        assertTrue(ActionLabels.isShare("Share"))
        assertTrue(ActionLabels.isShare("Share…"))
        assertTrue(ActionLabels.isShare("مشاركة"))
        assertFalse(ActionLabels.isShare("Forward"))
        assertFalse(ActionLabels.isShare("إعادة توجيه"))
        assertFalse(ActionLabels.isShare("Send"))
        assertFalse(ActionLabels.isShare("Share to status"))
    }

    @Test fun fileMatchUsesTheBubbleClockOrAFreshFile() {
        val zone = ZoneId.of("UTC")
        fun at(day: Int, h: Int, m: Int) =
            ZonedDateTime.of(2026, 11, day, h, m, 30, 0, zone).toInstant().toEpochMilli()
        val now = at(30, 20, 0)
        val files = listOf(
            VoiceFile("older.opus", at(30, 19, 50), "older"),
            VoiceFile("newer.opus", at(30, 19, 51), "newer"),
            VoiceFile("morning.opus", at(30, 9, 0), "morning"),
            VoiceFile("yesterday.opus", at(28, 19, 50), "yesterday"),
        )
        assertEquals("newer.opus", VoiceFileMatch.pick(files, "19:50", now, zone)!!.name)
        assertEquals("newer.opus", VoiceFileMatch.pick(files, "7:50 PM", now, zone)!!.name)
        assertNull(VoiceFileMatch.pick(files, "04:00", now, zone))
        assertNull(VoiceFileMatch.pick(files, null, now, zone))
        val fresh = VoiceFile("just.ogg", now - 60_000, "just")
        assertEquals("just.ogg", VoiceFileMatch.pick(files + fresh, null, now, zone)!!.name)
    }

    @Test fun slotKeepsOnlyTheArmedShare() {
        val slot = VoiceSlot()
        assertFalse(slot.offer(byteArrayOf(1), "audio/ogg"))
        slot.arm()
        assertTrue(slot.offer(byteArrayOf(1, 2), "audio/ogg"))
        assertFalse(slot.offer(byteArrayOf(3), "audio/ogg"))
        val got = slot.await(1_000)
        assertEquals(2, got!!.first.size)
        assertEquals("audio/ogg", got.second)
        assertFalse(slot.isArmed())
        assertFalse(slot.offer(byteArrayOf(4), "audio/ogg"))
    }

    @Test fun cancelUnblocksTheWait() {
        val slot = VoiceSlot()
        slot.arm()
        Thread {
            Thread.sleep(50)
            slot.cancel()
        }.start()
        assertNull(slot.await(2_000))
        assertFalse(slot.isArmed())
    }
}
