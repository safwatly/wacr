package app.wacr.android

import app.wacr.core.ApiRouter
import fi.iki.elonen.NanoHTTPD

/** NanoHTTPD adapter: reads the raw body and hands everything to the pure ApiRouter. */
class ApiServer(host: String, port: Int, private val router: ApiRouter) : NanoHTTPD(host, port) {
    override fun serve(session: IHTTPSession): Response {
        val len = session.headers["content-length"]?.toLongOrNull() ?: 0L
        if (len > MAX_BODY) return json(413, """{"ok":false,"error":"body_too_large"}""")
        val body = if (len > 0) {
            val buf = ByteArray(len.toInt())
            var off = 0
            while (off < buf.size) {
                val n = session.inputStream.read(buf, off, buf.size - off)
                if (n < 0) break
                off += n
            }
            String(buf, 0, off, Charsets.UTF_8)
        } else {
            null
        }
        val q = session.parameters.mapValues { it.value.firstOrNull().orEmpty() }
        val r = router.handle(session.method.name, session.uri, q, session.headers["authorization"], body)
        if (r.bytes != null) {
            val status = object : Response.IStatus {
                override fun getDescription() = "${r.status} ${REASONS[r.status] ?: "Status"}"
                override fun getRequestStatus() = r.status
            }
            val mime = r.contentType ?: "application/octet-stream"
            val resp = newFixedLengthResponse(status, mime, java.io.ByteArrayInputStream(r.bytes), r.bytes.size.toLong())
            r.headers.forEach { (k, v) -> resp.addHeader(k, v) }
            return resp
        }
        return json(r.status, r.body.toString())
    }

    private fun json(code: Int, body: String): Response {
        val status = object : Response.IStatus {
            override fun getDescription() = "$code ${REASONS[code] ?: "Status"}"
            override fun getRequestStatus() = code
        }
        return newFixedLengthResponse(status, "application/json; charset=utf-8", body)
    }

    companion object {
        const val MAX_BODY = 24L * 1024 * 1024
        val REASONS = mapOf(
            200 to "OK", 400 to "Bad Request", 401 to "Unauthorized", 403 to "Forbidden", 404 to "Not Found",
            405 to "Method Not Allowed", 409 to "Conflict", 413 to "Payload Too Large", 429 to "Too Many Requests",
            500 to "Internal Server Error", 502 to "Bad Gateway",
        )
    }
}
