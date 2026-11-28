package app.wacr.core

/**
 * WhatsApp re-posts the whole MessagingStyle history on every new message. Remember each message's
 * fingerprint and hand back only the ones not seen before. Bounded, oldest forgotten first.
 */
class Deduper(private val capacity: Int = 2000, initial: Collection<String> = emptyList()) {
    private val seen = LinkedHashSet<String>()

    init {
        initial.forEach { remember(it) }
    }

    @Synchronized
    fun fresh(update: ChatUpdate): ChatUpdate? {
        val news = update.messages.filter { remember(fingerprint(it)) }
        if (update.messages.isEmpty()) {
            val fp = "${update.pkg}|${update.chatKey}|${update.lastTime}|${update.preview}"
            return if (remember(fp)) update else null
        }
        if (news.isEmpty()) return null
        val last = news.last()
        val preview = if (update.group && last.sender.isNotBlank()) "${last.sender}: ${last.text}" else last.text
        return update.copy(messages = news, preview = preview.take(280), lastTime = last.time)
    }

    @Synchronized
    fun snapshot(): List<String> = seen.toList()

    private fun remember(fp: String): Boolean {
        if (!seen.add(fp)) return false
        while (seen.size > capacity) seen.remove(seen.first())
        return true
    }

    companion object {
        fun fingerprint(m: IncomingMessage): String =
            "${m.pkg}|${m.who}|${m.sender}|${m.time}|${m.text.hashCode()}"
    }
}
