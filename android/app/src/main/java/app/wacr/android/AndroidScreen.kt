package app.wacr.android

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import app.wacr.core.ScreenProbe
import app.wacr.core.ScreenSnapshot

/** KeyguardManager.isKeyguardLocked and PowerManager.isInteractive. Missing services fail closed. */
class AndroidScreen(private val ctx: Context) : ScreenProbe {
    override fun read(): ScreenSnapshot {
        val pm = ctx.getSystemService(PowerManager::class.java)
        val km = ctx.getSystemService(KeyguardManager::class.java)
        val interactive = pm?.isInteractive ?: false
        val locked = km?.isKeyguardLocked ?: true
        return ScreenSnapshot(interactive, locked)
    }
}
