package app.wacr.core

/** What the phone reports about the lock screen and the display. */
data class ScreenSnapshot(val interactive: Boolean, val keyguardLocked: Boolean)

fun interface ScreenProbe {
    fun read(): ScreenSnapshot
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
