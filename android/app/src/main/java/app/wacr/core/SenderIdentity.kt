package app.wacr.core

/**
 * Digits and/or a WhatsApp jid carried on a message notification.
 * [number] and [jid] are null when the notification did not contain that fact.
 */
data class IdentityHints(
    val personUris: List<String> = emptyList(),
    val personKeys: List<String> = emptyList(),
    val shortcutId: String? = null,
    val extras: List<String> = emptyList(),
)

object SenderIdentity {
    private val JID = Regex("""(?<![A-Za-z0-9._-])(\d{5,}(?:-\d+)?@(?:s\.whatsapp\.net|g\.us|lid))""")

    /**
     * Conversation identity. For a group, a participant phone or user jid is not the chat:
     * only a `@g.us` jid is kept, and [number] stays null. For a direct chat the conversation
     * shortcut / extras win over a MessagingStyle person, then `tel:` and `@s.whatsapp.net`.
     */
    fun resolve(group: Boolean, hints: IdentityHints): Pair<String?, String?> {
        val shortcut = hints.shortcutId?.let { jidIn(it) }
        val fromExtras = hints.extras.mapNotNull { jidIn(it) }
        val fromPeople = hints.personKeys.mapNotNull { jidIn(it) }
        val ordered = listOfNotNull(shortcut) + fromExtras + fromPeople
        val jid = if (group) {
            ordered.firstOrNull { it.endsWith("@g.us") }
        } else {
            ordered.firstOrNull { it.endsWith("@s.whatsapp.net") }
                ?: ordered.firstOrNull { it.endsWith("@lid") }
                ?: ordered.firstOrNull { !it.endsWith("@g.us") }
        }
        if (group) return null to jid
        val fromJid = jid?.takeIf { it.endsWith("@s.whatsapp.net") }?.substringBefore("@")?.takeIf { digitsOk(it) }
        val fromTel = (hints.personUris + hints.personKeys).firstNotNullOfOrNull { telDigits(it) }
        return (fromJid ?: fromTel) to jid
    }

    fun telDigits(uri: String): String? {
        val u = uri.trim()
        if (!u.startsWith("tel:", ignoreCase = true)) return null
        val digits = u.substring(4).filter { it.isDigit() }
        return digits.takeIf { digitsOk(it) }
    }

    fun jidIn(s: String): String? = JID.find(s)?.groupValues?.getOrNull(1)

    private fun digitsOk(d: String) = d.length in 8..15 && d.all { it.isDigit() }
}
