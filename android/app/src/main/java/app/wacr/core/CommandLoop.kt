package app.wacr.core

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest

/** Trim, drop trailing slashes, and keep only http(s) URLs with a host and no userinfo, query, or fragment. */
object RelayUrl {
    fun normalize(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return ""
        }
        val scheme = uri.scheme?.lowercase() ?: return ""
        if (scheme != "http" && scheme != "https") return ""
        val host = uri.host ?: return ""
        if (host.isEmpty() || uri.userInfo != null || uri.rawQuery != null || uri.rawFragment != null) return ""
        val port = if (uri.port == -1) "" else ":${uri.port}"
        var path = uri.rawPath ?: ""
        if (path == "/") path = ""
        path = path.trimEnd('/')
        return "$scheme://$host$port$path"
    }
}

/**
 * Dials the relay, then runs each command through [router].handle. Never calls [Backend] itself
 * and never reads a token out of the relay payload.
 */
class CommandLoop(
    private val baseUrl: () -> String,
    private val token: () -> String,
    private val router: ApiRouter,
    private val transport: CommandTransport,
    private val journal: CommandJournal,
    private val onStatus: (String) -> Unit,
    private val sleep: (Long) -> Unit,
    private val random: () -> Double,
    private val pollWaitS: Int = 25,
) {
    @Volatile private var stop = false
    private var lastFailed = false
    private var lastIdle = false

    fun requestStop() {
        stop = true
        transport.closeActive()
    }

    fun run() {
        var streak = 0
        while (!stop) {
            try {
                lastFailed = false
                lastIdle = false
                runOnce()
                if (stop) break
                when {
                    lastIdle -> Unit
                    lastFailed -> {
                        sleep(backoffMs(streak))
                        streak += 1
                    }
                    else -> streak = 0
                }
            } catch (e: Exception) {
                onStatus(e.javaClass.simpleName)
                if (stop) break
                sleep(backoffMs(streak))
                streak += 1
            }
        }
    }

    fun runOnce() {
        if (stop) return
        val url = RelayUrl.normalize(baseUrl())
        if (url.isEmpty()) {
            onStatus("")
            lastIdle = true
            sleep(EMPTY_URL_SLEEP_MS)
            return
        }
        val auth = "Bearer " + token()
        for (row in journal.unacked()) {
            if (stop) return
            postResult(auth, row)
        }
        if (stop) return
        val cmd = poll(auth) ?: return
        execute(auth, cmd)
    }

    private fun execute(auth: String, cmd: Inbound) {
        val existing = journal.get(cmd.id)
        when {
            existing == null || existing.specHash != cmd.specHash -> {
                journal.begin(cmd.id, cmd.specHash)
                val resp = router.handle(cmd.method, cmd.path, cmd.query, "Bearer " + token(), cmd.bodyString)
                val (status, body) = relayResult(cmd.path, resp)
                journal.finish(cmd.id, status, body)
            }
            existing.phase == "started" -> {
                val lost = JSONObject().put("ok", false).put("error", "execution_lost")
                journal.finish(cmd.id, 409, lost.toString())
            }
        }
        val row = journal.get(cmd.id) ?: return
        try {
            postResult(auth, row)
        } catch (e: Exception) {
            if (stop) {
                onStatus(e.javaClass.simpleName)
                return
            }
            throw e
        }
    }

    private fun poll(auth: String): Inbound? {
        val wait = pollWaitS.coerceIn(0, 25)
        val resp = transport.request(
            "GET",
            "/v1/commands/poll?wait=$wait",
            null,
            auth,
            CONNECT_MS,
            (wait + 10) * 1000,
        )
        note(resp.status)
        if (resp.status !in 200..299) return null
        val root = JSONObject(resp.body)
        if (root.isNull("command")) return null
        return parseCommand(root.getJSONObject("command"))
    }

    /**
     * relay.py rejects a result body whose canonical JSON exceeds 2 MiB and the phone does not ack
     * that, so it would retry forever. A voice note keeps audio_base64 in the JSON. When that
     * canonical form is over the limit, post file_too_large instead. This is not a second dispatcher:
     * [ApiRouter.handle] already ran.
     */
    private fun relayResult(path: String, resp: ApiResponse): Pair<Int, String> {
        val voice = path.trimEnd('/').ifEmpty { "/" } == "/voice_note"
        if (voice && canonicalJson(resp.body).toByteArray(Charsets.UTF_8).size > RELAY_RESULT_MAX) {
            val small = JSONObject().put("ok", false).put("error", "file_too_large")
            return 413 to small.toString()
        }
        return resp.status to resp.body.toString()
    }

    /** Same bytes as Python json.dumps(sort_keys=True, separators=(",", ":"), ensure_ascii=False). */
    private fun canonicalJson(value: Any?): String = buildString { appendCanon(value) }

    private fun StringBuilder.appendCanon(value: Any?) {
        when {
            value == null || value === JSONObject.NULL -> append("null")
            value is JSONObject -> {
                append('{')
                val keys = ArrayList<String>()
                val it = value.keys()
                while (it.hasNext()) keys.add(it.next())
                keys.sort()
                for ((i, key) in keys.withIndex()) {
                    if (i > 0) append(',')
                    appendCanon(key)
                    append(':')
                    appendCanon(value.get(key))
                }
                append('}')
            }
            value is JSONArray -> {
                append('[')
                for (i in 0 until value.length()) {
                    if (i > 0) append(',')
                    appendCanon(value.get(i))
                }
                append(']')
            }
            value is String -> appendJsonString(value)
            value is Boolean -> append(if (value) "true" else "false")
            value is Int || value is Long -> append(value.toString())
            value is Double -> {
                val asLong = value.toLong()
                if (!value.isNaN() && !value.isInfinite() && value == asLong.toDouble()) append(asLong)
                else append(JSONObject.numberToString(value))
            }
            value is Float -> appendCanon(value.toDouble())
            value is Number -> append(value.toString())
            else -> appendJsonString(value.toString())
        }
    }

    private fun StringBuilder.appendJsonString(s: String) {
        append('"')
        for (ch in s) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) {
                    append("\\u")
                    append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    append(ch)
                }
            }
        }
        append('"')
    }

    private fun postResult(auth: String, row: JournalRow): Int {
        val bodyObj = JSONObject(row.body)
        val payload = JSONObject()
            .put("v", 1)
            .put("id", row.id)
            .put("status", row.status)
            .put("body", bodyObj)
        val resp = transport.request(
            "POST",
            "/v1/commands/${row.id}/result",
            payload.toString(),
            auth,
            CONNECT_MS,
            RESULT_READ_MS,
        )
        note(resp.status)
        if (resp.status in 200..299 || resp.status == 404) {
            journal.markAcked(row.id)
        } else if (resp.status == 409) {
            val err = try {
                JSONObject(resp.body).optString("error")
            } catch (_: Exception) {
                ""
            }
            if (err == "result_conflict") journal.markAcked(row.id)
        }
        return resp.status
    }

    private fun note(status: Int) {
        if (status !in 200..299) lastFailed = true
        if (status == 401) onStatus("unauthorized")
        else if (status in 200..299) onStatus("ok")
    }

    private fun parseCommand(c: JSONObject): Inbound {
        val query = linkedMapOf<String, String>()
        val q = if (c.isNull("query")) JSONObject() else c.optJSONObject("query") ?: JSONObject()
        val keys = q.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            query[k] = q.optString(k)
        }
        val bodyObj = if (c.isNull("body")) null else c.getJSONObject("body")
        val bodyString = bodyObj?.toString()
        return Inbound(
            id = c.getString("id"),
            method = c.getString("method"),
            path = c.getString("path"),
            query = query,
            bodyString = bodyString,
            specHash = specHash(c.getString("method"), c.getString("path"), query, bodyObj),
        )
    }

    private fun specHash(method: String, path: String, query: Map<String, String>, body: JSONObject?): String {
        val q = query.entries.sortedBy { it.key }.joinToString("&") { "${it.key}=${it.value}" }
        val b = body?.toString() ?: ""
        val raw = "$method\n$path\n$q\n$b"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun backoffMs(streak: Int): Long {
        val base = when {
            streak <= 0 -> 1_000L
            streak == 1 -> 2_000L
            streak == 2 -> 4_000L
            streak == 3 -> 8_000L
            streak == 4 -> 16_000L
            else -> 30_000L
        }
        val unit = random().let { if (it.isNaN() || it < 0.0) 0.0 else if (it >= 1.0) 0.999999999 else it }
        return (base * (0.8 + unit * 0.4)).toLong()
    }

    private data class Inbound(
        val id: String,
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val bodyString: String?,
        val specHash: String,
    )

    private companion object {
        const val CONNECT_MS = 10_000
        const val RESULT_READ_MS = 20_000
        const val EMPTY_URL_SLEEP_MS = 5_000L
        const val RELAY_RESULT_MAX = 2 * 1024 * 1024
    }
}
