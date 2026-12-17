package app.wacr.core

object NotificationParser {
    private val COUNT_SUFFIX = Regex("""\s*\(\d+\s+\S+\)\s*$""")
    private val SUMMARY_TITLE = Regex("""^(WhatsApp|WhatsApp Business)$""", RegexOption.IGNORE_CASE)

    /** Turn one notification into a chat update, or null if it is not a WhatsApp message notification. */
    fun parse(n: RawNotification): ChatUpdate? {
        if (n.pkg !in WA_PKGS) return null
        if (n.isGroupSummary) return null
        // Calls, backups, "checking for new messages" and similar are not MessagingStyle.
        if (!n.hasMessagingStyle) return null
        val rawWho = (n.conversationTitle?.takeIf { it.isNotBlank() } ?: n.title ?: "").trim()
        val who = COUNT_SUFFIX.replace(rawWho, "").trim()
        if (who.isEmpty() || who == "null" || SUMMARY_TITLE.matches(who)) return null

        val msgs = n.messages
            .filter { it.text.isNotBlank() }
            .map {
                IncomingMessage(
                    pkg = n.pkg,
                    chatKey = n.key,
                    who = who,
                    group = n.isGroup,
                    sender = it.sender.ifBlank { if (n.isGroup) "" else who },
                    text = it.text,
                    time = if (it.time > 0) it.time else n.postTime,
                )
            }
        val last = msgs.lastOrNull()
        val text = last?.text ?: n.text.orEmpty()
        if (text.isBlank()) return null
        val preview = if (n.isGroup && !last?.sender.isNullOrBlank()) "${last!!.sender}: $text" else text
        val (number, jid) = SenderIdentity.resolve(n.isGroup, n.hints)
        return ChatUpdate(
            pkg = n.pkg,
            chatKey = n.key,
            who = who,
            group = n.isGroup,
            unread = maxOf(msgs.size, 1),
            preview = preview.take(280),
            lastTime = last?.time ?: n.postTime,
            messages = msgs,
            canReply = n.hasReplyAction,
            number = number,
            jid = jid,
        )
    }
}
