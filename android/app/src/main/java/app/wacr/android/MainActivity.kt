package app.wacr.android

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Plain settings screen, no AppCompat. The API token is only ever shown here. */
class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var tokenView: TextView
    private val fields = LinkedHashMap<String, EditText>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val c = Relay.get(this).config
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }
        fun label(t: String) = col.addView(TextView(this).apply { text = t; setPadding(0, 18, 0, 0) })
        fun button(t: String, f: () -> Unit) = col.addView(Button(this).apply { text = t; setOnClickListener { f() } })
        fun field(key: String, hint: String, value: String, type: Int = InputType.TYPE_CLASS_TEXT) {
            label(hint)
            val e = EditText(this).apply { setText(value); inputType = type; isSingleLine = true }
            fields[key] = e
            col.addView(e)
        }

        col.addView(TextView(this).apply { text = "wacr: WhatsApp Android Control Relay"; textSize = 20f })
        status = TextView(this).apply { setPadding(0, 16, 0, 16) }
        col.addView(status)

        button("1. Grant notification access") { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
        button("2. Enable accessibility service") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        button("3. Allow phone state (call guard)") {
            val perms = mutableListOf(Manifest.permission.READ_PHONE_STATE)
            if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
            requestPermissions(perms.toTypedArray(), 1)
        }
        button("4. Battery: don't optimise wacr") {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
        button("App info (Android 13+: allow restricted settings)") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }

        val num = InputType.TYPE_CLASS_NUMBER
        field("webhook_url", "Webhook URL (empty = do not post)", c.webhookUrl, InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_CLASS_TEXT)
        field("webhook_key", "Webhook key", c.webhookKey, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        field("relay_url", "Command relay URL (empty = off). Phone dials out only. Use https if the host is public.", c.relayUrl, InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_CLASS_TEXT)
        field("bind_host", "API bind address (127.0.0.1 = this phone only; 0.0.0.0 = all interfaces)", c.bindHost)
        field("port", "API port", c.port.toString(), num)
        field("min_send_gap_s", "Minimum seconds between sends (>= 10)", c.minSendGapS.toString(), num)
        field("daily_cap", "Max sends per day", c.dailyCap.toString(), num)
        field("allowed_targets", "Allowed numbers, comma separated (empty = any)", c.allowedTargets.joinToString(","))
        field("denylist", "Chats the webhook ignores, comma separated", c.denylist.joinToString(","))
        field("self_number", "Your own number (for contact 'self')", c.selfNumber, InputType.TYPE_CLASS_PHONE)
        field("wa_package", "WhatsApp package (com.whatsapp or com.whatsapp.w4b)", c.waPackage)

        button("Save and (re)start relay") { save(); RelayService.start(this, restart = true); refresh() }

        tokenView = TextView(this).apply { setTextIsSelectable(true); visibility = View.GONE; setPadding(0, 16, 0, 16) }
        button("Show / hide API token") {
            tokenView.text = "Authorization: Bearer ${Relay.get(this).config.token}"
            tokenView.visibility = if (tokenView.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        button("New API token") {
            Relay.get(this).config.regenerateToken()
            tokenView.text = "Authorization: Bearer ${Relay.get(this).config.token}"
        }
        col.addView(tokenView)

        setContentView(ScrollView(this).apply { addView(col) })
        RelayService.start(this)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun save() {
        val c = Relay.get(this).config
        fun v(k: String) = fields[k]?.text?.toString()?.trim().orEmpty()
        c.webhookUrl = v("webhook_url")
        c.webhookKey = v("webhook_key")
        c.relayUrl = v("relay_url")
        c.bindHost = v("bind_host")
        v("port").toIntOrNull()?.let { c.port = it }
        v("min_send_gap_s").toLongOrNull()?.let { c.minSendGapS = it }
        v("daily_cap").toIntOrNull()?.let { c.dailyCap = it }
        c.allowedTargets = v("allowed_targets").split(',').map { it.trim() }.filter { it.isNotEmpty() }
        c.denylist = v("denylist").split(',').map { it.trim() }.filter { it.isNotEmpty() }
        c.selfNumber = v("self_number")
        c.waPackage = v("wa_package")
    }

    private fun refresh() {
        val r = Relay.get(this)
        val busy = r.guard.busyReason()
        status.text = buildString {
            appendLine("Notification access: " + yn(AndroidBackend.notificationAccess(this@MainActivity)))
            appendLine("Listener connected: " + yn(r.listenerConnected))
            appendLine("Accessibility service: " + yn(WaAccessibilityService.instance != null))
            appendLine("Call guard: " + (busy ?: "idle"))
            appendLine("API: http://${r.config.bindHost}:${r.config.port}" + (RelayService.lastServerError?.let { "  error: $it" } ?: ""))
            appendLine("Webhook queue: ${r.queue.size()}  last: ${r.lastWebhookStatus}")
            val relay = if (r.config.relayUrl.isEmpty()) "off" else "on"
            appendLine("Command relay: $relay ${RelayService.commandStatus}".trimEnd())
        }
    }

    private fun yn(b: Boolean) = if (b) "yes" else "NO"
}
