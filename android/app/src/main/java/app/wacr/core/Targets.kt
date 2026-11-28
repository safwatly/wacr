package app.wacr.core

sealed class Target {
    object Self : Target()
    data class Number(val digits: String) : Target()
}

class TargetError(val error: String, val detail: String) : Exception(error)

object Targets {
    private val PHONE = Regex("""[+\d][\d\s\-().]*""")

    /** Same rule as wacr cli.phone_or_self: digits / +E.164 (8+ digits) or self. Chat titles are refused. */
    fun parse(contact: String?): Target {
        val c = (contact ?: "").trim()
        if (c.lowercase() in setOf("self", "me", "--self")) return Target.Self
        val digits = c.filter { it.isDigit() }
        if (PHONE.matches(c) && digits.length >= 8) return Target.Number(digits)
        throw TargetError(
            "title_not_supported",
            "phone-app transport resolves phone numbers (digits, +E.164) or 'self', not chat titles",
        )
    }

    /** Empty allowlist means any number. Self is always allowed. */
    fun allowed(t: Target, allow: Collection<String>): Boolean {
        if (t is Target.Self) return true
        val list = allow.map { a -> a.filter { it.isDigit() } }.filter { it.isNotEmpty() }
        if (list.isEmpty()) return true
        val d = (t as Target.Number).digits
        return list.any { it == d }
    }

    /**
     * Forward destinations: self is always fine, any number must be on a non-empty allowlist.
     * An empty allowlist does NOT mean "anyone" here, because forwarding moves content to a third party.
     */
    fun allowedStrict(t: Target, allow: Collection<String>): Boolean {
        if (t is Target.Self) return true
        val list = allow.map { a -> a.filter { it.isDigit() } }.filter { it.isNotEmpty() }
        return list.isNotEmpty() && list.any { it == (t as Target.Number).digits }
    }

    /**
     * Allowlist for a notification reply. Empty allowlist = any chat.
     * When a list is set, the chat's "who" must resolve to one of those numbers (exact digits).
     * A name with no digits is refused: we cannot prove it is an allowed number.
     */
    fun allowedReply(who: String?, allow: Collection<String>): Boolean {
        val list = allow.map { a -> a.filter { it.isDigit() } }.filter { it.isNotEmpty() }
        if (list.isEmpty()) return true
        val digits = (who ?: "").filter { it.isDigit() }
        if (digits.length < 8) return false
        return list.any { it == digits }
    }
}
