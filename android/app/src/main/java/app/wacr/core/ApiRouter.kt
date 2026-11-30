package app.wacr.core

import org.json.JSONException
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/** What the phone side can do. The Android implementation drives WhatsApp; tests use a fake. */
interface Backend {
    fun health(): JSONObject
    /** Must include "send_pressed": true once the Send button was tapped (counts toward the rate limit). */
    fun sendText(target: Target, text: String): JSONObject
    fun sendPdf(target: Target, fileName: String, bytes: ByteArray): JSONObject
    fun listChats(launch: Boolean): JSONObject
    fun notifications(): JSONObject
    /** Quick reply through the notification's RemoteInput. "send_pressed" as above. */
    fun reply(chatKey: String, text: String): JSONObject
    /** Display name or number for a live reply target, or null if that chat_key is gone. */
    fun replyWho(chatKey: String): String?
    /** The notification chat for [chatKey], or null when that key is not in the recent list. */
    fun findChat(chatKey: String): ChatUpdate?
    /**
     * Open [target] read-only and return up to [limit] messages, oldest first.
     * Must not type and must not tap Send. Does not set send_pressed.
     */
    fun readChat(target: Target, limit: Int): JSONObject

    /**
     * Open [target] read-only and return one voice note. [index] 0 is the newest on screen.
     * [time] limits the choice to bubbles showing that clock time. Put the bytes in `audio_base64`
     * and the type in `mime`. Must not type, send, or forward. Does not set send_pressed.
     */
    fun voiceNote(target: Target, index: Int, time: String?): JSONObject =
        JSONObject().put("ok", false).put("error", "not_implemented")
}

/** Returns null when no call is active, else a short reason (e.g. "call_state=2", "audio_mode=3"). */
fun interface CallGuard {
    fun busyReason(): String?
}

data class ApiResponse(
    val status: Int,
    val body: JSONObject,
    val bytes: ByteArray? = null,
    val contentType: String? = null,
    val headers: Map<String, String> = emptyMap(),
)

/**
 * Pure HTTP routing for the local API: auth, validation, call guard and rate limit, then the backend.
 * Endpoints mirror the wacr/wacdp CLI names and JSON output.
 */
class ApiRouter(
    private val token: () -> String,
    private val backend: Backend,
    private val guard: CallGuard,
    private val limiter: RateLimiter,
    private val allowlist: () -> Collection<String>,
    private val screen: ScreenProbe = ScreenProbe { ScreenSnapshot(true, false) },
    // Tests omit this. It returns at once, so a locked screen still fails without sleeping.
    private val unlock: UnlockWaiter = UnlockWaiter { _, _ -> UnlockWait(false, 0) },
    private val maxPdfBytes: Int = 16 * 1024 * 1024,
    private val maxAudioBytes: Int = 8 * 1024 * 1024,
    private val actions: ActionBackend? = backend as? ActionBackend,
) {
    private val sending = AtomicBoolean(false)

    fun handle(method: String, path: String, query: Map<String, String>, authHeader: String?, body: String?): ApiResponse {
        val p = path.trimEnd('/').ifEmpty { "/" }
        if (!authorized(authHeader)) return err(401, "unauthorized")
        return try {
            when {
                p == "/health" && method == "GET" -> ApiResponse(200, withScreen(backend.health()))
                p == "/notifications" && method == "GET" -> ApiResponse(200, backend.notifications())
                p == "/scrape_chat_list" && method == "GET" -> chatList(query)
                p == "/read_chat" && method == "GET" -> readChat(query)
                p == "/voice_note" && method == "GET" -> voiceNote(query)
                p == "/send_to_contact" && method == "POST" -> sendText(query, json(body))
                p == "/send_media_to_contact" && method == "POST" -> sendPdf(query, json(body))
                p == "/reply" && method == "POST" -> reply(json(body))
                p == "/reply_to_message" && method == "POST" -> replyToMessage(query, json(body))
                p == "/react_to_message" && method == "POST" -> reactToMessage(query, json(body))
                p == "/edit_outgoing" && method == "POST" -> editOutgoing(query, json(body))
                p == "/delete_outgoing" && method == "POST" -> deleteOutgoing(query, json(body))
                p == "/forward_message" && method == "POST" -> forwardMessage(query, json(body))
                p == "/archive_chat" && method == "POST" -> archiveChat(query, json(body))
                p in ROUTES -> err(405, "method_not_allowed")
                else -> err(404, "not_found")
            }
        } catch (e: BadRequest) {
            err(400, e.message ?: "bad_request")
        } catch (e: TargetError) {
            ApiResponse(400, JSONObject().put("ok", false).put("error", e.error).put("detail", e.detail))
        } catch (e: Exception) {
            err(500, "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun authorized(h: String?): Boolean {
        val t = token()
        if (t.length < 16 || h == null || !h.startsWith("Bearer ")) return false
        val given = h.removePrefix("Bearer ").trim().toByteArray(StandardCharsets.UTF_8)
        return MessageDigest.isEqual(given, t.toByteArray(StandardCharsets.UTF_8))
    }

    private fun chatList(q: Map<String, String>): ApiResponse {
        val launch = q["launch"]?.lowercase() in setOf("1", "true", "yes")
        if (launch) {
            guard.busyReason()?.let { return busy(it) }
            screenBlock()?.let { return it }
        }
        val r = backend.listChats(launch)
        return ApiResponse(httpStatus(r), r)
    }

    private fun readChat(q: Map<String, String>): ApiResponse {
        val limit = when (val raw = q["limit"]) {
            null, "" -> 30
            else -> {
                val n = raw.toIntOrNull() ?: throw BadRequest("bad_limit")
                if (n !in 1..100) throw BadRequest("bad_limit")
                n
            }
        }
        val resolved = resolveContact(q)
        if (resolved is Resolved.Err) return resolved.response
        val ok = resolved as Resolved.Ok
        return uiCall(q, "read ${ok.label}", rateLimit = false, allow = { null }) {
            backend.readChat(ok.target, limit)
        }
    }

    private fun voiceNote(q: Map<String, String>): ApiResponse {
        val index = when (val raw = q["index"]) {
            null, "" -> 0
            else -> {
                val n = raw.toIntOrNull() ?: throw BadRequest("bad_index")
                if (n !in 0..30) throw BadRequest("bad_index")
                n
            }
        }
        val time = q["time"]?.trim()?.ifEmpty { null }
        if (time != null && time.length > 32) throw BadRequest("bad_time")
        val resolved = resolveContact(q)
        if (resolved is Resolved.Err) return resolved.response
        val ok = resolved as Resolved.Ok
        return uiCall(q, "fetch a voice note from ${ok.label}", rateLimit = false, allow = { null }) {
            backend.voiceNote(ok.target, index, time)
        }
    }

    private sealed class Resolved {
        class Ok(val target: Target, val label: String) : Resolved()
        class Err(val response: ApiResponse) : Resolved()
    }

    private fun resolveContact(q: Map<String, String>): Resolved {
        val contact = q["contact"]?.trim().orEmpty()
        val key = q["chat_key"]?.trim().orEmpty()
        if (contact.isNotEmpty()) {
            val t = Targets.parse(contact)
            return Resolved.Ok(t, who(t))
        }
        if (key.isEmpty()) throw BadRequest("missing_contact")
        val chat = backend.findChat(key) ?: return Resolved.Err(err(404, "unknown_chat_key"))
        val digits = chat.number?.takeIf { it.isNotBlank() } ?: return Resolved.Err(err(400, "number_unknown"))
        return Resolved.Ok(Target.Number(digits), digits)
    }

    private fun who(t: Target) = when (t) {
        is Target.Number -> t.digits
        Target.Self -> "self"
    }

    private fun withScreen(h: JSONObject): JSONObject {
        val s = screen.read()
        return h.put("screen_interactive", s.interactive).put("keyguard_locked", s.keyguardLocked)
    }

    /** Launching a scrape still fails immediately. UI actions wait; see [uiCall]. */
    private fun screenBlock(): ApiResponse? {
        val reason = ScreenGate.blockReason(screen.read()) ?: return null
        return ApiResponse(409, JSONObject().put("ok", false).put("error", reason))
    }

    /**
     * One UI action. A locked or asleep phone posts a prompt and waits (up to wait_unlock seconds,
     * default 60) instead of failing, then runs [run]. Time spent waiting is not a send.
     * [background_start_blocked] waits only while the screen is still off or locked.
     */
    private fun uiCall(
        q: Map<String, String>,
        phrase: String,
        rateLimit: Boolean,
        allow: () -> ApiResponse?,
        run: () -> JSONObject,
    ): ApiResponse {
        val budget = waitBudget(q)
        return withSendLock {
            allow()?.let { return@withSendLock it }
            guard.busyReason()?.let { return@withSendLock busy(it) }
            var waited = 0
            var spins = 0
            while (true) {
                val blocked = ScreenGate.blockReason(screen.read())
                if (blocked != null) {
                    val before = waited
                    val pause = pauseFor(phrase, budget, waited)
                    waited = pause.waited
                    spins = if (pause.waited == before) spins + 1 else 0
                    if (!pause.ok || spins > 4) return@withSendLock locked(blocked, waited, budget)
                    continue
                }
                guard.busyReason()?.let { return@withSendLock busy(it) }
                if (rateLimit) {
                    when (val d = limiter.check()) {
                        is RateDecision.Denied -> return@withSendLock ApiResponse(
                            429,
                            JSONObject().put("ok", false).put("error", d.error).put("retry_after_s", d.retryAfterS),
                        )
                        RateDecision.Ok -> {}
                    }
                }
                val r = run()
                if (r.optBoolean("send_pressed") || r.optBoolean("action_pressed")) {
                    return@withSendLock liftAudio(finish(r))
                }
                val err = r.optString("error")
                if (r.optBoolean("ok") || err !in PRECONDITION) return@withSendLock liftAudio(finish(r))
                val still = ScreenGate.blockReason(screen.read())
                if (still == null) return@withSendLock liftAudio(finish(r))
                val before = waited
                val pause = pauseFor(phrase, budget, waited)
                waited = pause.waited
                spins = if (pause.waited == before) spins + 1 else 0
                if (!pause.ok || spins > 4) return@withSendLock locked(still, waited, budget, r)
            }
            error("unreachable")
        }
    }

    private data class Pause(val ok: Boolean, val waited: Int)

    private fun pauseFor(phrase: String, budget: Int, waited: Int): Pause {
        val left = budget - waited
        if (left <= 0) return Pause(false, waited)
        val w = unlock.await(phrase, left)
        val total = (waited + w.waitedS.coerceAtLeast(0)).coerceAtMost(budget)
        val ok = w.unlocked && ScreenGate.blockReason(screen.read()) == null
        return Pause(ok, total)
    }

    private fun waitBudget(q: Map<String, String>): Int {
        val raw = q["wait_unlock"]
        if (raw.isNullOrBlank()) return 60
        val n = raw.toIntOrNull() ?: throw BadRequest("bad_wait_unlock")
        if (n !in 0..120) throw BadRequest("bad_wait_unlock")
        return n
    }

    private fun locked(error: String, waited: Int, budget: Int, prior: JSONObject? = null): ApiResponse {
        val body = JSONObject().put("ok", false).put("error", error)
        val detail = prior?.optString("detail").orEmpty()
        if (detail.isNotEmpty()) body.put("detail", detail)
        if (budget > 0) body.put("waited_s", waited.coerceAtLeast(0))
        return ApiResponse(409, body)
    }

    private fun allowTarget(t: Target, strict: Boolean = false): ApiResponse? {
        val ok = if (strict) Targets.allowedStrict(t, allowlist()) else Targets.allowed(t, allowlist())
        return if (ok) null else err(403, "target_not_allowed")
    }

    private fun withSendLock(block: () -> ApiResponse): ApiResponse {
        if (!sending.compareAndSet(false, true)) {
            return ApiResponse(
                429,
                JSONObject().put("ok", false).put("error", "SEND_IN_PROGRESS").put("retry_after_s", 5),
            )
        }
        try {
            return block()
        } finally {
            sending.set(false)
        }
    }

    private fun sendText(q: Map<String, String>, b: JSONObject): ApiResponse {
        val target = Targets.parse(b.optString("contact"))
        val text = b.optString("text")
        if (text.isBlank()) throw BadRequest("missing_text")
        if (text.length > 4000) throw BadRequest("text_too_long")
        return uiCall(q, "send ${who(target)}", rateLimit = true, allow = { allowTarget(target) }) {
            backend.sendText(target, text)
        }
    }

    private fun sendPdf(q: Map<String, String>, b: JSONObject): ApiResponse {
        val target = Targets.parse(b.optString("contact"))
        if (b.optString("caption").isNotEmpty()) return notImpl("captions are not supported on the phone path")
        val name = b.optString("file_name").ifEmpty { b.optString("file") }.substringAfterLast('/')
        if (!name.lowercase().endsWith(".pdf")) return notImpl("only .pdf documents are supported on the phone path")
        val b64 = b.optString("pdf_base64")
        if (b64.isEmpty()) throw BadRequest("missing_pdf_base64")
        val bytes = try {
            Base64.getDecoder().decode(b64)
        } catch (_: IllegalArgumentException) {
            throw BadRequest("bad_base64")
        }
        if (bytes.size > maxPdfBytes) return err(413, "file_too_large")
        if (bytes.size < 5 || String(bytes, 0, 5, Charsets.US_ASCII) != "%PDF-") throw BadRequest("not_a_pdf")
        return uiCall(q, "send a file to ${who(target)}", rateLimit = true, allow = { allowTarget(target) }) {
            backend.sendPdf(target, name, bytes)
        }
    }

    private fun reply(b: JSONObject): ApiResponse {
        val key = b.optString("chat_key")
        val text = b.optString("text")
        if (key.isEmpty()) throw BadRequest("missing_chat_key")
        if (text.isBlank()) throw BadRequest("missing_text")
        return withSendLock {
            guard.busyReason()?.let { return@withSendLock busy(it) }
            val who = backend.replyWho(key)
            if (!Targets.allowedReply(who, allowlist())) return@withSendLock err(403, "target_not_allowed")
            when (val d = limiter.check()) {
                is RateDecision.Denied -> return@withSendLock ApiResponse(
                    429,
                    JSONObject().put("ok", false).put("error", d.error).put("retry_after_s", d.retryAfterS),
                )
                RateDecision.Ok -> {}
            }
            finish(backend.reply(key, text))
        }
    }

    private fun contact(b: JSONObject, key: String = "contact"): Target {
        val raw = b.optString(key)
        if (raw.isBlank()) throw BadRequest("missing_$key")
        return Targets.parse(raw)
    }

    private fun needle(b: JSONObject): String {
        val n = b.optString("needle")
        if (n.isBlank()) throw BadRequest("missing_needle")
        if (n.length > 500) throw BadRequest("needle_too_long")
        return n
    }

    private fun timeOf(b: JSONObject): String? = b.optString("time").trim().ifEmpty { null }

    private fun text(b: JSONObject): String {
        val t = b.optString("text")
        if (t.isBlank()) throw BadRequest("missing_text")
        if (t.length > 4000) throw BadRequest("text_too_long")
        return t
    }

    /** Shared gate for every message action: backend present, lock, allowlist, call guard, unlock wait, rate limit. */
    private fun action(
        q: Map<String, String>,
        phrase: String,
        vararg targets: Target,
        strictFrom: Int = -1,
        run: (ActionBackend) -> JSONObject,
    ): ApiResponse {
        val a = actions ?: return ApiResponse(
            501,
            JSONObject().put("ok", false).put("error", "not_implemented").put("detail", "backend has no message actions"),
        )
        return uiCall(q, phrase, rateLimit = true, allow = {
            var denied: ApiResponse? = null
            for ((i, t) in targets.withIndex()) {
                val hit = allowTarget(t, strict = i == strictFrom)
                if (hit != null) {
                    denied = hit
                    break
                }
            }
            denied
        }) { run(a) }
    }

    private fun replyToMessage(q: Map<String, String>, b: JSONObject): ApiResponse {
        val t = contact(b); val n = needle(b); val x = text(b)
        return action(q, "reply to ${who(t)}", t) { it.replyToMessage(t, n, x, timeOf(b)) }
    }

    private fun reactToMessage(q: Map<String, String>, b: JSONObject): ApiResponse {
        val t = contact(b); val n = needle(b)
        val e = b.optString("emoji").trim()
        if (e.isEmpty()) throw BadRequest("missing_emoji")
        if (!EmojiBar.supported(e)) throw BadRequest("emoji_not_supported")
        return action(q, "react in ${who(t)}", t) { it.reactToMessage(t, n, e, timeOf(b)) }
    }

    private fun editOutgoing(q: Map<String, String>, b: JSONObject): ApiResponse {
        val t = contact(b); val n = needle(b); val x = text(b)
        return action(q, "edit ${who(t)}", t) { it.editOutgoing(t, n, x, timeOf(b)) }
    }

    private fun deleteOutgoing(q: Map<String, String>, b: JSONObject): ApiResponse {
        val t = contact(b); val n = needle(b)
        val forMe = b.optBoolean("for_me")
        val forMeOk = b.optBoolean("for_me_ok") || b.optBoolean("for_me") || b.optBoolean("for-me-ok")
        return action(q, "delete in ${who(t)}", t) { it.deleteOutgoing(t, n, forMe, forMeOk, timeOf(b)) }
    }

    private fun forwardMessage(q: Map<String, String>, b: JSONObject): ApiResponse {
        val from = contact(b, "from_contact"); val to = contact(b, "to_contact"); val n = needle(b)
        return action(q, "forward to ${who(to)}", from, to, strictFrom = 1) { it.forwardMessage(from, n, to, timeOf(b)) }
    }

    private fun archiveChat(q: Map<String, String>, b: JSONObject): ApiResponse {
        val t = contact(b)
        val un = b.optBoolean("unarchive")
        val phrase = if (un) "unarchive ${who(t)}" else "archive ${who(t)}"
        return action(q, phrase, t) { it.archiveChat(t, un) }
    }

    private fun finish(r: JSONObject): ApiResponse {
        if (r.optBoolean("send_pressed") || r.optBoolean("action_pressed")) limiter.record()
        return ApiResponse(httpStatus(r), r)
    }

    /** A successful voice note is served as audio bytes. The JSON body keeps the metadata, not the base64. */
    private fun liftAudio(r: ApiResponse): ApiResponse {
        val b = r.body
        if (!b.has("audio_base64")) return r
        val raw = b.optString("audio_base64")
        b.remove("audio_base64")
        if (!b.optBoolean("ok") || r.status != 200 || raw.isEmpty()) return r
        val bytes = try {
            Base64.getDecoder().decode(raw)
        } catch (_: IllegalArgumentException) {
            return err(500, "bad_audio")
        }
        if (bytes.isEmpty()) return ApiResponse(502, b.put("ok", false).put("error", "no_audio"))
        if (bytes.size > maxAudioBytes) return err(413, "file_too_large")
        val mime = b.optString("mime").ifBlank { "application/octet-stream" }
        val headers = LinkedHashMap<String, String>()
        fun put(header: String, key: String) {
            val v = b.optString(key).replace(Regex("[\\r\\n]"), " ").trim()
            if (v.isNotEmpty()) headers[header] = v.take(200)
        }
        put("X-Wacr-Time", "time")
        put("X-Wacr-Duration", "duration")
        put("X-Wacr-Title", "title")
        put("X-Wacr-Verified-By", "verified_by")
        put("X-Wacr-Source", "source")
        put("X-Wacr-Contact", "contact")
        headers["Content-Disposition"] = "attachment; filename=\"voice${audioExt(mime)}\""
        return r.copy(bytes = bytes, contentType = mime, headers = headers)
    }

    private fun audioExt(mime: String) = when {
        "ogg" in mime || "opus" in mime -> ".ogg"
        "mpeg" in mime || "mp3" in mime -> ".mp3"
        "mp4" in mime || "m4a" in mime -> ".m4a"
        else -> ".bin"
    }

    private fun httpStatus(r: JSONObject): Int = when {
        r.optBoolean("ok") -> 200
        r.optString("error") in PRECONDITION -> 409
        else -> 502
    }

    private fun json(body: String?): JSONObject = try {
        JSONObject(body ?: "")
    } catch (_: JSONException) {
        throw BadRequest("bad_json")
    }

    private fun busy(reason: String) =
        ApiResponse(409, JSONObject().put("ok", false).put("error", "LIVE_CALL").put("detail", reason))

    private fun notImpl(detail: String) =
        ApiResponse(400, JSONObject().put("ok", false).put("error", "not_implemented").put("detail", detail))

    private fun err(code: Int, msg: String) = ApiResponse(code, JSONObject().put("ok", false).put("error", msg))

    private class BadRequest(msg: String) : Exception(msg)

    companion object {
        val PRECONDITION = setOf("screen_locked", "screen_off", "background_start_blocked")
        val ROUTES = setOf("/health", "/notifications", "/scrape_chat_list", "/read_chat", "/voice_note", "/send_to_contact", "/send_media_to_contact", "/reply",
            "/reply_to_message", "/react_to_message", "/edit_outgoing", "/delete_outgoing", "/forward_message", "/archive_chat")
    }
}
