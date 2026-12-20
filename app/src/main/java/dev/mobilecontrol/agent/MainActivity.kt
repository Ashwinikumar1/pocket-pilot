package dev.mobilecontrol.agent

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import dev.mobilecontrol.agent.cloud.AgentSessionService
import dev.mobilecontrol.agent.control.PhoneControlService
import dev.mobilecontrol.agent.mcp.LocalMcpServer

/**
 * Pocket Pilot home: one big button. Setup (phone control, cloud pairing, dev server)
 * lives in a collapsible Settings section, and a banner appears only when something is missing.
 * Built in code (no XML / AppCompat) to keep the app dependency-light.
 */
class MainActivity : Activity() {

    private lateinit var banner: TextView
    private lateinit var micButton: TextView
    private lateinit var statusText: TextView
    private lateinit var settingsPanel: LinearLayout
    private lateinit var settingsToggle: TextView
    private lateinit var cloudUrl: EditText
    private lateinit var cloudToken: EditText
    private lateinit var serverSwitch: Switch
    private lateinit var serverStatus: TextView
    private lateinit var tokenView: TextView
    private var tokenVisible = false
    private var pulse: ObjectAnimator? = null

    private val onServerToggle = CompoundButton.OnCheckedChangeListener { _, checked ->
        AppSettings.setServerEnabled(this, checked)
        PhoneControlService.instance?.applyServerSetting()
        refresh()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = BG
        window.navigationBarColor = BG

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(48), dp(24), dp(24))
            setBackgroundColor(BG)
        }

        root.addView(text("Pocket Pilot", 30f, Color.WHITE, bold = true))
        root.addView(text("Your phone, by voice", 15f, MUTED).apply { setPadding(0, dp(4), 0, dp(20)) })

        banner = text("", 14f, Color.WHITE).apply {
            background = rounded(WARN, dp(14).toFloat())
            setPadding(dp(16), dp(12), dp(16), dp(12))
            gravity = Gravity.CENTER
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }
        root.addView(banner, matchWidth().apply { bottomMargin = dp(16) })

        // Big round mic button
        val size = dp(200)
        micButton = text("🎙\nStart talking", 20f, Color.WHITE, bold = true).apply {
            gravity = Gravity.CENTER
            background = circle(ACCENT)
            elevation = dp(8).toFloat()
            setOnClickListener { toggleSession() }
        }
        val holder = FrameLayout(this).apply {
            addView(micButton, FrameLayout.LayoutParams(size, size, Gravity.CENTER))
        }
        root.addView(holder, LinearLayout.LayoutParams(dp(240), dp(240)).apply { topMargin = dp(16) })

        statusText = text(AgentSessionService.status, 16f, Color.WHITE).apply {
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(20), dp(8), dp(8))
            minLines = 3
        }
        root.addView(statusText, matchWidth())

        root.addView(text("Try: “Set an alarm for 7 AM” · “Open YouTube and search lo-fi”", 13f, MUTED)
            .apply { gravity = Gravity.CENTER; setPadding(0, dp(4), 0, dp(32)) }, matchWidth())

        settingsToggle = text("⚙  Settings", 14f, MUTED).apply {
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnClickListener { setSettingsVisible(settingsPanel.visibility != View.VISIBLE) }
        }
        root.addView(settingsToggle)
        settingsPanel = buildSettings()
        root.addView(settingsPanel, matchWidth())

        setContentView(ScrollView(this).apply {
            setBackgroundColor(BG)
            isFillViewport = true
            addView(root)
        })
        AgentSessionService.statusListener = { s -> runOnUiThread { statusText.text = s; refreshMic() } }
        setSettingsVisible(false)
    }

    private fun buildSettings(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(CARD, dp(18).toFloat())
        setPadding(dp(18), dp(16), dp(18), dp(16))

        addView(sectionTitle("Phone control"))
        addView(smallButton("Open Accessibility settings") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })

        addView(sectionTitle("Cloud agent"))
        cloudUrl = field("wss://…run.app/phone", password = false)
        cloudToken = field("Device token", password = true)
        addView(cloudUrl, matchWidth())
        addView(cloudToken, matchWidth())

        addView(sectionTitle("Developer"))
        serverSwitch = Switch(this@MainActivity).apply {
            text = "Local MCP server on 127.0.0.1:${LocalMcpServer.DEFAULT_PORT}"
            setTextColor(Color.WHITE)
            setOnCheckedChangeListener(onServerToggle)
        }
        addView(serverSwitch)
        serverStatus = text("", 13f, MUTED)
        addView(serverStatus)
        tokenView = text("", 13f, MUTED).apply { typeface = Typeface.MONOSPACE; setTextIsSelectable(true) }
        addView(tokenView)
        addView(LinearLayout(this@MainActivity).apply {
            addView(smallButton("Show") { tokenVisible = !tokenVisible; refresh() })
            addView(smallButton("Copy") { copyToken() })
            addView(smallButton("New") {
                AppSettings.regenerateToken(this@MainActivity)
                Toast.makeText(this@MainActivity, "New MCP token created", Toast.LENGTH_SHORT).show()
                refresh()
            })
        })
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroy() {
        AgentSessionService.statusListener = null
        pulse?.cancel()
        super.onDestroy()
    }

    private fun refresh() {
        val service = PhoneControlService.instance
        val cloudReady = AppSettings.isAllowedCloudUrl(AppSettings.cloudUrl(this)) &&
            AppSettings.deviceToken(this).length >= 32
        when {
            service == null -> {
                banner.text = "Phone control is off — tap to turn on “Pocket Pilot control”"
                banner.visibility = View.VISIBLE
            }
            !cloudReady -> {
                banner.text = "Not paired with the cloud agent — open Settings below"
                banner.visibility = View.VISIBLE
            }
            else -> banner.visibility = View.GONE
        }

        if (!cloudUrl.hasFocus()) cloudUrl.setText(AppSettings.cloudUrl(this))
        if (!cloudToken.hasFocus()) cloudToken.setText(AppSettings.deviceToken(this))

        serverSwitch.isEnabled = service != null
        val enabled = AppSettings.isServerEnabled(this)
        if (serverSwitch.isChecked != enabled) {
            serverSwitch.setOnCheckedChangeListener(null)
            serverSwitch.isChecked = enabled
            serverSwitch.setOnCheckedChangeListener(onServerToggle)
        }
        serverStatus.text = when {
            service == null -> "Needs phone control"
            service.serverError != null -> service.serverError
            service.isServerRunning -> "Running"
            else -> "Off"
        }
        val token = AppSettings.token(this)
        tokenView.text = "MCP token: " + if (tokenVisible) token else "••••••••" + token.takeLast(4)

        statusText.text = AgentSessionService.status
        refreshMic()
    }

    // ---------- Session ----------

    private fun sessionActive() = AgentSessionService.status.let {
        it.startsWith("Connecting") || it.startsWith("Connected") || it.startsWith("Listening") ||
            it.startsWith("You:") || it.startsWith("Agent:") || it.startsWith("Working")
    }

    private fun refreshMic() {
        val active = sessionActive()
        micButton.text = if (active) "■\nStop" else "🎙\nStart talking"
        micButton.background = circle(if (active) LIVE else ACCENT)
        if (active && pulse == null) {
            pulse = ObjectAnimator.ofPropertyValuesHolder(micButton,
                PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.06f),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.06f)).apply {
                duration = 900
                repeatMode = ValueAnimator.REVERSE
                repeatCount = ValueAnimator.INFINITE
                start()
            }
        } else if (!active) {
            pulse?.cancel()
            pulse = null
            micButton.scaleX = 1f
            micButton.scaleY = 1f
        }
    }

    private fun toggleSession() {
        if (sessionActive()) {
            AgentSessionService.stop(this)
            return
        }
        if (PhoneControlService.instance == null) {
            Toast.makeText(this, "Turn on Pocket Pilot control first", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        val url = cloudUrl.text.toString().trim()
        val token = cloudToken.text.toString().trim()
        if (!AppSettings.isAllowedCloudUrl(url) || token.length < 32) {
            setSettingsVisible(true)
            Toast.makeText(this, "Add the cloud URL (wss://…) and device token in Settings", Toast.LENGTH_LONG).show()
            return
        }
        AppSettings.setCloud(this, url, token)
        val needed = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), REQ_PERMS)
            return
        }
        AgentSessionService.start(this)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode != REQ_PERMS) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            AgentSessionService.start(this)
        } else {
            Toast.makeText(this, "Microphone permission is needed to talk to Pocket Pilot", Toast.LENGTH_LONG).show()
        }
    }

    private fun setSettingsVisible(visible: Boolean) {
        settingsPanel.visibility = if (visible) View.VISIBLE else View.GONE
        settingsToggle.text = if (visible) "⚙  Hide settings" else "⚙  Settings"
    }

    private fun copyToken() {
        val clip = ClipData.newPlainText("MCP token", AppSettings.token(this))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(clip)
        Toast.makeText(this, "Token copied", Toast.LENGTH_SHORT).show()
    }

    // ---------- Small UI helpers ----------

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun sectionTitle(s: String) = text(s.uppercase(), 12f, ACCENT_LIGHT, bold = true).apply {
        letterSpacing = 0.08f
        setPadding(0, dp(14), 0, dp(6))
    }

    private fun field(hint: String, password: Boolean) = EditText(this).apply {
        this.hint = hint
        setSingleLine()
        setTextColor(Color.WHITE)
        setHintTextColor(MUTED)
        textSize = 14f
        if (password) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
    }

    private fun smallButton(label: String, onClick: (View) -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(Color.WHITE)
        background = rounded(BUTTON, dp(12).toFloat())
        setPadding(dp(14), 0, dp(14), 0)
        setOnClickListener(onClick)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, dp(4), dp(8), dp(4)) }
    }

    private fun circle(color: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }
    private fun rounded(color: Int, radius: Float) = GradientDrawable().apply { cornerRadius = radius; setColor(color) }
    private fun matchWidth() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
    )
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val REQ_PERMS = 7
        private val BG = Color.parseColor("#0F1220")
        private val CARD = Color.parseColor("#1A1F33")
        private val BUTTON = Color.parseColor("#2A3150")
        private val ACCENT = Color.parseColor("#5B6CFF")
        private val ACCENT_LIGHT = Color.parseColor("#9AA5FF")
        private val LIVE = Color.parseColor("#FF4D6D")
        private val WARN = Color.parseColor("#B5562A")
        private val MUTED = Color.parseColor("#8B93B0")
    }
}
