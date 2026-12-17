package app.wacr.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class ActionRoutingTest {
    private val token = "0123456789abcdef0123456789abcdef"
    private val auth = "Bearer $token"
    private var now = 5_000_000L
    private var busy: String? = null
    private var allow: List<String> = emptyList()

    private class Fake : Backend, ActionBackend {
        val calls = mutableListOf<String>()
        private fun Target.s() = if (this is Target.Self) "Self" else (this as Target.Number).digits
        var result: JSONObject = JSONObject().put("ok", true).put("action_pressed", true)
        override fun health() = JSONObject().put("ok", true)
        override fun sendText(target: Target, text: String) = JSONObject().put("ok", true)
        override fun sendPdf(target: Target, fileName: String, bytes: ByteArray) = JSONObject().put("ok", true)
        override fun listChats(launch: Boolean) = JSONObject().put("ok", true)
        override fun notifications() = JSONObject().put("ok", true)
        override fun reply(chatKey: String, text: String) = JSONObject().put("ok", true)
        override fun replyWho(chatKey: String): String? = null
        override fun replyToMessage(target: Target, needle: String, text: String, time: String?): JSONObject { calls += "reply:${target.s()}:$needle:$text:${time ?: ""}"; return result }
        override fun reactToMessage(target: Target, needle: String, emoji: String, time: String?): JSONObject { calls += "react:${target.s()}:$needle:$emoji"; return result }
        override fun editOutgoing(target: Target, needle: String, text: String, time: String?): JSONObject { calls += "edit:${target.s()}:$needle:$text"; return result }
        override fun deleteOutgoing(target: Target, needle: String, forMe: Boolean, forMeOk: Boolean, time: String?): JSONObject {
            calls += "delete:${target.s()}:$needle:$forMe:$forMeOk"; return result
        }
        override fun forwardMessage(from: Target, needle: String, to: Target, time: String?): JSONObject { calls += "forward:${from.s()}:$needle:${to.s()}"; return result }
        override fun archiveChat(target: Target, unarchive: Boolean): JSONObject { calls += "archive:${target.s()}:$unarchive"; return result }
        override fun findChat(chatKey: String): ChatUpdate? = null
        override fun readChat(target: Target, limit: Int) = JSONObject().put("ok", true)
    }

    private var screen = ScreenSnapshot(true, false)

    private val fake = Fake()
    private val limiter = RateLimiter(MemoryRateStore(), { 90 }, { 3 }, { now }, ZoneOffset.UTC)
    private val router = ApiRouter({ token }, fake, { busy }, limiter, { allow }, { screen })

    private fun post(path: String, body: String, a: String? = auth) = router.handle("POST", path, emptyMap(), a, body)

    private val self = """{"contact":"self","needle":"hi","text":"yo","emoji":"👍"}"""

    @Test fun everyActionRouteReachesBackend() {
        assertEquals(200, post("/reply_to_message", self).status)
        now += 100_000
        assertEquals(200, post("/react_to_message", self).status)
        now += 100_000
        assertEquals(200, post("/edit_outgoing", self).status)
        assertEquals(
            listOf("reply:Self:hi:yo:", "react:Self:hi:👍", "edit:Self:hi:yo"),
            fake.calls,
        )
    }

    @Test fun deleteAndArchiveParametersPassThrough() {
        assertEquals(200, post("/delete_outgoing", """{"contact":"self","needle":"hi","for_me_ok":true}""").status)
        now += 100_000
        assertEquals(200, post("/archive_chat", """{"contact":"self","unarchive":true}""").status)
        assertEquals(listOf("delete:Self:hi:false:true", "archive:Self:true"), fake.calls)
    }

    @Test fun authRequiredAndMethodChecked() {
        assertEquals(401, post("/reply_to_message", self, a = null).status)
        assertEquals(405, router.handle("GET", "/forward_message", emptyMap(), auth, null).status)
        assertEquals(404, post("/nope", "{}").status)
        assertTrue(fake.calls.isEmpty())
    }

    @Test fun validation() {
        assertEquals(400, post("/reply_to_message", """{"contact":"self","needle":"","text":"x"}""").status)
        assertEquals(400, post("/reply_to_message", """{"contact":"self","needle":"a","text":" "}""").status)
        assertEquals(400, post("/react_to_message", """{"contact":"self","needle":"a"}""").status)
        assertEquals(400, post("/edit_outgoing", """{"needle":"a","text":"b"}""").status)
        assertEquals(400, post("/forward_message", """{"from_contact":"self","needle":"a"}""").status)
        assertEquals("emoji_not_supported", post("/react_to_message", """{"contact":"self","needle":"a","emoji":"🎉"}""").body.getString("error"))
        assertEquals(400, post("/archive_chat", "not json").status)
        assertEquals(400, post("/archive_chat", """{"contact":"Some Name"}""").status)
        assertTrue(fake.calls.isEmpty())
    }

    @Test fun allowlistBlocksOtherContacts() {
        allow = listOf("201277903148")
        assertEquals(403, post("/reply_to_message", """{"contact":"201000000000","needle":"a","text":"b"}""").status)
        assertEquals(403, post("/archive_chat", """{"contact":"201000000000"}""").status)
        assertTrue(fake.calls.isEmpty())
        assertEquals(200, post("/archive_chat", """{"contact":"201277903148"}""").status)
    }

    @Test fun forwardDestinationMustBeExplicitlyAllowed() {
        val body = """{"from_contact":"self","needle":"a","to_contact":"201000000000"}"""
        assertEquals(403, post("/forward_message", body).status) // empty allowlist is not "anyone" for forwards
        allow = listOf("201000000001")
        assertEquals(403, post("/forward_message", body).status)
        allow = listOf("201000000000")
        assertEquals(200, post("/forward_message", body).status)
        now += 100_000
        assertEquals(200, post("/forward_message", """{"from_contact":"self","needle":"a","to_contact":"self"}""").status)
        assertEquals(listOf("forward:Self:a:201000000000", "forward:Self:a:Self"), fake.calls)
    }

    @Test fun forwardSourceMustBeAllowedToo() {
        allow = listOf("201000000000")
        val body = """{"from_contact":"201999999999","needle":"a","to_contact":"201000000000"}"""
        assertEquals(403, post("/forward_message", body).status)
    }

    @Test fun lockedScreenBlocksActionsBeforeTheBackend() {
        screen = ScreenSnapshot(true, true)
        val r = post("/react_to_message", self)
        assertEquals(409, r.status)
        assertEquals("screen_locked", r.body.getString("error"))
        assertTrue(fake.calls.isEmpty())
    }

    @Test fun backgroundStartBlockedDoesNotConsumeTheBudget() {
        fake.result = JSONObject().put("ok", false).put("error", "background_start_blocked")
        val r = post("/archive_chat", """{"contact":"self"}""")
        assertEquals(409, r.status)
        fake.result = JSONObject().put("ok", true).put("action_pressed", true)
        assertEquals(200, post("/archive_chat", """{"contact":"self"}""").status)
    }

    @Test fun callGuardBlocksActions() {
        busy = "call_state=2"
        val r = post("/react_to_message", self)
        assertEquals(409, r.status)
        assertEquals("LIVE_CALL", r.body.getString("error"))
        assertTrue(fake.calls.isEmpty())
    }

    @Test fun pressedActionsCountAgainstRateLimit() {
        assertEquals(200, post("/archive_chat", """{"contact":"self"}""").status)
        val r = post("/react_to_message", self)
        assertEquals(429, r.status)
        assertEquals(1, fake.calls.size)
        now += 91_000
        assertEquals(200, post("/react_to_message", self).status)
    }

    @Test fun failedActionDoesNotConsumeBudgetAndReturns502() {
        fake.result = JSONObject().put("ok", false).put("error", "message_not_found")
        val r = post("/edit_outgoing", self)
        assertEquals(502, r.status)
        assertEquals("message_not_found", r.body.getString("error"))
        assertEquals(502, post("/edit_outgoing", self).status) // not rate limited: nothing was pressed
    }

    @Test fun backendWithoutActionsReturns501() {
        val plain = object : Backend {
            override fun health() = JSONObject()
            override fun sendText(target: Target, text: String) = JSONObject()
            override fun sendPdf(target: Target, fileName: String, bytes: ByteArray) = JSONObject()
            override fun listChats(launch: Boolean) = JSONObject()
            override fun notifications() = JSONObject()
            override fun reply(chatKey: String, text: String) = JSONObject()
            override fun replyWho(chatKey: String): String? = null
            override fun findChat(chatKey: String): ChatUpdate? = null
            override fun readChat(target: Target, limit: Int) = JSONObject()
        }
        val r = ApiRouter({ token }, plain, { null }, limiter, { allow }).handle("POST", "/archive_chat", emptyMap(), auth, """{"contact":"self"}""")
        assertEquals(501, r.status)
    }
}
