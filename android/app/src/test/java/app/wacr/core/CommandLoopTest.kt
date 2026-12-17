package app.wacr.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class CommandLoopTest {
    private val token = "0123456789abcdef0123456789abcdef"

    private open class Fake : Backend {
        val calls = mutableListOf<String>()
        /** When set, sendText echoes the text so two sends are distinguishable in the posted body. */
        var echoText = false
        override fun health() = JSONObject().put("ok", true)
        open override fun sendText(target: Target, text: String): JSONObject {
            calls += "text:$target:$text"
            val result = JSONObject().put("ok", true).put("send_pressed", true).put("delivered_tick", true)
            if (echoText) result.put("text", text)
            return result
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
        override fun reply(chatKey: String, text: String): JSONObject {
            calls += "reply:$chatKey"
            return JSONObject().put("ok", true).put("send_pressed", true)
        }
        override fun replyWho(chatKey: String): String? = "15550001111"
        override fun findChat(chatKey: String): ChatUpdate? = null
        var readResult: JSONObject = JSONObject().put("ok", true).put("messages", JSONArray())
        override fun readChat(target: Target, limit: Int): JSONObject {
            calls += "read:$target:$limit"
            return JSONObject(readResult.toString())
        }
        var voiceResult: JSONObject = JSONObject()
            .put("ok", true)
            .put("contact", "15550001111")
            .put("transport", "android-app")
            .put("title", "Alice")
            .put("verified_by", "fresh_open")
            .put("time", "19:41")
            .put("duration", "0:12")
            .put("source", "share")
            .put("mime", "audio/ogg")
            .put("audio_base64", "AQIDBA==")
        override fun voiceNote(target: Target, index: Int, time: String?): JSONObject {
            calls += "voice:$target:$index:${time ?: ""}"
            return JSONObject(voiceResult.toString())
        }
    }

    private class ScriptTransport : CommandTransport {
        val calls = mutableListOf<Triple<String, String, String?>>()
        var onRequest: (String, String, String?) -> TransportResponse = { method, path, _ ->
            error("unexpected $method $path")
        }
        override fun request(
            method: String,
            pathAndQuery: String,
            body: String?,
            authHeader: String,
            connectTimeoutMs: Int,
            readTimeoutMs: Int,
        ): TransportResponse {
            calls += Triple(method, pathAndQuery, body)
            return onRequest(method, pathAndQuery, body)
        }
        override fun closeActive() {}
    }

    private fun router(
        backend: Backend,
        tokenProvider: () -> String = { token },
        now: () -> Long = { 5_000_000L },
        screen: ScreenProbe = ScreenProbe { ScreenSnapshot(true, false) },
    ): ApiRouter {
        val limiter = RateLimiter(MemoryRateStore(), { 90 }, { 30 }, now, ZoneOffset.UTC)
        return ApiRouter(tokenProvider, backend, { null }, limiter, { emptyList() }, screen)
    }

    private fun loop(
        backend: Backend,
        transport: CommandTransport,
        journal: CommandJournal = CommandJournal(MemoryJournalStore(), { 0L }),
        baseUrl: () -> String = { "http://127.0.0.1:8787" },
        tokenProvider: () -> String = { token },
        sleep: (Long) -> Unit = {},
        pollWaitS: Int = 0,
        onStatus: (String) -> Unit = {},
        now: () -> Long = { 5_000_000L },
        random: () -> Double = { 0.0 },
        screen: ScreenProbe = ScreenProbe { ScreenSnapshot(true, false) },
    ): CommandLoop {
        return CommandLoop(
            baseUrl,
            tokenProvider,
            router(backend, tokenProvider, now, screen),
            transport,
            journal,
            onStatus,
            sleep,
            random,
            pollWaitS,
        )
    }

    @Test fun staysQueuedUntilOutboundLoopRuns() {
        val dir = Files.createTempDirectory("wacr-relay").toFile()
        val err = StringBuilder()
        val proc = startRelay(dir, err)
        try {
            val port = proc.port
            val send = JSONObject()
                .put("v", 1)
                .put("id", "cmd-send-0001")
                .put("method", "POST")
                .put("path", "/send_to_contact")
                .put("query", JSONObject())
                .put("body", JSONObject().put("contact", "15550001111").put("text", "hello"))
            val read = JSONObject()
                .put("v", 1)
                .put("id", "cmd-read-0001")
                .put("method", "GET")
                .put("path", "/scrape_chat_list")
                .put("query", JSONObject())
                .put("body", JSONObject.NULL)
            val submitted = exchange(port, "POST", "/v1/commands", send.toString())
            assertEquals(err.toString(), 202, submitted.status)
            val readSubmit = exchange(port, "POST", "/v1/commands", read.toString())
            assertEquals(err.toString(), 202, readSubmit.status)
            assertEquals("queued", command(port, "cmd-send-0001").getString("state"))
            assertEquals("queued", command(port, "cmd-read-0001").getString("state"))

            val before = listenSockets()
            val fake = Fake()
            val base = "http://127.0.0.1:$port"
            val transport = HttpCommandTransport { base }
            val cmd = CommandLoop(
                { base },
                { token },
                router(fake),
                transport,
                CommandJournal(MemoryJournalStore(), { System.currentTimeMillis() }),
                {},
                { Thread.sleep(it) },
                { 0.0 },
                0,
            )
            var spins = 0
            while (spins < 6 && !bothDone(port)) {
                cmd.runOnce()
                spins++
            }
            assertTrue("send not done stderr=$err", command(port, "cmd-send-0001").getString("state") == "done")
            assertTrue("read not done stderr=$err", command(port, "cmd-read-0001").getString("state") == "done")
            assertEquals(listOf("text:Number(digits=15550001111):hello", "list:false"), fake.calls.toList())
            val sendBody = command(port, "cmd-send-0001").getJSONObject("body")
            assertEquals(setOf("ok", "send_pressed", "delivered_tick"), keysOf(sendBody))
            assertTrue(sendBody.getBoolean("ok"))
            assertTrue(sendBody.getBoolean("send_pressed"))
            assertTrue(sendBody.getBoolean("delivered_tick"))
            val readBody = command(port, "cmd-read-0001").getJSONObject("body")
            assertEquals(setOf("ok", "chats"), keysOf(readBody))
            assertTrue(readBody.getBoolean("ok"))
            assertEquals(0, readBody.getJSONArray("chats").length())
            assertEquals(200, command(port, "cmd-send-0001").getInt("status"))
            assertEquals(200, command(port, "cmd-read-0001").getInt("status"))

            val again = exchange(port, "POST", "/v1/commands", send.toString())
            assertEquals(200, again.status)
            assertTrue(JSONObject(again.body).getBoolean("duplicate"))
            cmd.runOnce()
            assertEquals(1, fake.calls.count { it.startsWith("text:") })
            assertEquals(listOf("text:Number(digits=15550001111):hello", "list:false"), fake.calls.toList())

            val after = listenSockets()
            assertTrue("gained LISTEN sockets: ${after - before}", (after - before).isEmpty())
        } finally {
            proc.stop()
            dir.deleteRecursively()
        }
    }

    @Test fun redeliveryReplaysResultWithoutSecondSend() {
        val fake = Fake()
        val transport = ScriptTransport()
        val posts = mutableListOf<String>()
        val command = """{"v":1,"command":{"v":1,"id":"cmd-send-0001","method":"POST","path":"/send_to_contact","query":{},"body":{"contact":"15550001111","text":"hello"},"lease_s":240,"attempt":1}}"""
        transport.onRequest = { method, _, body ->
            if (method == "GET") {
                TransportResponse(200, command)
            } else {
                posts += body ?: ""
                TransportResponse(200, """{"v":1,"id":"cmd-send-0001","state":"done","duplicate":false,"status":200,"body":{"ok":true}}""")
            }
        }
        val cmd = loop(fake, transport)
        cmd.runOnce()
        cmd.runOnce()
        assertEquals(listOf("text:Number(digits=15550001111):hello"), fake.calls.toList())
        assertEquals(2, posts.size)
        val first = JSONObject(posts[0])
        val second = JSONObject(posts[1])
        assertEquals(200, first.getInt("status"))
        assertEquals(200, second.getInt("status"))
        assertEquals(first.getJSONObject("body").toString(), second.getJSONObject("body").toString())
        assertTrue(second.getJSONObject("body").getBoolean("send_pressed"))
    }

    @Test fun differentSpecSameIdRunsAgain() {
        val fake = Fake().also { it.echoText = true }
        val transport = ScriptTransport()
        val posts = mutableListOf<String>()
        val hello = """{"v":1,"command":{"v":1,"id":"cmd-send-0001","method":"POST","path":"/send_to_contact","query":{},"body":{"contact":"15550001111","text":"hello"},"lease_s":240,"attempt":1}}"""
        val again = """{"v":1,"command":{"v":1,"id":"cmd-send-0001","method":"POST","path":"/send_to_contact","query":{},"body":{"contact":"15550001111","text":"again"},"lease_s":240,"attempt":1}}"""
        var polls = 0
        transport.onRequest = { method, _, body ->
            if (method == "GET") {
                val payload = if (polls == 0) hello else again
                polls += 1
                TransportResponse(200, payload)
            } else {
                posts += body ?: ""
                TransportResponse(200, """{"v":1,"id":"cmd-send-0001","state":"done","duplicate":false,"status":200,"body":{"ok":true}}""")
            }
        }
        var now = 5_000_000L
        val cmd = loop(fake, transport, now = { now })
        cmd.runOnce()
        now += 120_000L
        cmd.runOnce()
        assertEquals(
            listOf(
                "text:Number(digits=15550001111):hello",
                "text:Number(digits=15550001111):again",
            ),
            fake.calls.toList(),
        )
        assertEquals(2, posts.size)
        assertEquals(200, JSONObject(posts[1]).getInt("status"))
        assertEquals("again", JSONObject(posts[1]).getJSONObject("body").getString("text"))
        cmd.runOnce()
        assertEquals(
            listOf(
                "text:Number(digits=15550001111):hello",
                "text:Number(digits=15550001111):again",
            ),
            fake.calls.toList(),
        )
        assertEquals("again", JSONObject(posts[2]).getJSONObject("body").getString("text"))
    }

    @Test fun restartFromJournalFilePostsExecutionLost() {
        val dir = Files.createTempDirectory("wacr-journal").toFile()
        try {
            val file = File(dir, "command-journal.json")
            val id = "cmd-send-0001"
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val blockedFirst = AtomicBoolean(false)
            val fake = object : Fake() {
                override fun sendText(target: Target, text: String): JSONObject {
                    // Count a call only once phase=started for this id is already on disk.
                    if (!journalHas(file, id) { it.getString("phase") == "started" }) {
                        throw IllegalStateException("disk has no started row when send begins")
                    }
                    calls += "text:$target:$text"
                    if (blockedFirst.compareAndSet(false, true)) {
                        entered.countDown()
                        release.await()
                    }
                    return JSONObject().put("ok", true).put("send_pressed", true).put("delivered_tick", true)
                }
            }
            val firstTransport = ScriptTransport()
            firstTransport.onRequest = { method, _, _ ->
                if (method == "GET") {
                    TransportResponse(200, polledCommand(id))
                } else {
                    TransportResponse(200, """{"v":1,"state":"done","duplicate":false}""")
                }
            }
            val first = loop(fake, firstTransport, CommandJournal(FileJournalStore(file), { 1L }))
            val crash = AtomicReference<Throwable?>()
            val worker = Thread {
                try {
                    first.runOnce()
                } catch (t: Throwable) {
                    crash.set(t)
                }
            }
            worker.isDaemon = true
            worker.name = "wacr-restart"
            worker.start()
            try {
                var sawStart = false
                val deadline = System.currentTimeMillis() + 2_000
                while (System.currentTimeMillis() < deadline) {
                    if (entered.await(20, TimeUnit.MILLISECONDS)) {
                        sawStart = true
                        break
                    }
                    if (!worker.isAlive) break
                }
                assertTrue(
                    "disk has no started row when send begins: ${journalText(file)} crash=${crash.get()}",
                    sawStart,
                )
                assertTrue(journalHas(file, id) { it.getString("phase") == "started" })
                assertEquals(1, fake.calls.size)

                val posts = mutableListOf<String>()
                val secondTransport = ScriptTransport()
                secondTransport.onRequest = { method, _, body ->
                    if (method == "GET") {
                        TransportResponse(200, polledCommand(id))
                    } else {
                        posts += body ?: ""
                        TransportResponse(200, """{"v":1,"state":"done","duplicate":false}""")
                    }
                }
                val second = loop(fake, secondTransport, CommandJournal(FileJournalStore(file), { 2L }))
                second.runOnce()
                assertEquals(1, fake.calls.size)
                val posted = JSONObject(posts.single())
                assertEquals(409, posted.getInt("status"))
                assertEquals("execution_lost", posted.getJSONObject("body").getString("error"))
                assertFalse(posted.getJSONObject("body").getBoolean("ok"))
            } finally {
                release.countDown()
                worker.join(5_000)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun failedResultIsRetriedBeforeNextPoll() {
        val dir = Files.createTempDirectory("wacr-journal").toFile()
        try {
            val file = File(dir, "journal.json")
            val id = "cmd-send-0001"
            val transport = ScriptTransport()
            val posts = mutableListOf<String>()
            var polls = 0
            transport.onRequest = { method, _, body ->
                if (method == "GET") {
                    polls += 1
                    if (polls == 1) {
                        TransportResponse(200, polledCommand(id))
                    } else {
                        TransportResponse(200, """{"v":1,"command":null}""")
                    }
                } else {
                    posts += body ?: ""
                    TransportResponse(500, """{"v":1,"ok":false}""")
                }
            }
            val cmd = loop(Fake(), transport, CommandJournal(FileJournalStore(file), { 10L }))
            cmd.runOnce()
            assertEquals(1, posts.size)
            assertFalse(journalAcked(file, id))
            val mark = transport.calls.size
            cmd.runOnce()
            val followed = transport.calls.drop(mark)
            assertEquals("POST", followed.first().first)
            assertTrue(followed.first().second.contains("/$id/result"))
            val pollAt = followed.indexOfFirst { it.first == "GET" }
            assertTrue("result POST did not precede the next poll: $followed", pollAt > 0)
            assertEquals(2, posts.size)
            val first = JSONObject(posts[0])
            val retry = JSONObject(posts[1])
            assertEquals(first.getInt("status"), retry.getInt("status"))
            assertEquals(first.getJSONObject("body").toString(), retry.getJSONObject("body").toString())
            assertFalse(journalAcked(file, id))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun result404AndConflictAreAckedOnce() {
        runResultAckCase(404, """{"v":1,"ok":false,"error":"not_found"}""", expectAck = true)
        runResultAckCase(409, """{"v":1,"ok":false,"error":"result_conflict"}""", expectAck = true)
        runResultAckCase(409, """{"v":1,"ok":false,"error":"nope"}""", expectAck = false)
    }

    @Test fun backoffStaysWithinCap() {
        val transport = ScriptTransport()
        transport.onRequest = { _, _, _ -> TransportResponse(500, """{"ok":false}""") }
        val sleeps = mutableListOf<Long>()
        lateinit var running: CommandLoop
        running = loop(
            Fake(),
            transport,
            sleep = { ms ->
                sleeps += ms
                if (sleeps.size >= 8) running.requestStop()
            },
            random = { 0.999999999 },
        )
        running.run()
        assertEquals(8, sleeps.size)
        for (ms in sleeps) {
            assertTrue("sleep $ms exceeds 36000; recorded=$sleeps", ms <= 36_000L)
        }
        assertTrue(
            "capped band not reached: $sleeps",
            sleeps.drop(5).isNotEmpty() && sleeps.drop(5).all { it >= 24_000L },
        )
    }

    @Test fun shortTokenDoesNotCallBackend() {
        val fake = Fake()
        val transport = ScriptTransport()
        val posts = mutableListOf<String>()
        transport.onRequest = { method, _, body ->
            if (method == "GET") {
                TransportResponse(200, """{"v":1,"command":{"v":1,"id":"cmd-send-0001","method":"POST","path":"/send_to_contact","query":{},"body":{"contact":"15550001111","text":"hello"},"lease_s":240,"attempt":1}}""")
            } else {
                posts += body ?: ""
                TransportResponse(200, """{"v":1,"state":"done","duplicate":false}""")
            }
        }
        loop(fake, transport, tokenProvider = { "short" }).runOnce()
        assertTrue(fake.calls.isEmpty())
        assertEquals(401, JSONObject(posts.single()).getInt("status"))
        assertEquals("unauthorized", JSONObject(posts.single()).getJSONObject("body").getString("error"))
    }

    @Test fun emptyRelayUrlMakesNoConnection() {
        for (url in listOf("", "   ")) {
            val fake = Fake()
            val transport = ScriptTransport()
            loop(fake, transport, baseUrl = { url }).runOnce()
            assertEquals(0, transport.calls.size)
            assertTrue(fake.calls.isEmpty())
        }
    }

    @Test fun relayPostsReadChatThroughTheRouter() {
        val fake = Fake()
        val transport = ScriptTransport()
        val posts = mutableListOf<String>()
        var screen = ScreenSnapshot(interactive = true, keyguardLocked = true)
        val locked = polled(
            "cmd-read-0001", "GET", "/read_chat", """{"contact":"15550001111"}""", "null",
        )
        val open = polled(
            "cmd-read-0002", "GET", "/read_chat", """{"contact":"15550001111","limit":"10"}""", "null",
        )
        var polls = 0
        transport.onRequest = { method, _, body ->
            if (method == "GET") {
                val payload = if (polls == 0) locked else open
                polls += 1
                TransportResponse(200, payload)
            } else {
                posts += body ?: ""
                TransportResponse(200, """{"v":1,"state":"done"}""")
            }
        }
        val cmd = loop(fake, transport, screen = { screen })
        cmd.runOnce()
        assertTrue(fake.calls.isEmpty())
        val refused = JSONObject(posts.single())
        assertEquals(409, refused.getInt("status"))
        val refusedBody = refused.getJSONObject("body")
        assertEquals(setOf("ok", "error"), keysOf(refusedBody))
        assertFalse(refusedBody.getBoolean("ok"))
        assertEquals("screen_locked", refusedBody.getString("error"))

        screen = ScreenSnapshot(true, false)
        cmd.runOnce()
        assertEquals(listOf("read:Number(digits=15550001111):10"), fake.calls.toList())
        val ok = JSONObject(posts[1])
        assertEquals(200, ok.getInt("status"))
        assertTrue(ok.getJSONObject("body").getBoolean("ok"))
        assertEquals(0, ok.getJSONObject("body").getJSONArray("messages").length())
    }

    @Test fun relayKeepsVoiceAudioAndRefusesAnOversizedBody() {
        val fake = Fake()
        val transport = ScriptTransport()
        val posts = mutableListOf<String>()
        val small = polled(
            "cmd-voice-0001", "GET", "/voice_note", """{"contact":"15550001111","index":"0"}""", "null",
        )
        val huge = polled(
            "cmd-voice-0002", "GET", "/voice_note", """{"contact":"15550001111"}""", "null",
        )
        var polls = 0
        transport.onRequest = { method, _, body ->
            if (method == "GET") {
                val payload = if (polls == 0) small else huge
                polls += 1
                TransportResponse(200, payload)
            } else {
                posts += body ?: ""
                TransportResponse(200, """{"v":1,"state":"done"}""")
            }
        }
        val cmd = loop(fake, transport)
        cmd.runOnce()
        assertEquals(listOf("voice:Number(digits=15550001111):0:"), fake.calls.toList())
        val posted = JSONObject(posts.single())
        assertEquals(200, posted.getInt("status"))
        val body = posted.getJSONObject("body")
        assertTrue(body.has("audio_base64"))
        assertEquals(fake.voiceResult.getString("audio_base64"), body.getString("audio_base64"))
        assertEquals("audio/ogg", body.getString("mime"))

        fake.voiceResult = JSONObject(fake.voiceResult.toString()).put("audio_base64", "A".repeat(2_100_000))
        cmd.runOnce()
        val big = JSONObject(posts[1])
        assertEquals(413, big.getInt("status"))
        val bigBody = big.getJSONObject("body")
        assertEquals(setOf("ok", "error"), keysOf(bigBody))
        assertFalse(bigBody.getBoolean("ok"))
        assertEquals("file_too_large", bigBody.getString("error"))
        assertFalse(bigBody.has("audio_base64"))
    }

    @Test fun relayedHealthIncludesScreenFlags() {
        val fake = Fake()
        val transport = ScriptTransport()
        val posts = mutableListOf<String>()
        transport.onRequest = { method, _, body ->
            if (method == "GET") {
                TransportResponse(200, polled("cmd-hlth-0001", "GET", "/health", "{}", "null"))
            } else {
                posts += body ?: ""
                TransportResponse(200, """{"v":1,"state":"done"}""")
            }
        }
        val cmd = loop(fake, transport, screen = { ScreenSnapshot(interactive = false, keyguardLocked = true) })
        cmd.runOnce()
        val posted = JSONObject(posts.single())
        assertEquals(200, posted.getInt("status"))
        val body = posted.getJSONObject("body")
        assertFalse(body.getBoolean("screen_interactive"))
        assertTrue(body.getBoolean("keyguard_locked"))
        assertTrue(fake.calls.isEmpty())
    }

    @Test fun relayUrlNormalize() {
        assertEquals("http://127.0.0.1:8787", RelayUrl.normalize("http://127.0.0.1:8787"))
        assertEquals("https://example.com/wacr", RelayUrl.normalize("https://example.com/wacr"))
        assertEquals("", RelayUrl.normalize("http://user:pass@host/"))
        assertEquals("", RelayUrl.normalize("https://host/path?token=abc"))
        assertEquals("", RelayUrl.normalize("ftp://host"))
    }

    private fun polledCommand(id: String, text: String = "hello"): String {
        return polled(id, "POST", "/send_to_contact", "{}", """{"contact":"15550001111","text":"$text"}""")
    }

    private fun polled(id: String, method: String, path: String, query: String, body: String): String {
        return """{"v":1,"command":{"v":1,"id":"$id","method":"$method","path":"$path","query":$query,"body":$body,"lease_s":240,"attempt":1}}"""
    }

    private fun runResultAckCase(status: Int, responseBody: String, expectAck: Boolean) {
        val dir = Files.createTempDirectory("wacr-ack").toFile()
        try {
            val file = File(dir, "journal.json")
            val id = "cmd-send-0001"
            val transport = ScriptTransport()
            val posts = mutableListOf<String>()
            var polls = 0
            transport.onRequest = { method, _, body ->
                if (method == "GET") {
                    polls += 1
                    if (polls == 1) {
                        TransportResponse(200, polledCommand(id))
                    } else {
                        TransportResponse(200, """{"v":1,"command":null}""")
                    }
                } else {
                    posts += body ?: ""
                    TransportResponse(status, responseBody)
                }
            }
            val cmd = loop(Fake(), transport, CommandJournal(FileJournalStore(file), { 4L }))
            cmd.runOnce()
            assertEquals("$status $responseBody", 1, posts.size)
            assertEquals("$status $responseBody acked", expectAck, journalAcked(file, id))
            cmd.runOnce()
            val again = if (expectAck) 1 else 2
            assertEquals("$status $responseBody posts", again, posts.size)
            assertEquals(expectAck, journalAcked(file, id))
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun journalText(file: File): String = if (file.isFile) file.readText() else ""

    private fun journalRows(file: File): JSONArray {
        val text = journalText(file)
        if (text.isBlank()) return JSONArray()
        return JSONArray(text)
    }

    private fun journalHas(file: File, id: String, pred: (JSONObject) -> Boolean): Boolean {
        val rows = try {
            journalRows(file)
        } catch (_: Exception) {
            return false
        }
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            if (row.optString("id") == id && pred(row)) return true
        }
        return false
    }

    private fun journalAcked(file: File, id: String): Boolean {
        val rows = journalRows(file)
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            if (row.getString("id") == id) return row.getBoolean("acked")
        }
        error("missing journal row $id in ${journalText(file)}")
    }

    private fun keysOf(obj: JSONObject): Set<String> {
        val out = linkedSetOf<String>()
        val keys = obj.keys()
        while (keys.hasNext()) out += keys.next()
        return out
    }

    private fun bothDone(port: Int): Boolean {
        return command(port, "cmd-send-0001").getString("state") == "done" &&
            command(port, "cmd-read-0001").getString("state") == "done"
    }

    private fun command(port: Int, id: String): JSONObject {
        val res = exchange(port, "GET", "/v1/commands/$id?wait=0", null)
        assertEquals(res.body, 200, res.status)
        return JSONObject(res.body)
    }

    private fun exchange(port: Int, method: String, path: String, json: String?): TransportResponse {
        var last: Exception? = null
        repeat(40) {
            try {
                return once(port, method, path, json)
            } catch (e: ConnectException) {
                last = e
                Thread.sleep(50)
            }
        }
        throw last ?: IllegalStateException("connect failed")
    }

    private fun once(port: Int, method: String, path: String, json: String?): TransportResponse {
        val conn = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = false
        conn.connectTimeout = 5_000
        conn.readTimeout = 5_000
        conn.requestMethod = method
        conn.setRequestProperty("Authorization", "Bearer $token")
        conn.setRequestProperty("Accept", "application/json")
        if (json != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
        }
        try {
            val status = conn.responseCode
            val stream = if (status >= 400) conn.errorStream else conn.inputStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            return TransportResponse(status, text)
        } finally {
            conn.disconnect()
        }
    }

    private fun listenSockets(): Set<String> {
        val found = linkedSetOf<String>()
        for (name in listOf("/proc/self/net/tcp", "/proc/self/net/tcp6")) {
            val file = File(name)
            if (!file.isFile) continue
            for (line in file.readLines().drop(1)) {
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size >= 10 && parts[3].equals("0A", ignoreCase = true)) {
                    found += "$name ${parts[1]} ${parts[9]}"
                }
            }
        }
        return found
    }

    private class RelayProc(val proc: Process, val port: Int) {
        fun stop() {
            proc.destroy()
            if (!proc.waitFor(5, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                proc.waitFor(5, TimeUnit.SECONDS)
            }
        }
    }

    private fun startRelay(dir: File, err: StringBuilder): RelayProc {
        val relay = relayPy()
        val pb = ProcessBuilder("python3", relay.absolutePath, "--port", "0", "--bind", "127.0.0.1")
        pb.directory(dir)
        pb.environment()["WACR_RELAY_TOKEN"] = token
        pb.environment()["WACR_RELAY_STATE"] = File(dir, "wacr-relay-state.json").absolutePath
        pb.environment().remove("WACR_RELAY_PORT")
        pb.environment().remove("WACR_RELAY_BIND")
        val proc = pb.start()
        Thread {
            proc.errorStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.forEach { line -> synchronized(err) { err.appendLine(line) } }
            }
        }.apply { isDaemon = true; start() }
        val line = AtomicReference<String?>()
        val reader = Thread { line.set(proc.inputStream.bufferedReader(Charsets.UTF_8).readLine()) }
        reader.start()
        reader.join(10_000)
        if (reader.isAlive) {
            proc.destroyForcibly()
            error("relay did not print a listening line; stderr=$err")
        }
        val text = line.get() ?: error("relay exited ${proc.exitValue()} stderr=$err")
        val match = Regex("""wacr-relay listening 127\.0\.0\.1:(\d+)""").find(text)
            ?: error("bad listening line '$text' stderr=$err")
        return RelayProc(proc, match.groupValues[1].toInt())
    }

    private fun relayPy(): File {
        val start = System.getProperty("user.dir") ?: error("user.dir is unset")
        var dir: File? = File(start).absoluteFile
        val seen = HashSet<String>()
        while (dir != null && seen.add(dir.absolutePath)) {
            val candidate = File(dir, "relay.py")
            if (candidate.isFile) return candidate
            dir = dir.parentFile
        }
        error("relay.py not found from $start")
    }
}
