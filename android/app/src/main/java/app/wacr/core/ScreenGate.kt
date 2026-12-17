package app.wacr.core

/** What the phone reports about the lock screen and the display. */
data class ScreenSnapshot(val interactive: Boolean, val keyguardLocked: Boolean)

fun interface ScreenProbe {
    fun read(): ScreenSnapshot
}

/** Result of asking the user to unlock. [waitedS] is time spent waiting, which is not a send. */
data class UnlockWait(val unlocked: Boolean, val waitedS: Int)

/**
 * Block until the screen is interactive and the keyguard is down, or [timeoutS] elapses.
 * [phrase] is the rest of "wacr needs the phone unlocked to …". A timeout of 0 returns immediately.
 */
fun interface UnlockWaiter {
    fun await(phrase: String, timeoutS: Int): UnlockWait
}

/**
 * Up-front refusal for any action that would open WhatsApp. An asleep display is reported before
 * the keyguard, because the screen has to come on before anyone can unlock it.
 */
object ScreenGate {
    const val BACKGROUND_HINT =
        "WhatsApp never reached the foreground. On MIUI, allow \"Display pop-up windows while running in the background\" for wacr."

    fun blockReason(interactive: Boolean, keyguardLocked: Boolean): String? = when {
        !interactive -> "screen_off"
        keyguardLocked -> "screen_locked"
        else -> null
    }

    fun blockReason(s: ScreenSnapshot): String? = blockReason(s.interactive, s.keyguardLocked)
}
