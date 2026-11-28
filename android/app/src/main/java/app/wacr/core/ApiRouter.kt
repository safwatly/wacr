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
    private val maxPdfBytes: Int = 16 * 1024 * 1024,
) {
    private val sending = AtomicBoolean(false)

    fun handle(method: String, path: String, query: Map<String, String>, authHeader: String?, body: String?): ApiResponse {
        val p = path.trimEnd('/').ifEmpty { "/" }
        if (!authorized(authHeader)) return err(401, "unauthorized")
        return try {
            when {
                p == "/health" && method == "GET" -> ApiResponse(200, backend.health())
                p == "/notifications" && method == "GET" -> ApiResponse(200, backend.notifications())
                p == "/scrape_chat_list" && method == "GET" -> chatList(query)
                p == "/send_to_contact" && method == "POST" -> sendText(json(body))
                p == "/send_media_to_contact" && method == "POST" -> sendPdf(json(body))
                p == "/reply" && method == "POST" -> reply(json(body))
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
        if (launch) guard.busyReason()?.let { return busy(it) }
        val r = backend.listChats(launch)
        return ApiResponse(if (r.has("error")) 502 else 200, r)
    }

    private fun preflight(target: Target): ApiResponse? {
        if (!Targets.allowed(target, allowlist())) return err(403, "target_not_allowed")
        guard.busyReason()?.let { return busy(it) }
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

    private fun finish(r: JSONObject): ApiResponse {
        if (r.optBoolean("send_pressed")) limiter.record()
        return ApiResponse(if (r.optBoolean("ok")) 200 else 502, r)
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
        val ROUTES = setOf("/health", "/notifications", "/scrape_chat_list", "/send_to_contact", "/send_media_to_contact", "/reply")
    }
}
