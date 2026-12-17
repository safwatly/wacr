package app.wacr.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.ZoneOffset

class ActionsTest {
    private fun n(id: String = "", text: String = "", desc: String = "", top: Int = 0, bottom: Int = 0, left: Int = 0, right: Int = 0, vararg kids: UiNode) =
        UiNode(if (id.isEmpty()) "" else "com.whatsapp:id/$id", text, desc, top, bottom, false, kids.toList(), left, right)

    private fun row(text: String, time: String, outgoing: Boolean, top: Int, quoted: Boolean = false): UiNode {
        val kids = mutableListOf<UiNode>()
        if (quoted) kids += n("quoted_message_holder", kids = arrayOf(n("quoted_text", text = "old")))
        kids += n("message_text", text = text, top = top, bottom = top + 70, left = 400, right = 900)
        kids += n("date", text = time)
        if (outgoing) kids += n("status", desc = "Read")
        return n("conversation_row_text", top = top - 10, bottom = top + 80, kids = kids.toTypedArray())
    }

    private val chat = n(
        "list",
        kids = arrayOf(
            n("conversation_row_date_divider", text = "Today"),
            row("hello there", "10:00", false, 300),
            row("wacr act A", "10:05", true, 400),
            row("wacr act A", "10:09", true, 500),
            row("Wacr Act A plus more", "10:10", true, 600, quoted = true),
        ),
    )

    @Test fun labelsMatchExactlyEnglishAndArabic() {
        assertTrue(ActionLabels.matches("Reply", ActionLabels.REPLY))
        assertTrue(ActionLabels.matches("  reply ", ActionLabels.REPLY))
        assertTrue(ActionLabels.matches("رد", ActionLabels.REPLY))
        assertTrue(ActionLabels.matches("حذف للجميع", ActionLabels.DELETE_FOR_EVERYONE))
        assertTrue(ActionLabels.matches("Delete for me", ActionLabels.DELETE_FOR_ME))
        assertTrue(ActionLabels.matches("Unarchive chat", ActionLabels.UNARCHIVE))
        assertTrue(ActionLabels.matches("إلغاء أرشفة المحادثة", ActionLabels.UNARCHIVE))
        // row action buttons such as "Forward report.pdf" must not look like the toolbar Forward button
        assertFalse(ActionLabels.matches("Forward report.pdf", ActionLabels.FORWARD))
        assertFalse(ActionLabels.matches("Delete for everyone", ActionLabels.DELETE))
        assertFalse(ActionLabels.matches(null, ActionLabels.EDIT))
    }

    @Test fun selfMarkers() {
        assertTrue(ActionLabels.isSelfMarker("@safwatly (You)"))
        assertTrue(ActionLabels.isSelfMarker("(أنت) اسم"))
        assertTrue(ActionLabels.isSelfMarker("Message yourself"))
        assertTrue(ActionLabels.isSelfMarker("رسالة لنفسك"))
        assertFalse(ActionLabels.isSelfMarker("Hossam"))
        assertFalse(ActionLabels.isSelfMarker(null))
    }

    @Test fun finderPrefersExactAndNewest() {
        val m = MessageFinder.find(chat, "wacr act A")!!
        assertEquals("10:09", m.time)
        assertTrue(m.outgoing)
        assertEquals(450, m.centerX / 1 - 200)
        assertEquals(535, m.centerY)
    }

    @Test fun finderFallsBackToContains() {
        val m = MessageFinder.find(chat, "plus more")!!
        assertEquals("Wacr Act A plus more", m.text)
    }

    @Test fun finderFiltersByTimeAndDirection() {
        assertEquals("10:05", MessageFinder.find(chat, "wacr act A", time = "10:05")!!.time)
        assertNull(MessageFinder.find(chat, "hello there", outgoing = true))
        assertFalse(MessageFinder.find(chat, "hello there", outgoing = false)!!.outgoing)
        assertNull(MessageFinder.find(chat, "nope"))
        assertNull(MessageFinder.find(chat, "   "))
    }

    @Test fun finderCountsAndIgnoresQuotedText() {
        assertEquals(3, MessageFinder.count(chat, "wacr act a"))
        assertEquals(0, MessageFinder.count(chat, "old"))
        assertEquals(4, MessageFinder.messages(chat).size)
    }

    @Test fun emojiBarMapping() {
        assertEquals(0, EmojiBar.slot("👍"))
        assertEquals(1, EmojiBar.slot("❤️"))
        assertEquals(-1, EmojiBar.slot("🎉"))
        assertFalse(EmojiBar.supported("🎉"))
        val x0 = EmojiBar.xFor("👍", 1080)!!
        val x5 = EmojiBar.xFor("🙏", 1080)!!
        assertTrue(x0 in 150..260 && x5 in 700..850 && x5 > x0)
        assertNull(EmojiBar.xFor("🎉", 1080))
        assertEquals(1000 - 41 * 3, EmojiBar.yAbove(1000, 3f))
    }

    @Test fun reactionDetectedOnRow() {
        val plain = row("hi", "10:00", true, 100)
        assertFalse(EmojiBar.shown(plain, "👍"))
        val reacted = n("conversation_row_text", kids = arrayOf(
            n("message_text", text = "hi 👍"),
            n("reactions_bubble_layout", desc = "👍 reaction on previous message, view reactions"),
        ))
        assertTrue(EmojiBar.shown(reacted, "👍"))
    }

    @Test fun chatMatching() {
        assertTrue(ChatMatch.rowMatches("@safwatly (You)", "", Target.Self))
        assertFalse(ChatMatch.rowMatches("Hossam", "Hossam, hi", Target.Self))
        assertTrue(ChatMatch.rowMatches("+20 127 790 3148", "", Target.Number("201277903148")))
        assertFalse(ChatMatch.rowMatches("+20 100 000 0000", "", Target.Number("201277903148")))
        assertFalse(ChatMatch.rowMatches("Bob", "", Target.Number("201277903148")))
        assertTrue(ChatMatch.headerMatches("@safwatly (You)", "Message yourself", Target.Self, ""))
        assertTrue(ChatMatch.headerMatches("+20 127 790 3148", null, Target.Self, "201277903148"))
        assertFalse(ChatMatch.headerMatches("Hossam", "online", Target.Self, "201277903148"))
        assertTrue(ChatMatch.headerMatches("+20 127 790 3148", null, Target.Number("201277903148"), ""))
        assertFalse(ChatMatch.headerMatches("Hossam", null, Target.Number("201277903148"), ""))
    }

    @Test fun strictAllowlistForForwardTargets() {
        assertTrue(Targets.allowedStrict(Target.Self, emptyList()))
        assertFalse(Targets.allowedStrict(Target.Number("201000000000"), emptyList()))
        assertTrue(Targets.allowedStrict(Target.Number("201000000000"), listOf("+20 100 000 0000")))
        assertFalse(Targets.allowedStrict(Target.Number("201000000001"), listOf("201000000000")))
        // the plain allowlist stays permissive when empty
        assertTrue(Targets.allowed(Target.Number("201000000000"), emptyList()))
    }

    @Test fun containsFallbackIsAmbiguousWhenSeveralMatch() {
        assertTrue(MessageFinder.locate(chat, "wacr act") is LocateResult.Ambiguous)
        assertNull(MessageFinder.find(chat, "wacr act"))
        val unique = MessageFinder.locate(chat, "plus more")
        assertTrue(unique is LocateResult.Found)
        assertEquals("Wacr Act A plus more", (unique as LocateResult.Found).message.text)
    }

    @Test fun timeDisambiguatesExactDuplicates() {
        val early = MessageFinder.locate(chat, "wacr act A", time = "10:05")
        assertEquals("10:05", (early as LocateResult.Found).message.time)
    }

    @Test fun digitsMatchRejectsShortOrLooseOverlap() {
        assertTrue(ChatMatch.digitsMatch("+20 127 790 3148", "201277903148"))
        assertTrue(ChatMatch.digitsMatch("1277903148", "201277903148")) // 10-digit national suffix
        assertFalse(ChatMatch.digitsMatch("77903148", "201277903148")) // only 8 shared digits
        assertFalse(ChatMatch.digitsMatch("Hossam", "201277903148"))
        assertFalse(ChatMatch.rowMatches("Bob 20127790 and 3148", "preview 201277903149", Target.Number("201277903148")))
    }

    @Test fun openedIntendedAcceptsNamedHeaderChange() {
        assertEquals(true, ChatMatch.openedIntended("+20 127 790 3148", null, Target.Number("201277903148"), "", "Hossam"))
        assertEquals(true, ChatMatch.openedIntended("Hossam", "online", Target.Number("201277903148"), "", "Alice"))
        assertNull(ChatMatch.openedIntended("Hossam", "online", Target.Number("201277903148"), "", "Hossam"))
        assertEquals(true, ChatMatch.openedIntended("@safwatly (You)", "Message yourself", Target.Self, "", null))
    }

    @Test fun readOpenedAcceptsNamedHeaderWhenNothingWasOpen() {
        val target = Target.Number("15145625151")
        val fresh = ChatMatch.readOpened("Hossam", "online", target, "", null)
        assertEquals(ReadOpen.FRESH_OPEN, (fresh as ReadOpen.Ok).verifiedBy)
        // Sends still refuse this: there is no prefilled text and no previous header to compare.
        assertNull(ChatMatch.openedIntended("Hossam", "online", target, "", null))
    }

    @Test fun readOpenedPrefersDigitsThenHeaderChange() {
        val target = Target.Number("15145625151")
        val digits = ChatMatch.readOpened("+1 514-562-5151", null, target, "", null)
        assertEquals(ReadOpen.DIGITS, (digits as ReadOpen.Ok).verifiedBy)
        val changed = ChatMatch.readOpened("Hossam", "online", target, "", "Alice")
        assertEquals(ReadOpen.HEADER_CHANGED, (changed as ReadOpen.Ok).verifiedBy)
        val digitsWin = ChatMatch.readOpened("+15145625151", null, target, "", "Alice")
        assertEquals(ReadOpen.DIGITS, (digitsWin as ReadOpen.Ok).verifiedBy)
    }

    @Test fun readUriHasNoTextAndReadChatOnUiDoesNotTapSend() {
        val uri = ChatMatch.readUri("15550001111")
        assertEquals("whatsapp://send?phone=15550001111", uri)
        val keys = uri.substringAfter('?', "").split('&').map { it.substringBefore('=') }
        assertEquals(listOf("phone"), keys)
        assertFalse(keys.contains("text"))

        val read = functionSource("AndroidBackend.kt", "readChatOnUi")
        assertTrue(read.contains("ChatMatch.readUri("))
        assertFalse(read.contains("text="))
        assertFalse(read.contains("&text"))
        assertFalse(read.contains("findSend"))
        assertFalse(read.contains("setText"))
        assertFalse(read.contains("\"send\""))

        val voice = functionSource("AndroidBackend.kt", "voiceNoteOnUi")
        assertTrue(voice.contains("ChatMatch.readUri("))
        assertFalse(voice.contains("text="))
        assertFalse(voice.contains("&text"))
        assertFalse(voice.contains("findSend"))
        assertFalse(voice.contains("setText"))
    }

    @Test fun readOpenedRejectsTheSameNamedChat() {
        val target = Target.Number("15145625151")
        assertTrue(ChatMatch.readOpened("Hossam", "online", target, "", "Hossam") is ReadOpen.NotVerified)
        assertTrue(ChatMatch.readOpened("Hossam", "online", target, "", "  Hossam  ") is ReadOpen.NotVerified)
        assertTrue(ChatMatch.readOpened(null, null, target, "", null) is ReadOpen.Waiting)
        assertTrue(ChatMatch.readOpened("  ", null, target, "", null) is ReadOpen.Waiting)
    }

    private fun functionSource(fileName: String, name: String): String {
        val src = sourceFile(fileName).readText()
        val marker = "fun $name"
        val start = src.indexOf(marker)
        assertTrue("missing $marker", start >= 0)
        val next = Regex("\n    (?:override|private|internal) fun ").find(src, start + marker.length)
        return src.substring(start, next?.range?.first ?: src.length)
    }

    private fun sourceFile(name: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        val seen = HashSet<String>()
        while (dir != null && seen.add(dir.absolutePath)) {
            val hits = listOf(
                File(dir, "app/src/main/java/app/wacr/android/$name"),
                File(dir, "android/app/src/main/java/app/wacr/android/$name"),
                File(dir, "src/main/java/app/wacr/android/$name"),
            )
            hits.firstOrNull { it.isFile }?.let { return it }
            dir = dir.parentFile
        }
        error("could not find $name from ${System.getProperty("user.dir")}")
    }
}
