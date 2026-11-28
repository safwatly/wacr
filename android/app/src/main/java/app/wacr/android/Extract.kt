package app.wacr.android

import android.app.Notification
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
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
        )
    }

    fun replyAction(n: Notification): Notification.Action? =
        n.actions?.firstOrNull { a -> a.remoteInputs?.any { it.allowFreeFormInput } == true }
}
