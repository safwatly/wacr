package app.wacr.android

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Plain settings screen, no AppCompat. The API token is only ever shown here. */
class MainActivity : Activity() {
    private lateinit var status: LinearLayout
    private lateinit var tokenView: TextView
    private lateinit var savedNote: TextView
    private lateinit var replacedNote: TextView
    private val fields = LinkedHashMap<String, EditText>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val c = Relay.get(this).config
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        fun widthMatch() = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )

        fun buttonParams() = widthMatch().apply { topMargin = dp(6) }

        fun section(title: String, first: Boolean = false) {
            col.addView(TextView(this).apply {
                text = title
                setTypeface(typeface, Typeface.BOLD)
                textSize = 14f
                setPadding(0, if (first) 0 else dp(18), 0, dp(4))
            }, widthMatch())
        }

        fun label(t: String) {
            col.addView(TextView(this).apply {
                text = t
                setPadding(0, dp(10), 0, 0)
            }, widthMatch())
        }

        fun button(t: String, f: () -> Unit) {
            col.addView(Button(this).apply {
                text = t
                isAllCaps = false
                setOnClickListener { f() }
            }, buttonParams())
        }

        fun field(key: String, hint: String, value: String, type: Int = InputType.TYPE_CLASS_TEXT) {
            label(hint)
            val e = EditText(this).apply {
                setText(value)
                inputType = type
                isSingleLine = true
            }
            fields[key] = e
            col.addView(e, widthMatch())
        }

        section("Status", first = true)
        status = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(status, widthMatch())

        section("Permissions")
        button("Allow notification access") { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
        button("Enable accessibility service") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        button("Allow phone state") {
            val perms = mutableListOf(Manifest.permission.READ_PHONE_STATE)
            if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
            requestPermissions(perms.toTypedArray(), 1)
        }
        button("Don\u2019t optimise battery") {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
        button("Open app info") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }

        section("Settings")
        val num = InputType.TYPE_CLASS_NUMBER
        field("webhook_url", "Webhook URL (empty = do not post)", c.webhookUrl, InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_CLASS_TEXT)
        field("webhook_key", "Webhook key (secret)", c.webhookKey, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        field("bind_host", "API bind address (127.0.0.1 = this phone only; 0.0.0.0 = all interfaces)", c.bindHost)
        field("port", "API port", c.port.toString(), num)
        field("min_send_gap_s", "Minimum seconds between sends (>= 10)", c.minSendGapS.toString(), num)
        field("daily_cap", "Max sends per day", c.dailyCap.toString(), num)
        field("allowed_targets", "Allowed numbers, comma separated (empty = any)", c.allowedTargets.joinToString(","))
        field("denylist", "Chats the webhook ignores, comma separated", c.denylist.joinToString(","))
        field("self_number", "Your own number (for contact 'self')", c.selfNumber, InputType.TYPE_CLASS_PHONE)
        field("wa_package", "WhatsApp package (com.whatsapp or com.whatsapp.w4b)", c.waPackage)

        savedNote = TextView(this).apply {
            visibility = View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        button("Save and restart") {
            save()
            RelayService.start(this, restart = true)
            refresh()
            savedNote.text = "Saved. Relay restarted."
            savedNote.visibility = View.VISIBLE
        }
        col.addView(savedNote, widthMatch())

        section("Token")
        col.addView(TextView(this).apply {
            text = "The token is shown only on this screen. Replacing it invalidates the old one."
            setPadding(0, dp(4), 0, dp(4))
        }, widthMatch())
        val tokenButton = Button(this).apply {
            text = "Show API token"
            isAllCaps = false
            setOnClickListener {
                val show = tokenView.visibility != View.VISIBLE
                tokenView.text = "Authorization: Bearer ${Relay.get(this@MainActivity).config.token}"
                tokenView.visibility = if (show) View.VISIBLE else View.GONE
                this@apply.text = if (show) "Hide API token" else "Show API token"
                if (show) {
                    replacedNote.text = ""
                    replacedNote.visibility = View.GONE
                }
            }
        }
        col.addView(tokenButton, buttonParams())
        tokenView = TextView(this).apply {
            setTextIsSelectable(true)
            typeface = Typeface.MONOSPACE
            visibility = View.GONE
            setPadding(0, dp(8), 0, dp(8))
        }
        col.addView(tokenView, widthMatch())
        replacedNote = TextView(this).apply {
            visibility = View.GONE
            setPadding(0, dp(4), 0, dp(4))
        }
        col.addView(replacedNote, widthMatch())
        button("Replace API token") {
            Relay.get(this).config.regenerateToken()
            tokenView.text = "Authorization: Bearer ${Relay.get(this).config.token}"
            if (tokenView.visibility != View.VISIBLE) {
                replacedNote.text = "Token replaced. Show it to copy the new value."
                replacedNote.visibility = View.VISIBLE
            }
        }

        setContentView(ScrollView(this).apply {
            addView(
                col,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        })
        RelayService.start(this)
    }

    override fun onResume() {
        super.onResume()
        savedNote.text = ""
        savedNote.visibility = View.GONE
        refresh()
    }

    private fun save() {
        val c = Relay.get(this).config
        fun v(k: String) = fields[k]?.text?.toString()?.trim().orEmpty()
        c.webhookUrl = v("webhook_url")
        c.webhookKey = v("webhook_key")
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
        val notif = AndroidBackend.notificationAccess(this)
        val listener = r.listenerConnected
        val a11y = WaAccessibilityService.instance != null
        val serverError = RelayService.lastServerError
        val ready = notif && listener && a11y && busy == null && serverError == null

        status.removeAllViews()
        status.addView(TextView(this).apply {
            text = if (ready) "Relay ready" else "Relay blocked"
            setTypeface(typeface, Typeface.BOLD)
            textSize = 18f
            setPadding(0, dp(2), 0, dp(8))
        }, widthMatch())
        fact("Notification access", if (notif) "On" else "Off", stateColor(notif))
        fact("Listener connected", if (listener) "On" else "Off", stateColor(listener))
        fact("Accessibility service", if (a11y) "On" else "Off", stateColor(a11y))
        fact("Call guard", callGuardText(busy), if (busy == null) null else offColor())
        fact("API", "http://${r.config.bindHost}:${r.config.port}", null)
        if (serverError != null) fact("API error", serverError, offColor())
        fact("Queue", "${r.queue.size()} waiting", null)
        val last = webhookText(r.lastWebhookStatus)
        val lastColor = if (last.startsWith("Failed:") || last.startsWith("Not posting:")) offColor() else null
        fact("Last post", last, lastColor)
        val next = when {
            !notif -> "Next: allow notification access"
            !a11y -> "Next: enable accessibility service"
            busy == "no_read_phone_state_permission" -> "Next: allow phone state"
            else -> null
        }
        if (next != null) {
            status.addView(TextView(this).apply {
                text = next
                setPadding(0, dp(8), 0, 0)
            }, widthMatch())
        }
    }

    /** View mapping only. busyReason() itself is unchanged. */
    private fun callGuardText(busy: String?): String = when {
        busy == null -> "Idle"
        busy == "no_read_phone_state_permission" -> "Blocked: phone permission is off"
        busy == "call_state_unreadable" -> "Blocked: call state unreadable"
        busy.startsWith("call_state=") -> "Blocked: call in progress"
        busy.startsWith("audio_mode=") -> "Blocked: audio call in progress"
        else -> "Blocked: $busy"
    }

    /** View mapping only. lastWebhookStatus itself is unchanged. */
    private fun webhookText(status: String): String = when (status) {
        "never" -> "No post yet"
        "missing webhook url or key" -> "Not posting: URL or key empty"
        "webhook url must be http or https" -> "Not posting: URL must be http or https"
        else -> if (status.startsWith("fail:")) "Failed:" + status.removePrefix("fail:") else status
    }

    private fun fact(label: String, value: String, valueColor: Int?) {
        val raw = "$label  $value"
        val span = SpannableString(raw)
        val start = raw.length - value.length
        span.setSpan(StyleSpan(Typeface.BOLD), start, raw.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (valueColor != null) {
            span.setSpan(ForegroundColorSpan(valueColor), start, raw.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        status.addView(TextView(this).apply {
            text = span
            setPadding(0, dp(2), 0, dp(2))
        }, widthMatch())
    }

    private fun stateColor(on: Boolean) = if (on) onColor() else offColor()

    private fun onColor() = getColor(android.R.color.holo_green_dark)

    private fun offColor() = getColor(android.R.color.holo_red_dark)

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun widthMatch() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
    )
}
