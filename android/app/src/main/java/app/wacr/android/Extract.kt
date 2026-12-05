package app.wacr.android

import android.app.Notification
import android.os.Build
import android.os.Bundle
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import app.wacr.core.IdentityHints
import app.wacr.core.RawMessage
import app.wacr.core.RawNotification

/** StatusBarNotification -> plain RawNotification, plus the RemoteInput reply action if there is one. */
object Extract {
    fun raw(sbn: StatusBarNotification): RawNotification {
        val n = sbn.notification
        val ex = n.extras
        val style = try {
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)
        } catch (_: Exception) {
            null
        }
        val template = ex?.getString(Notification.EXTRA_TEMPLATE).orEmpty()
        val msgs = style?.messages?.map {
            RawMessage(it.person?.name?.toString().orEmpty(), it.text?.toString().orEmpty(), it.timestamp)
        } ?: emptyList()
        return RawNotification(
            pkg = sbn.packageName,
            key = sbn.key,
            postTime = sbn.postTime,
            title = ex?.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
            text = ex?.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
            conversationTitle = style?.conversationTitle?.toString()
                ?: ex?.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString(),
            isGroup = style?.isGroupConversation ?: ex?.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION) ?: false,
            isGroupSummary = (n.flags and Notification.FLAG_GROUP_SUMMARY) != 0,
            hasMessagingStyle = style != null || template.contains("MessagingStyle"),
            messages = msgs,
            hasReplyAction = replyAction(n) != null,
            hints = hints(n, style),
        )
    }

    /**
     * Conversation identity the notification actually carries: MessagingStyle person `tel:` / key,
     * the shortcut id, and string extras (where a conversation jid sometimes lives). The device
     * user on the style is "me" and is not included.
     */
    private fun hints(n: Notification, style: NotificationCompat.MessagingStyle?): IdentityHints {
        val uris = ArrayList<String>()
        val keys = ArrayList<String>()
        style?.messages?.forEach { m ->
            m.person?.uri?.let { uris.add(it) }
            m.person?.key?.let { keys.add(it) }
        }
        val extras = ArrayList<String>()
        val ex = n.extras
        if (ex != null) {
            for (k in ex.keySet()) {
                @Suppress("DEPRECATION")
                when (val v = ex.get(k)) {
                    is CharSequence -> extras.add(v.toString())
                    is Bundle -> stringsIn(v, extras)
                }
            }
            people(ex).forEach { p ->
                p.uri?.let { uris.add(it) }
                p.key?.let { keys.add(it) }
            }
        }
        return IdentityHints(uris, keys, n.shortcutId, extras)
    }

    private fun stringsIn(b: Bundle, out: MutableList<String>) {
        for (k in b.keySet()) {
            @Suppress("DEPRECATION")
            when (val v = b.get(k)) {
                is CharSequence -> out.add(v.toString())
                is Bundle -> stringsIn(v, out)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun people(ex: Bundle): List<android.app.Person> {
        if (Build.VERSION.SDK_INT < 28) return emptyList()
        return try {
            ex.getParcelableArrayList(Notification.EXTRA_PEOPLE_LIST) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun replyAction(n: Notification): Notification.Action? =
        n.actions?.firstOrNull { a -> a.remoteInputs?.any { it.allowFreeFormInput } == true }
}
