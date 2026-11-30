package app.wacr.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ApiRouterTest {
    private val token = "0123456789abcdef0123456789abcdef"
    private val auth = "Bearer $token"
    private var now = 5_000_000L
    private var busy: String? = null
    private var allow: List<String> = emptyList()

    private class Fake : Backend {
        val calls = mutableListOf<String>()
        var pressed = true
        var ok = true
        override fun health() = JSONObject().put("ok", true)
        override fun sendText(target: Target, text: String): JSONObject {
            calls += "text:$target:$text"
            return JSONObject().put("ok", ok).put("send_pressed", pressed).put("delivered_tick", ok)
        }
        override fun sendPdf(target: Target, fileName: String, bytes: ByteArray): JSONObject {
            calls += "pdf:$fileName:${bytes.size}"
            return JSONObject().put("ok", true).put("send_pressed", true)
        }
        override fun listChats(launch: Boolean): JSONObject {
            calls += "list:$launch"
            return JSONObject().put("ok", true).put("chats", org.json.JSONArray())
        }
        override fun notifications() = JSONObject().put("ok", true)
        var replyWho: String? = "15550001111"
        override fun reply(chatKey: String, text: String): JSONObject {
            calls += "reply:$chatKey"
            return JSONObject().put("ok", true).put("send_pressed", true)
        }
        override fun replyWho(chatKey: String): String? = replyWho
        val chats = HashMap<String, ChatUpdate>()
        var readResult = JSONObject().put("ok", true).put("messages", org.json.JSONArray())
        override fun findChat(chatKey: String): ChatUpdate? = chats[chatKey]
        override fun readChat(target: Target, limit: Int): JSONObject {
            calls += "read:$target:$limit"
            return readResult
        }
    }

    private var screen = ScreenSnapshot(true, false)

    private val fake = Fake()
    private val limiter = RateLimiter(MemoryRateStore(), { 90 }, { 5 }, { now }, ZoneOffset.UTC)
    private val router = ApiRouter({ token }, fake, { busy }, limiter, { allow }, { screen })

    private fun call(method: String, path: String, body: String? = null, a: String? = auth, q: Map<String, String> = emptyMap()) =
        router.handle(method, path, q, a, body)

    @Test fun authRequired() {
        assertEquals(401, call("GET", "/health", a = null).status)
        assertEquals(401, call("GET", "/health", a = "Bearer wrong").status)
        assertEquals(401, call("GET", "/health", a = token).status)
        assertEquals(200, call("GET", "/health").status)
    }

    @Test fun shortTokenNeverAuthorizes() {
        val r = ApiRouter({ "" }, fake, { null }, limiter, { allow })
        assertEquals(401, r.handle("GET", "/health", emptyMap(), "Bearer ", null).status)
    }

    @Test fun routingErrors() {
        assertEquals(404, call("GET", "/nope").status)
        assertEquals(405, call("GET", "/send_to_contact").status)
        assertEquals(400, call("POST", "/send_to_contact", "not json").status)
        assertEquals("bad_json", call("POST", "/send_to_contact", "not json").body.getString("error"))
    }

    @Test fun sendTextHappyPathThenRateLimited() {
        val body = """{"contact":"+1 555 000 1111","text":"hello"}"""
        val r = call("POST", "/send_to_contact", body)
        assertEquals(200, r.status)
        assertEquals(listOf("text:Number(digits=15550001111):hello"), fake.calls)
        val r2 = call("POST", "/send_to_contact", body)
        assertEquals(429, r2.status)
        assertEquals("SEND_TOO_SOON", r2.body.getString("error"))
        assertEquals(1, fake.calls.size)
    }

    @Test fun notPressedDoesNotCountTowardLimit() {
        fake.pressed = false; fake.ok = false
        assertEquals(502, call("POST", "/send_to_contact", """{"contact":"15550001111","text":"x"}""").status)
        fake.pressed = true; fake.ok = true
        assertEquals(200, call("POST", "/send_to_contact", """{"contact":"15550001111","text":"x"}""").status)
    }

    @Test fun liveCallRefusesUiActions() {
        busy = "call_state=2"
        val r = call("POST", "/send_to_contact", """{"contact":"15550001111","text":"x"}""")
        assertEquals(409, r.status)
        assertEquals("LIVE_CALL", r.body.getString("error"))
        assertEquals(409, call("GET", "/scrape_chat_list", q = mapOf("launch" to "1")).status)
        assertEquals(200, call("GET", "/scrape_chat_list").status) // read of current screen only
        assertEquals(409, call("POST", "/reply", """{"chat_key":"k","text":"hi"}""").status)
        assertTrue(fake.calls.none { it.startsWith("text") || it.startsWith("reply") })
    }

    @Test fun titlesAndAllowlist() {
        val r = call("POST", "/send_to_contact", """{"contact":"Alice","text":"x"}""")
        assertEquals(400, r.status)
        assertEquals("title_not_supported", r.body.getString("error"))
        allow = listOf("15550001111")
        assertEquals(403, call("POST", "/send_to_contact", """{"contact":"15550009999","text":"x"}""").status)
        assertEquals(400, call("POST", "/send_to_contact", """{"contact":"15550001111","text":" "}""").status)
    }

    @Test fun pdfValidation() {
        val pdf = Base64.getEncoder().encodeToString("%PDF-1.4 test".toByteArray())
        val png = Base64.getEncoder().encodeToString("\u0089PNG....".toByteArray())
        assertEquals("not_implemented", call("POST", "/send_media_to_contact", """{"contact":"15550001111","file_name":"a.png","pdf_base64":"$pdf"}""").body.getString("error"))
        assertEquals("not_implemented", call("POST", "/send_media_to_contact", """{"contact":"15550001111","file_name":"a.pdf","caption":"c","pdf_base64":"$pdf"}""").body.getString("error"))
        assertEquals("not_a_pdf", call("POST", "/send_media_to_contact", """{"contact":"15550001111","file_name":"a.pdf","pdf_base64":"$png"}""").body.getString("error"))
        assertEquals("bad_base64", call("POST", "/send_media_to_contact", """{"contact":"15550001111","file_name":"a.pdf","pdf_base64":"!!!"}""").body.getString("error"))
        val ok = call("POST", "/send_media_to_contact", """{"contact":"15550001111","file":"/x/y/report.pdf","pdf_base64":"$pdf"}""")
        assertEquals(200, ok.status)
        assertEquals("pdf:report.pdf:13", fake.calls.last())
    }

    @Test fun replyIsRateLimitedToo() {
        assertEquals(200, call("POST", "/reply", """{"chat_key":"k","text":"hi"}""").status)
        assertEquals(429, call("POST", "/reply", """{"chat_key":"k","text":"hi"}""").status)
        assertEquals(400, call("POST", "/reply", """{"text":"hi"}""").status)
    }

    @Test fun backendExceptionIs500() {
        val r = ApiRouter({ token }, object : Backend by fake {
            override fun health(): JSONObject = throw IllegalStateException("boom")
        }, { null }, limiter, { allow })
        val res = r.handle("GET", "/health", emptyMap(), auth, null)
        assertEquals(500, res.status)
        assertFalse(res.body.getBoolean("ok"))
    }

    @Test fun replyHonoursAllowlist() {
        allow = listOf("15550001111")
        fake.replyWho = "15550009999"
        assertEquals(403, call("POST", "/reply", """{"chat_key":"k","text":"hi"}""").status)
        fake.replyWho = "Alice"
        assertEquals(403, call("POST", "/reply", """{"chat_key":"k","text":"hi"}""").status)
        fake.replyWho = "15550001111"
        assertEquals(200, call("POST", "/reply", """{"chat_key":"k","text":"hi"}""").status)
    }

    @Test fun overlappingSendsAreRefused() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blocking = object : Backend by fake {
            override fun sendText(target: Target, text: String): JSONObject {
                entered.countDown()
                release.await()
                return JSONObject().put("ok", true).put("send_pressed", true)
            }
            override fun replyWho(chatKey: String) = fake.replyWho
        }
        val r = ApiRouter({ token }, blocking, { busy }, limiter, { allow })
        val body = """{"contact":"15550001111","text":"x"}"""
        val first = Thread { r.handle("POST", "/send_to_contact", emptyMap(), auth, body) }
        first.start()
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val r2 = r.handle("POST", "/send_to_contact", emptyMap(), auth, body)
        assertEquals(429, r2.status)
        assertEquals("SEND_IN_PROGRESS", r2.body.getString("error"))
        release.countDown()
        first.join(5_000)
        assertFalse(first.isAlive)
    }

    @Test fun healthReportsScreen() {
        screen = ScreenSnapshot(interactive = false, keyguardLocked = true)
        val h = call("GET", "/health")
        assertEquals(200, h.status)
        assertFalse(h.body.getBoolean("screen_interactive"))
        assertTrue(h.body.getBoolean("keyguard_locked"))
    }

    @Test fun asleepOrLockedScreenRefusesUiActionsWithoutCallingBackend() {
        screen = ScreenSnapshot(interactive = false, keyguardLocked = true)
        val send = call("POST", "/send_to_contact", """{"contact":"15550001111","text":"x"}""")
        assertEquals(409, send.status)
        assertEquals("screen_off", send.body.getString("error"))
        assertEquals(409, call("GET", "/read_chat", q = mapOf("contact" to "15550001111")).status)
        assertEquals(409, call("GET", "/scrape_chat_list", q = mapOf("launch" to "1")).status)
        assertTrue(fake.calls.isEmpty())
        assertEquals(200, call("GET", "/scrape_chat_list").status)
        assertEquals(listOf("list:false"), fake.calls)
        screen = ScreenSnapshot(interactive = true, keyguardLocked = true)
        val locked = call("POST", "/send_to_contact", """{"contact":"15550001111","text":"x"}""")
        assertEquals(409, locked.status)
        assertEquals("screen_locked", locked.body.getString("error"))
        assertEquals(listOf("list:false"), fake.calls)
    }

    @Test fun readChatDoesNotConsumeTheSendBudget() {
        val q = mapOf("contact" to "+1 555 000 1111", "limit" to "10")
        assertEquals(200, call("GET", "/read_chat", q = q).status)
        assertEquals("read:Number(digits=15550001111):10", fake.calls.last())
        assertEquals(200, call("POST", "/send_to_contact", """{"contact":"15550001111","text":"x"}""").status)
        assertEquals(200, call("GET", "/read_chat", q = mapOf("contact" to "15550001111")).status)
        assertEquals(429, call("POST", "/send_to_contact", """{"contact":"15550001111","text":"y"}""").status)
        assertEquals(3, fake.calls.size)
    }

    @Test fun readChatRespectsCallGuard() {
        busy = "audio_mode=3"
        val r = call("GET", "/read_chat", q = mapOf("contact" to "15550001111"))
        assertEquals(409, r.status)
        assertEquals("LIVE_CALL", r.body.getString("error"))
        assertTrue(fake.calls.isEmpty())
    }

    @Test fun readChatByContactOrChatKey() {
        assertEquals("missing_contact", call("GET", "/read_chat").body.getString("error"))
        assertEquals("bad_limit", call("GET", "/read_chat", q = mapOf("contact" to "15550001111", "limit" to "0")).body.getString("error"))
        assertEquals("bad_limit", call("GET", "/read_chat", q = mapOf("contact" to "15550001111", "limit" to "nope")).body.getString("error"))
        assertEquals(405, call("POST", "/read_chat", """{"contact":"15550001111"}""").status)
        assertEquals(404, call("GET", "/read_chat", q = mapOf("chat_key" to "missing")).status)
        fake.chats["g"] = ChatUpdate("com.whatsapp", "g", "Family", true, 1, "hi", 1L, emptyList(), jid = "120363@g.us")
        assertEquals("number_unknown", call("GET", "/read_chat", q = mapOf("chat_key" to "g")).body.getString("error"))
        fake.chats["k"] = ChatUpdate(
            "com.whatsapp", "k", "Alice", false, 1, "hi", 1L, emptyList(),
            number = "15550001111", jid = "15550001111@s.whatsapp.net",
        )
        assertEquals(200, call("GET", "/read_chat", q = mapOf("chat_key" to "k")).status)
        assertEquals("read:Number(digits=15550001111):30", fake.calls.last())
        assertTrue(fake.calls.none { it.startsWith("text") || it.startsWith("reply") })
    }

    @Test fun backgroundStartBlockedIs409AndDoesNotCount() {
        fake.readResult = JSONObject().put("ok", false).put("error", "background_start_blocked")
            .put("detail", ScreenGate.BACKGROUND_HINT)
        val r = call("GET", "/read_chat", q = mapOf("contact" to "15550001111"))
        assertEquals(409, r.status)
        assertTrue(r.body.getString("detail").contains("Display pop-up windows while running in the background"))
        assertEquals(200, call("POST", "/send_to_contact", """{"contact":"15550001111","text":"x"}""").status)
    }

    @Test fun readHoldsTheSameLockAsSend() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blocking = object : Backend by fake {
            override fun readChat(target: Target, limit: Int): JSONObject {
                entered.countDown()
                release.await()
                return JSONObject().put("ok", true)
            }
        }
        val r = ApiRouter({ token }, blocking, { busy }, limiter, { allow }, { screen })
        val first = Thread { r.handle("GET", "/read_chat", mapOf("contact" to "15550001111"), auth, null) }
        first.start()
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val r2 = r.handle("POST", "/send_to_contact", emptyMap(), auth, """{"contact":"15550001111","text":"x"}""")
        assertEquals(429, r2.status)
        assertEquals("SEND_IN_PROGRESS", r2.body.getString("error"))
        release.countDown()
        first.join(5_000)
        assertFalse(first.isAlive)
    }
}
