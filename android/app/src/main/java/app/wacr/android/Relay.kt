package app.wacr.android

import android.app.Notification
import android.content.Context
import android.util.Log
import app.wacr.core.ApiRouter
import app.wacr.core.ChatUpdate
import app.wacr.core.Deduper
import app.wacr.core.FileQueueStore
import app.wacr.core.NotificationParser
import app.wacr.core.Payload
import app.wacr.core.RateLimiter
import app.wacr.core.RateState
import app.wacr.core.RateStore
import app.wacr.core.RawNotification
import app.wacr.core.RetryQueue
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/** Process-wide state: inbound pipeline (notification -> dedupe -> queue -> webhook) and the API router. */
class Relay private constructor(private val app: Context) {
    val config = Config(app)
    private val seenFile = File(app.filesDir, "seen.json")
    val deduper = Deduper(2000, loadSeen())
    val queue = RetryQueue(FileQueueStore(File(app.filesDir, "webhook-queue.json")))
    val guard = AndroidCallGuard(app)
    val screen = AndroidScreen(app)
    val limiter = RateLimiter(PrefsRateStore(app), { config.minSendGapS }, { config.dailyCap })
    val backend = AndroidBackend(app, this, screen)
    val router = ApiRouter(
        { config.token }, backend, guard, limiter, { config.allowedTargets }, screen,
        unlock = AndroidUnlockWaiter(app, screen),
    )
    private val io = Executors.newSingleThreadExecutor()

    @Volatile var listenerConnected = false
    @Volatile var lastWebhookStatus: String = "never"
    @Volatile var lastWebhookAt: Long = 0

    private val recent = LinkedHashMap<String, ChatUpdate>()
    private val replies = LinkedHashMap<String, Notification.Action>()

    /** Called by the listener for each posted notification. seed=true records without posting. */
    fun onNotification(raw: RawNotification, reply: Notification.Action?, seed: Boolean = false) {
        val upd = NotificationParser.parse(raw) ?: return
        synchronized(this) {
            recent.remove(upd.chatKey)
            recent[upd.chatKey] = upd
            while (recent.size > 50) recent.remove(recent.keys.first())
            if (reply != null) {
                replies[upd.chatKey] = reply
                while (replies.size > 50) replies.remove(replies.keys.first())
            }
        }
        val fresh = deduper.fresh(upd) ?: return
        saveSeen()
        if (seed || Payload.isDenied(fresh.who, config.denylist)) return
        if (config.webhookUrl.isEmpty()) return
        queue.enqueue(Payload.unread(listOf(fresh)).toString())
        kick()
    }

    fun onRemoved(key: String) = synchronized(this) {
        recent.remove(key)
        replies.remove(key)
    }

    fun recentChats(): List<ChatUpdate> = synchronized(this) { recent.values.toList().reversed() }
    fun replyFor(key: String): Notification.Action? = synchronized(this) { replies[key] }

    /** Drain due webhook posts on the io thread. */
    fun kick() {
        io.execute {
            for (item in queue.due()) {
                if (post(item.body)) queue.markOk(item.id) else queue.markFailed(item.id)
            }
        }
    }

    private fun post(body: String): Boolean {
        val url = config.webhookUrl
        val key = config.webhookKey
        if (url.isEmpty() || key.isEmpty()) {
            lastWebhookStatus = "missing webhook url or key"
            return false
        }
        if (!url.startsWith("https://") && !url.startsWith("http://")) {
            lastWebhookStatus = "webhook url must be http or https"
            return false
        }
        return try {
            val c = URL(url).openConnection() as HttpURLConnection
            c.requestMethod = "POST"
            c.connectTimeout = 8000
            c.readTimeout = 8000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("Authorization", "Bearer $key")
            c.setRequestProperty("X-Automation-Key", key)
            c.setRequestProperty("User-Agent", "gate-wa-listen/1.0 (wacr-android)")
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            c.disconnect()
            lastWebhookStatus = "HTTP $code"
            lastWebhookAt = System.currentTimeMillis()
            code in 200..299
        } catch (e: Exception) {
            lastWebhookStatus = "fail: ${e.javaClass.simpleName}"
            Log.w(TAG, "webhook post failed", e)
            false
        }
    }

    private fun loadSeen(): List<String> = try {
        val a = JSONArray(seenFile.readText())
        (0 until a.length()).map { a.getString(it) }
    } catch (_: Exception) {
        emptyList()
    }

    private fun saveSeen() {
        try {
            seenFile.writeText(JSONArray(deduper.snapshot()).toString())
        } catch (e: Exception) {
            Log.w(TAG, "save seen failed", e)
        }
    }

    private class PrefsRateStore(ctx: Context) : RateStore {
        private val p = ctx.getSharedPreferences("wacr-rate", Context.MODE_PRIVATE)
        override fun load() = RateState(p.getLong("last", 0), p.getString("day", "") ?: "", p.getInt("count", 0))
        override fun save(s: RateState) {
            p.edit().putLong("last", s.lastSendMs).putString("day", s.day).putInt("count", s.count).commit()
        }
    }

    companion object {
        const val TAG = "wacr"
        @Volatile private var inst: Relay? = null
        fun get(ctx: Context): Relay = inst ?: synchronized(this) {
            inst ?: Relay(ctx.applicationContext).also { inst = it }
        }
    }
}
