package app.wacr.core

import java.net.HttpURLConnection
import java.net.URL

interface CommandTransport {
    fun request(
        method: String,
        pathAndQuery: String,
        body: String?,
        authHeader: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): TransportResponse

    fun closeActive()
}

data class TransportResponse(val status: Int, val body: String)

/** Outbound HTTP only. Redirects are not followed. closeActive() drops the in-flight call. */
class HttpCommandTransport(private val baseUrl: () -> String) : CommandTransport {
    private val lock = Any()
    @Volatile private var active: HttpURLConnection? = null

    override fun request(
        method: String,
        pathAndQuery: String,
        body: String?,
        authHeader: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): TransportResponse {
        val base = baseUrl().trim().trimEnd('/')
        val conn = URL(base + pathAndQuery).openConnection() as HttpURLConnection
        synchronized(lock) { active = conn }
        try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.requestMethod = method
            conn.useCaches = false
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("Authorization", authHeader)
            if (method == "POST") {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { it.write((body ?: "").toByteArray(Charsets.UTF_8)) }
            }
            val status = conn.responseCode
            val stream = if (status >= 400) conn.errorStream else conn.inputStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            return TransportResponse(status, text)
        } finally {
            synchronized(lock) {
                if (active === conn) active = null
            }
            conn.disconnect()
        }
    }

    override fun closeActive() {
        val conn = synchronized(lock) { active }
        conn?.disconnect()
    }
}
