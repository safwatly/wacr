package app.wacr.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class QueueItem(val id: String, val body: String, val attempts: Int, val nextAt: Long, val createdAt: Long)

interface QueueStore {
    fun load(): List<QueueItem>
    fun save(items: List<QueueItem>)
}

class MemoryQueueStore : QueueStore {
    private var items: List<QueueItem> = emptyList()
    override fun load() = items
    override fun save(items: List<QueueItem>) {
        this.items = items.toList()
    }
}

/** JSON file store; writes to a temp file then renames so a kill mid-write never corrupts the queue. */
class FileQueueStore(private val file: File) : QueueStore {
    override fun load(): List<QueueItem> = try {
        val arr = JSONArray(file.readText())
        (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            QueueItem(o.getString("id"), o.getString("body"), o.getInt("attempts"), o.getLong("next_at"), o.getLong("created_at"))
        }
    } catch (_: Exception) {
        emptyList()
    }

    override fun save(items: List<QueueItem>) {
        val arr = JSONArray()
        items.forEach {
            arr.put(
                JSONObject().put("id", it.id).put("body", it.body).put("attempts", it.attempts)
                    .put("next_at", it.nextAt).put("created_at", it.createdAt),
            )
        }
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeText(arr.toString())
        if (!tmp.renameTo(file)) {
            file.writeText(arr.toString())
            tmp.delete()
        }
    }
}

/** Small persistent outbox for webhook posts, with exponential backoff and a size bound. */
class RetryQueue(
    private val store: QueueStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxItems: Int = 500,
    private val maxAttempts: Int = 30,
    private val baseDelayMs: Long = 15_000,
    private val maxDelayMs: Long = 3_600_000,
) {
    private var items = store.load().toMutableList()
    private var seq = 0L

    @Synchronized
    fun enqueue(body: String): QueueItem {
        val now = clock()
        val item = QueueItem("${now}-${seq++}", body, 0, now, now)
        items.add(item)
        while (items.size > maxItems) items.removeAt(0)
        store.save(items)
        return item
    }

    @Synchronized
    fun due(): List<QueueItem> {
        val now = clock()
        return items.filter { it.nextAt <= now }
    }

    @Synchronized
    fun size(): Int = items.size

    @Synchronized
    fun markOk(id: String) {
        items.removeAll { it.id == id }
        store.save(items)
    }

    /** Returns false when the item was dropped for too many attempts. */
    @Synchronized
    fun markFailed(id: String): Boolean {
        val i = items.indexOfFirst { it.id == id }
        if (i < 0) return false
        val old = items[i]
        val attempts = old.attempts + 1
        if (attempts >= maxAttempts) {
            items.removeAt(i)
            store.save(items)
            return false
        }
        items[i] = old.copy(attempts = attempts, nextAt = clock() + backoff(attempts))
        store.save(items)
        return true
    }

    fun backoff(attempts: Int): Long {
        val shift = (attempts - 1).coerceIn(0, 20)
        return minOf(baseDelayMs shl shift, maxDelayMs)
    }
}
