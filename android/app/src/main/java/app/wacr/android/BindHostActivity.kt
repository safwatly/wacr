package app.wacr.android

import android.app.Activity
import android.os.Bundle
import app.wacr.core.BindHosts

/**
 * Non-exported helper so the owner (or adb shell) can set the API bind address without the settings
 * UI. Other apps cannot start this activity. Hostnames are refused.
 *
 *   adb shell am start -n app.wacr/.android.BindHostActivity --es bind_host 127.0.0.1
 */
class BindHostActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        intent.getStringExtra("bind_host")?.let { raw ->
            if (BindHosts.isAllowed(raw)) {
                Relay.get(this).config.bindHost = raw.trim()
                RelayService.start(this, restart = true)
            }
        }
        finish()
    }
}
