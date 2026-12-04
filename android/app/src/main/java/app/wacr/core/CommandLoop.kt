package app.wacr.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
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

interface JournalStore {
    fun load(): String
    fun save(text: String)
}

class MemoryJournalStore : JournalStore {
    private var text: String = ""
    override fun load() = text
    override fun save(text: String) {
        this.text = text
    }
}

/** JSON file; writes a temp file then renames, same as [FileQueueStore]. */
class FileJournalStore(private val file: File) : JournalStore {
    override fun load(): String = try {
        file.readText()
    } catch (_: Exception) {
        ""
    }

    override fun save(text: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) {
            file.writeText(text)
            tmp.delete()
        }
    }
}

data class JournalRow(
    val id: String,
    val specHash: String,
    val phase: String,
    val status: Int,
    val body: String,
    val acked: Boolean,
    val updatedMs: Long,
)

/**
 * Phone-side execution dedup. Only the command thread touches it.
 * Evicts done+acked rows older than [retainMs], and if still over [maxEntries] the oldest done+acked row.
 */
class CommandJournal(
    private val store: JournalStore,
    private val clock: () -> Long,
    private val maxEntries: Int = 500,
    private val retainMs: Long = 604_800_000L,
) {
    private val rows = mutableListOf<JournalRow>()

    init {
        load()
    }

    fun get(id: String): JournalRow? = rows.find { it.id == id }

    fun unacked(): List<JournalRow> = rows.filter { it.phase == "done" && !it.acked }

    /** Flush phase=started before the caller runs the command. One row per id. */
    fun begin(id: String, specHash: String) {
        rows.removeAll { it.id == id }
        rows += JournalRow(id, specHash, "started", 0, "", false, clock())
        flush()
    }

    fun finish(id: String, status: Int, body: String) {
        val i = rows.indexOfFirst { it.id == id }
        if (i < 0) return
        val old = rows[i]
        rows[i] = old.copy(phase = "done", status = status, body = body, acked = false, updatedMs = clock())
        flush()
    }

    fun markAcked(id: String) {
        val i = rows.indexOfFirst { it.id == id }
        if (i < 0) return
        val old = rows[i]
        rows[i] = old.copy(acked = true, updatedMs = clock())
        flush()
    }

    private fun load() {
        val text = store.load()
        if (text.isBlank()) return
        try {
            val arr = JSONArray(text)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                rows += JournalRow(
                    id = o.getString("id"),
                    specHash = o.optString("spec_hash"),
                    phase = o.getString("phase"),
                    status = if (o.isNull("status")) 0 else o.optInt("status"),
                    body = if (o.isNull("body")) "" else o.optString("body"),
                    acked = o.optBoolean("acked"),
                    updatedMs = o.optLong("updated_ms"),
                )
            }
        } catch (_: Exception) {
            rows.clear()
        }
    }

    private fun flush() {
        evict()
        val arr = JSONArray()
        for (r in rows) {
            arr.put(
                JSONObject()
                    .put("id", r.id)
                    .put("spec_hash", r.specHash)
                    .put("phase", r.phase)
                    .put("status", r.status)
                    .put("body", r.body)
                    .put("acked", r.acked)
                    .put("updated_ms", r.updatedMs),
            )
        }
        store.save(arr.toString())
    }

    private fun oldestDoneAcked(ok: (JournalRow) -> Boolean): Int {
        var best = -1
        var bestTs = Long.MAX_VALUE
        for (i in rows.indices) {
            val r = rows[i]
            if (r.phase == "done" && r.acked && ok(r) && r.updatedMs < bestTs) {
                best = i
                bestTs = r.updatedMs
            }
        }
        return best
    }

    private fun evict() {
        val now = clock()
        while (true) {
            val old = oldestDoneAcked { now - it.updatedMs > retainMs }
            if (old < 0) break
            rows.removeAt(old)
        }
        while (rows.size > maxEntries) {
            val any = oldestDoneAcked { true }
            if (any < 0) break
            rows.removeAt(any)
        }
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
                journal.finish(cmd.id, resp.status, resp.body.toString())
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
    }
}
