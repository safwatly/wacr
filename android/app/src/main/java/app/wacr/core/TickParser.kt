package app.wacr.core

/** Read sent/delivered/read state from the content-desc of com.whatsapp:id/status (EN + AR). */
object TickParser {
    private val READ = Regex("""\b(read|seen)\b|تمت القراءة|تم القراءة|شوهد|مقروءة""", RegexOption.IGNORE_CASE)
    private val DELIVERED = Regex("""\b(delivered|received)\b|تم التسليم|تم الاستلام""", RegexOption.IGNORE_CASE)
    private val SENT = Regex("""\bsent\b|تم الإرسال|تم الارسال|مرسلة""", RegexOption.IGNORE_CASE)
    private val PENDING = Regex("""\b(waiting|pending|sending|clock|queued)\b|جار|يتم الإرسال|يتم الارسال""", RegexOption.IGNORE_CASE)

    fun status(desc: String?): String? {
        val d = desc?.trim().orEmpty()
        if (d.isEmpty()) return null
        return when {
            PENDING.containsMatchIn(d) -> "pending"
            READ.containsMatchIn(d) -> "read"
            DELIVERED.containsMatchIn(d) -> "delivered"
            SENT.containsMatchIn(d) -> "sent"
            else -> null
        }
    }

    /** Status of the lowest (newest) tick node on screen, plus its raw desc. */
    fun newest(root: UiNode): Pair<String, String>? = root.walk()
        .filter { it.shortId == "status" && status(it.desc) != null }
        .maxByOrNull { it.bottom }
        ?.let { status(it.desc)!! to it.desc }

    /** Descs of all tick nodes, for before/after comparison. */
    fun all(root: UiNode): List<String> =
        root.walk().filter { it.shortId == "status" }.map { "${it.bottom}:${it.desc}" }.toList()

    fun isDelivered(status: String?) = status == "delivered" || status == "read"
}
