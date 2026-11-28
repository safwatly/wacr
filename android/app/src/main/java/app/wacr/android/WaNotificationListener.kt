package app.wacr.android

import android.content.ComponentName
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import app.wacr.core.WA_PKGS

class WaNotificationListener : NotificationListenerService() {
    override fun onListenerConnected() {
        val r = Relay.get(this)
        r.listenerConnected = true
        // Record what is already in the shade as seen, so a reconnect does not replay old messages.
        try {
            activeNotifications?.filter { it.packageName in WA_PKGS }?.forEach { sbn ->
                r.onNotification(Extract.raw(sbn), Extract.replyAction(sbn.notification), seed = true)
            }
        } catch (e: Exception) {
            Log.w(Relay.TAG, "seed failed", e)
        }
    }

    override fun onListenerDisconnected() {
        Relay.get(this).listenerConnected = false
        requestRebind(ComponentName(this, WaNotificationListener::class.java))
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName !in WA_PKGS) return
        try {
            Relay.get(this).onNotification(Extract.raw(sbn), Extract.replyAction(sbn.notification))
        } catch (e: Exception) {
            Log.w(Relay.TAG, "notification handling failed", e)
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sbn.packageName in WA_PKGS) Relay.get(this).onRemoved(sbn.key)
    }
}
