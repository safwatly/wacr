package app.wacr.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

interface JournalStore {
    fun load(): String
    fun save(text: String)
}

/** JSON file. Fsyncs the temp file before rename, and fsyncs the direct write if rename fails. */
class FileJournalStore(private val file: File) : JournalStore {
    override fun load(): String = try {
        file.readText()
    } catch (_: Exception) {
        ""
    }

    override fun save(text: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        writeSynced(tmp, text)
        if (!tmp.renameTo(file)) {
            writeSynced(file, text)
            tmp.delete()
        }
    }

    private fun writeSynced(dest: File, text: String) {
        FileOutputStream(dest).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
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
