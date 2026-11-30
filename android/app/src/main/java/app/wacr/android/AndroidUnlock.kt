package app.wacr.android

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import app.wacr.core.ScreenGate
import app.wacr.core.ScreenProbe
import app.wacr.core.UnlockWait
import app.wacr.core.UnlockWaiter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Posts a lock-screen notification and waits until the display is on and the keyguard is down.
 * ACTION_USER_PRESENT wakes the wait; KeyguardManager / PowerManager are polled either way.
 */
class AndroidUnlockWaiter(private val ctx: Context, private val screen: ScreenProbe) : UnlockWaiter {
    override fun await(phrase: String, timeoutS: Int): UnlockWait {
        if (timeoutS <= 0) return UnlockWait(false, 0)
        if (ScreenGate.blockReason(screen.read()) == null) return UnlockWait(true, 0)
        val note = UnlockNote(ctx)
        note.show(phrase)
        val start = SystemClock.elapsedRealtime()
        val deadline = start + timeoutS * 1000L
        val present = CountDownLatch(1)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                present.countDown()
            }
        }
        try {
            val filter = IntentFilter(Intent.ACTION_USER_PRESENT)
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                ctx.registerReceiver(receiver, filter)
            }
            while (SystemClock.elapsedRealtime() < deadline) {
                if (ScreenGate.blockReason(screen.read()) == null) return UnlockWait(true, elapsed(start))
                val left = deadline - SystemClock.elapsedRealtime()
                if (left <= 0) break
                present.await(left.coerceAtMost(400), TimeUnit.MILLISECONDS)
            }
            val clear = ScreenGate.blockReason(screen.read()) == null
            return UnlockWait(clear, elapsed(start).coerceAtMost(timeoutS))
        } finally {
            try {
                ctx.unregisterReceiver(receiver)
            } catch (_: Exception) {
            }
            note.cancel()
        }
    }

    private fun elapsed(start: Long): Int =
        ((SystemClock.elapsedRealtime() - start) / 1000L).toInt().coerceAtLeast(0)
}

/** High-priority, lock-screen-visible prompt. Cancelled when the wait ends. */
private class UnlockNote(private val ctx: Context) {
    private val nm = ctx.getSystemService(NotificationManager::class.java)

    fun show(phrase: String) {
        val channel = NotificationChannel(CHANNEL, "wacr needs unlock", NotificationManager.IMPORTANCE_HIGH)
        channel.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        channel.description = "Shown when wacr is waiting for the phone to be unlocked"
        nm.createNotificationChannel(channel)
        val open = Intent(ctx, UnlockPromptActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(
            ctx,
            0,
            open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val text = "wacr needs the phone unlocked to $phrase"
        val n = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(text)
            .setContentText(text)
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .setFullScreenIntent(pi, true)
            .build()
        nm.notify(ID, n)
    }

    fun cancel() {
        nm.cancel(ID)
    }

    companion object {
        const val CHANNEL = "wacr-unlock"
        const val ID = 7
    }
}

/** Turns the screen on for the unlock prompt when a full-screen intent is allowed. Does not stay open. */
class UnlockPromptActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
            )
        }
        finish()
    }
}
