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
}

/** Returns null when no call is active, else a short reason (e.g. "call_state=2", "audio_mode=3"). */
fun interface CallGuard {
    fun busyReason(): String?
}

data class ApiResponse(val status: Int, val body: JSONObject)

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
    private val maxPdfBytes: Int = 16 * 1024 * 1024,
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
                p == "/send_to_contact" && method == "POST" -> sendText(json(body))
                p == "/send_media_to_contact" && method == "POST" -> sendPdf(json(body))
                p == "/reply" && method == "POST" -> reply(json(body))
                p == "/reply_to_message" && method == "POST" -> replyToMessage(json(body))
                p == "/react_to_message" && method == "POST" -> reactToMessage(json(body))
                p == "/edit_outgoing" && method == "POST" -> editOutgoing(json(body))
                p == "/delete_outgoing" && method == "POST" -> deleteOutgoing(json(body))
                p == "/forward_message" && method == "POST" -> forwardMessage(json(body))
                p == "/archive_chat" && method == "POST" -> archiveChat(json(body))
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
        val contact = q["contact"]?.trim().orEmpty()
        val key = q["chat_key"]?.trim().orEmpty()
        val target = when {
            contact.isNotEmpty() -> Targets.parse(contact)
            key.isNotEmpty() -> {
                val chat = backend.findChat(key) ?: return err(404, "unknown_chat_key")
                val digits = chat.number?.takeIf { it.isNotBlank() } ?: return err(400, "number_unknown")
                Target.Number(digits)
            }
            else -> throw BadRequest("missing_contact")
        }
        return withSendLock {
            guard.busyReason()?.let { return@withSendLock busy(it) }
            screenBlock()?.let { return@withSendLock it }
            finish(backend.readChat(target, limit))
        }
    }

    private fun withScreen(h: JSONObject): JSONObject {
        val s = screen.read()
        return h.put("screen_interactive", s.interactive).put("keyguard_locked", s.keyguardLocked)
    }

    /** Asleep or locked: 409 and the backend is not called, so nothing is launched. */
    private fun screenBlock(): ApiResponse? {
        val reason = ScreenGate.blockReason(screen.read()) ?: return null
        return ApiResponse(409, JSONObject().put("ok", false).put("error", reason))
    }

    private fun preflight(target: Target): ApiResponse? {
        if (!Targets.allowed(target, allowlist())) return err(403, "target_not_allowed")
        guard.busyReason()?.let { return busy(it) }
        screenBlock()?.let { return it }
        return when (val d = limiter.check()) {
            is RateDecision.Denied -> ApiResponse(
                429,
                JSONObject().put("ok", false).put("error", d.error).put("retry_after_s", d.retryAfterS),
            )
            RateDecision.Ok -> null
        }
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

    private fun sendText(b: JSONObject): ApiResponse {
        val target = Targets.parse(b.optString("contact"))
        val text = b.optString("text")
        if (text.isBlank()) throw BadRequest("missing_text")
        if (text.length > 4000) throw BadRequest("text_too_long")
        return withSendLock {
            preflight(target)?.let { return@withSendLock it }
            finish(backend.sendText(target, text))
        }
    }

    private fun sendPdf(b: JSONObject): ApiResponse {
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
        return withSendLock {
            preflight(target)?.let { return@withSendLock it }
            finish(backend.sendPdf(target, name, bytes))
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

    /** Shared gate for every message action: backend present, lock, allowlist, call guard, rate limit. */
    private fun action(vararg targets: Target, strictFrom: Int = -1, run: (ActionBackend) -> JSONObject): ApiResponse {
        val a = actions ?: return ApiResponse(
            501,
            JSONObject().put("ok", false).put("error", "not_implemented").put("detail", "backend has no message actions"),
        )
        return withSendLock {
            for ((i, t) in targets.withIndex()) {
                val ok = if (i == strictFrom) Targets.allowedStrict(t, allowlist()) else Targets.allowed(t, allowlist())
                if (!ok) return@withSendLock err(403, "target_not_allowed")
            }
            preflight(targets[0])?.let { return@withSendLock it }
            finish(run(a))
        }
    }

    private fun replyToMessage(b: JSONObject): ApiResponse {
        val t = contact(b); val n = needle(b); val x = text(b)
        return action(t) { it.replyToMessage(t, n, x, timeOf(b)) }
    }

    private fun reactToMessage(b: JSONObject): ApiResponse {
        val t = contact(b); val n = needle(b)
        val e = b.optString("emoji").trim()
        if (e.isEmpty()) throw BadRequest("missing_emoji")
        if (!EmojiBar.supported(e)) throw BadRequest("emoji_not_supported")
        return action(t) { it.reactToMessage(t, n, e, timeOf(b)) }
    }

    private fun editOutgoing(b: JSONObject): ApiResponse {
        val t = contact(b); val n = needle(b); val x = text(b)
        return action(t) { it.editOutgoing(t, n, x, timeOf(b)) }
    }

    private fun deleteOutgoing(b: JSONObject): ApiResponse {
        val t = contact(b); val n = needle(b)
        val forMe = b.optBoolean("for_me")
        val forMeOk = b.optBoolean("for_me_ok") || b.optBoolean("for_me") || b.optBoolean("for-me-ok")
        return action(t) { it.deleteOutgoing(t, n, forMe, forMeOk, timeOf(b)) }
    }

    private fun forwardMessage(b: JSONObject): ApiResponse {
        val from = contact(b, "from_contact"); val to = contact(b, "to_contact"); val n = needle(b)
        return action(from, to, strictFrom = 1) { it.forwardMessage(from, n, to, timeOf(b)) }
    }

    private fun archiveChat(b: JSONObject): ApiResponse {
        val t = contact(b)
        val un = b.optBoolean("unarchive")
        return action(t) { it.archiveChat(t, un) }
    }

    private fun finish(r: JSONObject): ApiResponse {
        if (r.optBoolean("send_pressed") || r.optBoolean("action_pressed")) limiter.record()
        return ApiResponse(httpStatus(r), r)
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
        val ROUTES = setOf("/health", "/notifications", "/scrape_chat_list", "/read_chat", "/send_to_contact", "/send_media_to_contact", "/reply",
            "/reply_to_message", "/react_to_message", "/edit_outgoing", "/delete_outgoing", "/forward_message", "/archive_chat")
    }
}
