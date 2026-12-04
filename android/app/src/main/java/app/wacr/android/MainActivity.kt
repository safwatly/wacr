package app.wacr.android

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Rect
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import app.wacr.R
import com.google.android.material.button.MaterialButton

/**
 * Screenshot tests set this before launch. Null means [MainActivity] reads notification
 * access, the listener, the accessibility service, busyReason(), lastServerError, the
 * queue, and lastWebhookStatus from the same live sources as before.
 */
data class StatusOverride(
    val notificationAccess: Boolean,
    val listenerConnected: Boolean,
    val accessibilityRunning: Boolean,
    val busyReason: String?,
    val serverError: String?,
    val queueSize: Int,
    val lastWebhookStatus: String,
)

/** Settings screen. The API token is only ever shown here. */
class MainActivity : Activity() {
    private lateinit var verdict: TextView
    private lateinit var verdictChip: TextView
    private lateinit var reason: TextView
    private lateinit var factCallGuard: TextView
    private lateinit var factApi: TextView
    private lateinit var factApiErrorRule: View
    private lateinit var factApiErrorRow: View
    private lateinit var factApiError: TextView
    private lateinit var factQueue: TextView
    private lateinit var factLast: TextView
    private lateinit var headerAction: MaterialButton
    private lateinit var saveButton: MaterialButton
    private lateinit var savedNote: TextView
    private lateinit var chipNotification: TextView
    private lateinit var supportNotification: TextView
    private lateinit var chipListener: TextView
    private lateinit var supportListener: TextView
    private lateinit var chipAccessibility: TextView
    private lateinit var supportAccessibility: TextView
    private lateinit var chipPhone: TextView
    private lateinit var supportPhone: TextView
    private lateinit var advancedBody: View
    private lateinit var advancedSummary: TextView
    private lateinit var advancedChevron: ImageView
    private lateinit var tokenBlock: TextView
    private lateinit var tokenShow: TextView
    private lateinit var tokenReplaced: TextView
    private val fields = LinkedHashMap<String, EditText>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupWindow()
        setContentView(R.layout.activity_main)
        bindViews()
        loadFields()
        applyTypography(findViewById(R.id.page_column))
        wireActions()
        setupInsets()
        if (savedInstanceState?.getBoolean(STATE_ADVANCED) == true) setAdvancedOpen(true)
        updateAdvancedSummary()
        RelayService.start(this)
    }

    override fun onResume() {
        super.onResume()
        savedNote.text = ""
        savedNote.visibility = View.GONE
        refresh()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_ADVANCED, advancedBody.visibility == View.VISIBLE)
    }

    private fun setupWindow() {
        window.statusBarColor = getColor(R.color.paper)
        window.navigationBarColor = getColor(R.color.paper)
        if (Build.VERSION.SDK_INT >= 29) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
    }

    private fun setupInsets() {
        val page = findViewById<View>(R.id.page)
        ViewCompat.setOnApplyWindowInsetsListener(page) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(
                bars.left + dp(20),
                bars.top + dp(20),
                bars.right + dp(20),
                maxOf(bars.bottom, ime.bottom) + dp(20),
            )
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(page)
    }

    private fun bindViews() {
        verdict = findViewById(R.id.verdict)
        verdictChip = findViewById(R.id.verdict_chip)
        reason = findViewById(R.id.reason)
        factCallGuard = findViewById(R.id.fact_call_guard)
        factApi = findViewById(R.id.fact_api)
        factApiErrorRule = findViewById(R.id.fact_api_error_rule)
        factApiErrorRow = findViewById(R.id.fact_api_error_row)
        factApiError = findViewById(R.id.fact_api_error)
        factQueue = findViewById(R.id.fact_queue)
        factLast = findViewById(R.id.fact_last)
        headerAction = findViewById(R.id.header_action)
        saveButton = findViewById(R.id.save_button)
        savedNote = findViewById(R.id.saved_note)
        chipNotification = findViewById(R.id.chip_notification)
        supportNotification = findViewById(R.id.support_notification)
        chipListener = findViewById(R.id.chip_listener)
        supportListener = findViewById(R.id.support_listener)
        chipAccessibility = findViewById(R.id.chip_accessibility)
        supportAccessibility = findViewById(R.id.support_accessibility)
        chipPhone = findViewById(R.id.chip_phone)
        supportPhone = findViewById(R.id.support_phone)
        advancedBody = findViewById(R.id.advanced_body)
        advancedSummary = findViewById(R.id.advanced_summary)
        advancedChevron = findViewById(R.id.advanced_chevron)
        tokenBlock = findViewById(R.id.token_block)
        tokenShow = findViewById(R.id.token_show)
        tokenReplaced = findViewById(R.id.token_replaced)
    }

    private fun loadFields() {
        val c = Relay.get(this).config
        val text = InputType.TYPE_CLASS_TEXT
        val num = InputType.TYPE_CLASS_NUMBER
        // Command relay URL slot: wire relay_url under webhook_key when Config.relayUrl exists.
        bindField("webhook_url", R.id.field_webhook_url, c.webhookUrl, InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_CLASS_TEXT)
        bindField("webhook_key", R.id.field_webhook_key, c.webhookKey, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        bindField("bind_host", R.id.field_bind_host, c.bindHost, text)
        bindField("port", R.id.field_port, c.port.toString(), num)
        bindField("min_send_gap_s", R.id.field_min_send_gap_s, c.minSendGapS.toString(), num)
        bindField("daily_cap", R.id.field_daily_cap, c.dailyCap.toString(), num)
        bindField("allowed_targets", R.id.field_allowed_targets, c.allowedTargets.joinToString(","), text)
        bindField("denylist", R.id.field_denylist, c.denylist.joinToString(","), text)
        bindField("self_number", R.id.field_self_number, c.selfNumber, InputType.TYPE_CLASS_PHONE)
        bindField("wa_package", R.id.field_wa_package, c.waPackage, text)
        val watch = summaryWatcher
        for (key in listOf("bind_host", "port", "min_send_gap_s", "daily_cap", "wa_package")) {
            fields[key]?.addTextChangedListener(watch)
        }
    }

    private fun bindField(key: String, id: Int, value: String, type: Int) {
        val e = findViewById<EditText>(id)
        e.inputType = type
        e.isSingleLine = true
        e.setText(value)
        e.backgroundTintList = null
        e.setPadding(dp(14), dp(8), dp(14), dp(8))
        e.setTextColor(getColor(R.color.ink))
        fields[key] = e
    }

    private fun wireActions() {
        findViewById<View>(R.id.row_notification).setOnClickListener { openNotificationAccess() }
        findViewById<View>(R.id.row_listener).setOnClickListener { openNotificationAccess() }
        findViewById<View>(R.id.row_accessibility).setOnClickListener { openAccessibility() }
        findViewById<View>(R.id.row_phone).setOnClickListener { requestPhoneState() }
        findViewById<View>(R.id.row_battery).setOnClickListener {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
        findViewById<View>(R.id.row_app_info).setOnClickListener {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
        findViewById<View>(R.id.advanced_header).setOnClickListener { toggleAdvanced() }
        saveButton.setOnClickListener {
            save()
            RelayService.start(this, restart = true)
            refresh()
            savedNote.text = getString(R.string.saved_note)
            savedNote.visibility = View.VISIBLE
        }
        tokenBlock.transformationMethod = BearerWrap()
        tokenShow.setOnClickListener {
            val show = tokenBlock.visibility != View.VISIBLE
            tokenBlock.text = getString(R.string.bearer, Relay.get(this).config.token)
            tokenBlock.visibility = if (show) View.VISIBLE else View.GONE
            tokenShow.text = getString(if (show) R.string.hide_token else R.string.show_token)
            if (show) {
                tokenReplaced.text = ""
                tokenReplaced.visibility = View.GONE
            }
        }
        findViewById<View>(R.id.token_replace).setOnClickListener {
            Relay.get(this).config.regenerateToken()
            tokenBlock.text = getString(R.string.bearer, Relay.get(this).config.token)
            if (tokenBlock.visibility != View.VISIBLE) {
                tokenReplaced.text = getString(R.string.token_replaced)
                tokenReplaced.visibility = View.VISIBLE
            }
        }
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
        val o = statusOverride
        val r = Relay.get(this)
        val busy = if (o != null) o.busyReason else r.guard.busyReason()
        val notif = if (o != null) o.notificationAccess else AndroidBackend.notificationAccess(this)
        val listener = if (o != null) o.listenerConnected else r.listenerConnected
        val a11y = if (o != null) o.accessibilityRunning else WaAccessibilityService.instance != null
        val serverError = if (o != null) o.serverError else RelayService.lastServerError
        val queueSize = if (o != null) o.queueSize else r.queue.size()
        val lastStatus = if (o != null) o.lastWebhookStatus else r.lastWebhookStatus
        val ready = notif && listener && a11y && busy == null && serverError == null
        val host = r.config.bindHost
        val port = r.config.port

        verdict.text = getString(if (ready) R.string.verdict_ready else R.string.verdict_blocked)
        verdictChip.setChip(
            if (ready) ChipTone.READY else ChipTone.BLOCKED,
            getString(if (ready) R.string.chip_ready else R.string.chip_blocked),
        )
        reason.text = when {
            !notif -> getString(R.string.reason_notification)
            !a11y -> getString(R.string.reason_accessibility)
            busy == "no_read_phone_state_permission" -> getString(R.string.reason_phone)
            serverError != null -> serverError
            busy != null -> callGuardPaint(busy).text
            !listener -> getString(R.string.reason_listener)
            else -> getString(R.string.reason_listening, host, port)
        }

        val guard = callGuardPaint(busy)
        factCallGuard.text = guard.text
        factCallGuard.setTextColor(guard.color)
        factApi.text = getString(R.string.api_value, host, port)
        factApi.setTextColor(getColor(R.color.ink))
        if (serverError != null) {
            factApiErrorRule.visibility = View.VISIBLE
            factApiErrorRow.visibility = View.VISIBLE
            factApiError.text = serverError
            factApiError.setTextColor(getColor(R.color.blocked_text))
        } else {
            factApiErrorRule.visibility = View.GONE
            factApiErrorRow.visibility = View.GONE
        }
        factQueue.text = getString(R.string.queue_waiting, queueSize)
        factQueue.setTextColor(getColor(R.color.ink))
        val last = webhookPaint(lastStatus)
        factLast.text = last.text
        factLast.setTextColor(last.color)

        when {
            !notif -> showHeader(R.string.action_notification) { openNotificationAccess() }
            !a11y -> showHeader(R.string.action_accessibility) { openAccessibility() }
            busy == "no_read_phone_state_permission" -> showHeader(R.string.action_phone) { requestPhoneState() }
            else -> {
                headerAction.visibility = View.GONE
                applyRole(saveButton, filled = true)
            }
        }

        bindToggle(
            chipNotification,
            supportNotification,
            notif,
            R.string.support_notification_on,
            R.string.support_notification_off,
        )
        chipListener.setChip(
            if (listener) ChipTone.READY else ChipTone.BLOCKED,
            getString(if (listener) R.string.chip_on else R.string.chip_off),
        )
        supportListener.text = when {
            listener -> getString(R.string.support_listener_on)
            !notif -> getString(R.string.support_listener_off)
            else -> getString(R.string.support_listener_stuck)
        }
        bindToggle(
            chipAccessibility,
            supportAccessibility,
            a11y,
            R.string.support_a11y_on,
            R.string.support_a11y_off,
        )
        val phoneOff = busy == "no_read_phone_state_permission"
        chipPhone.setChip(
            if (phoneOff) ChipTone.BLOCKED else ChipTone.READY,
            getString(if (phoneOff) R.string.chip_off else R.string.chip_on),
        )
        supportPhone.text = getString(if (phoneOff) R.string.support_phone_off else R.string.support_phone_on)
        updateAdvancedSummary()
    }

    /** View mapping only. busyReason() itself is unchanged. */
    private fun callGuardPaint(busy: String?): Painted = when {
        busy == null -> Painted(getString(R.string.guard_idle), getColor(R.color.ink))
        busy == "no_read_phone_state_permission" -> Painted(getString(R.string.guard_phone), getColor(R.color.blocked_text))
        busy == "call_state_unreadable" -> Painted(getString(R.string.guard_unreadable), getColor(R.color.blocked_text))
        busy.startsWith("call_state=") -> Painted(getString(R.string.guard_call), getColor(R.color.warn_text))
        busy.startsWith("audio_mode=") -> Painted(getString(R.string.guard_audio), getColor(R.color.warn_text))
        else -> Painted("Blocked: $busy", getColor(R.color.blocked_text))
    }

    /** View mapping only. lastWebhookStatus itself is unchanged. */
    private fun webhookPaint(status: String): Painted = when (status) {
        "never" -> Painted(getString(R.string.last_never), getColor(R.color.muted))
        "missing webhook url or key" -> Painted(getString(R.string.last_missing), getColor(R.color.blocked_text))
        "webhook url must be http or https" -> Painted(getString(R.string.last_scheme), getColor(R.color.blocked_text))
        else -> if (status.startsWith("fail:")) {
            Painted("Failed:" + status.removePrefix("fail:"), getColor(R.color.blocked_text))
        } else {
            Painted(status, getColor(R.color.ink))
        }
    }

    private fun showHeader(label: Int, click: () -> Unit) {
        headerAction.visibility = View.VISIBLE
        headerAction.setText(label)
        headerAction.setOnClickListener { click() }
        applyRole(headerAction, filled = true)
        applyRole(saveButton, filled = false)
    }

    private fun bindToggle(chip: TextView, support: TextView, on: Boolean, onText: Int, offText: Int) {
        chip.setChip(
            if (on) ChipTone.READY else ChipTone.BLOCKED,
            getString(if (on) R.string.chip_on else R.string.chip_off),
        )
        support.text = getString(if (on) onText else offText)
    }

    private fun applyRole(button: MaterialButton, filled: Boolean) {
        button.elevation = 0f
        button.stateListAnimator = null
        button.isAllCaps = false
        button.letterSpacing = 0f
        button.cornerRadius = dp(24)
        button.insetTop = 0
        button.insetBottom = 0
        button.minHeight = dp(48)
        button.minimumHeight = dp(48)
        button.iconPadding = 0
        if (filled) {
            button.backgroundTintList = ColorStateList.valueOf(getColor(R.color.ink))
            button.setTextColor(getColor(R.color.white))
            button.strokeWidth = 0
            button.rippleColor = ColorStateList.valueOf(0x33FFFFFF)
            button.typeface = face(500, legacyBold = true)
        } else {
            button.backgroundTintList = ColorStateList.valueOf(getColor(R.color.white))
            button.setTextColor(getColor(R.color.ink))
            button.strokeWidth = dp(1)
            button.strokeColor = ColorStateList.valueOf(getColor(R.color.hairline))
            button.rippleColor = ColorStateList.valueOf(getColor(R.color.ripple_ink))
            button.typeface = face(500)
        }
    }

    private fun TextView.setChip(tone: ChipTone, label: String) {
        val (bg, fg) = when (tone) {
            ChipTone.READY -> R.drawable.bg_chip_ready to R.color.ready_text
            ChipTone.BLOCKED -> R.drawable.bg_chip_blocked to R.color.blocked_text
            ChipTone.WARN -> R.drawable.bg_chip_warn to R.color.warn_text
        }
        text = label
        setBackgroundResource(bg)
        setTextColor(getColor(fg))
        typeface = face(600, legacyBold = true)
        letterSpacing = 0.06f
        gravity = Gravity.CENTER
        includeFontPadding = false
        val pad = dp(8)
        setPadding(pad, 0, pad, 0)
    }

    private fun openNotificationAccess() {
        startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
    }

    private fun openAccessibility() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    private fun requestPhoneState() {
        val perms = mutableListOf(Manifest.permission.READ_PHONE_STATE)
        if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
        requestPermissions(perms.toTypedArray(), 1)
    }

    private fun toggleAdvanced() {
        setAdvancedOpen(advancedBody.visibility != View.VISIBLE)
    }

    private fun setAdvancedOpen(open: Boolean) {
        advancedBody.visibility = if (open) View.VISIBLE else View.GONE
        advancedChevron.rotation = if (open) 90f else 0f
    }

    private fun updateAdvancedSummary() {
        fun t(k: String) = fields[k]?.text?.toString()?.trim().orEmpty()
        advancedSummary.text = getString(
            R.string.advanced_summary,
            t("bind_host"),
            t("port"),
            t("min_send_gap_s"),
            t("daily_cap"),
            t("wa_package"),
        )
    }

    private fun applyTypography(root: View) {
        if (root is EditText) {
            root.typeface = face(400)
            root.setTextColor(getColor(R.color.ink))
        } else if (root is TextView) {
            val sp = root.textSize / resources.displayMetrics.scaledDensity
            when {
                root.id == R.id.verdict -> {
                    root.typeface = face(600, legacyBold = true)
                    root.letterSpacing = -0.02f
                }
                root.id == R.id.token_block -> root.typeface = Typeface.MONOSPACE
                root.id in CHIP_IDS -> {
                    root.typeface = face(600, legacyBold = true)
                    root.letterSpacing = 0.06f
                }
                sp >= 17f -> root.typeface = face(600)
                sp >= 15f -> root.typeface = face(500)
                sp >= 12.5f -> root.typeface = face(400)
                else -> root.typeface = face(500)
            }
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) applyTypography(root.getChildAt(i))
        }
    }

    private fun face(weight: Int, legacyBold: Boolean = false): Typeface {
        return if (Build.VERSION.SDK_INT >= 28) {
            Typeface.create(Typeface.SANS_SERIF, weight, false)
        } else if (legacyBold) {
            Typeface.DEFAULT_BOLD
        } else {
            Typeface.SANS_SERIF
        }
    }

    private fun dp(v: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            v.toFloat(),
            resources.displayMetrics,
        ).toInt()
    }

    private val summaryWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) {
            updateAdvancedSummary()
        }
    }

    /** Display-only wraps. The raw text stays "Authorization: Bearer" plus the token, so a copy has no break characters. */
    private class BearerWrap : android.text.method.TransformationMethod {
        override fun getTransformation(source: CharSequence?, view: View?): CharSequence {
            val s = source?.toString() ?: return ""
            val marker = "Authorization: Bearer "
            if (!s.startsWith(marker)) return s
            val token = s.substring(marker.length)
            val out = StringBuilder("Authorization: Bearer\n")
            token.forEach { ch ->
                out.append(ch)
                out.append('\u200B')
            }
            return out
        }

        override fun onFocusChanged(
            view: View?,
            sourceText: CharSequence?,
            focused: Boolean,
            direction: Int,
            previouslyFocusedRect: Rect?,
        ) {}
    }

    private enum class ChipTone { READY, BLOCKED, WARN }

    private data class Painted(val text: String, val color: Int)

    companion object {
        private const val STATE_ADVANCED = "advanced_open"
        private val CHIP_IDS = intArrayOf(
            R.id.verdict_chip,
            R.id.chip_notification,
            R.id.chip_listener,
            R.id.chip_accessibility,
            R.id.chip_phone,
        ).toSet()

        @JvmField
        var statusOverride: StatusOverride? = null
    }
}
