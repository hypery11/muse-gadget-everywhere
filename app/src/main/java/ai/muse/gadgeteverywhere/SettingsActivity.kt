package ai.muse.gadgeteverywhere

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject

class SettingsActivity : Activity() {
    /** The Hey Muse views. They follow [WakeWord], not the form: the switch and the sensitivity apply at once, and Save only carries them over. */
    private lateinit var wakeSection: View
    private lateinit var wakePanel: View
    private lateinit var wakeSwitch: Switch
    private lateinit var wakeLine: TextView
    private lateinit var wakeOverlay: View
    private lateinit var wakeNotifications: View
    private lateinit var wakeLevels: RadioGroup
    private var wakeRefused = false
    /** The user gave the permission for the switch; it goes on once this screen is in front, because only then may the service get the microphone. */
    private var wakeGranted = false
    /** What Hey Muse means, while it is showing; the activity keeps it so a recreate does not leak it. */
    internal var wakeDialog: AlertDialog? = null; private set
    private val wakeObserver: () -> Unit = { refreshWake() }
    /** A headset plugged in or out swaps the switch and the needs-a-microphone line. */
    internal val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = refreshWake()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = refreshWake()
    }

    companion object {
        const val REQUEST_MIC = 63
        const val DISCLOSURE_KEY = "wake_disclosure_shown"

        /** Asks for the microphone; device tests replace it so no system dialog appears. */
        @Volatile var requestMic: (Activity) -> Unit =
            { it.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC) }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val config = AppSettings.read(this)
        val (scroll, content) = Ui.screenFrame(this)
        content.addView(Ui.twoToneTitle(this, getString(R.string.settings_title), "", 28f))
        content.addView(Ui.bodyText(this).apply { text = getString(R.string.settings_help) })
        val textFields = mutableMapOf<String, EditText>()
        val toggles = mutableMapOf<String, Switch>()
        var group = content
        fun section(label: Int, help: Int): View {
            val panel = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                visibility = android.view.View.GONE
                setPadding(0, 8, 0, 20)
                addView(Ui.bodyText(this@SettingsActivity, 15f).apply { text = getString(help) })
            }
            val header = Ui.secondaryButton(this, getString(label)).apply {
                setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, android.R.drawable.arrow_down_float, 0)
                setOnClickListener {
                    panel.visibility = if (panel.visibility == android.view.View.VISIBLE) android.view.View.GONE else android.view.View.VISIBLE
                    isSelected = panel.visibility == android.view.View.VISIBLE
                }
            }
            content.addView(header)
            content.addView(panel)
            group = panel
            return header
        }
        fun field(key: String, label: Int, secret: Boolean = false) {
            val labelView = Ui.bodyText(this, 14f).apply { text = getString(label); setPadding(0, 20, 0, 0) }
            group.addView(labelView)
            val edit = Ui.field(this, getString(label)).apply {
                id = android.view.View.generateViewId()
                labelView.labelFor = id
                isSingleLine = true
                inputType = InputType.TYPE_CLASS_TEXT or if (secret) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_VARIATION_URI
                if (key == "mqtt_port") inputType = InputType.TYPE_CLASS_NUMBER
                setText(config.optString(key))
                setTextColor(getColor(R.color.ink))
                setHintTextColor(getColor(R.color.ink_dim))
                maxLines = 1
                if (android.os.Build.VERSION.SDK_INT >= 26) importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            }
            textFields[key] = edit
            group.addView(edit)
        }
        // This app uses a platform theme; SwitchCompat lacks required text/style attributes.
        @android.annotation.SuppressLint("UseSwitchCompatOrMaterialCode")
        fun toggle(key: String, label: Int) {
            val control = Switch(this).apply {
                text = getString(label)
                setTextColor(getColor(R.color.ink))
                isChecked = config.optBoolean(key, false)
                setPadding(0, 18, 0, 18)
            }
            control.tag = key
            toggles[key] = control
            group.addView(control)
        }
        section(R.string.settings_home, R.string.settings_home_help)
        field("ha_url", R.string.ha_url)
        field("ha_token", R.string.ha_token, true)
        field("ha_entities", R.string.ha_entities)
        toggle("ha_events", R.string.ha_events)
        toggle("ha_actions", R.string.ha_actions)
        section(R.string.settings_mqtt, R.string.settings_mqtt_help)
        field("mqtt_host", R.string.mqtt_host)
        field("mqtt_port", R.string.mqtt_port)
        field("mqtt_prefix", R.string.mqtt_prefix)
        field("mqtt_user", R.string.mqtt_user)
        field("mqtt_password", R.string.mqtt_password, true)
        toggle("mqtt_tls", R.string.mqtt_tls)
        toggle("mqtt_publish", R.string.mqtt_publish)
        section(R.string.settings_privacy, R.string.settings_privacy_help)
        toggle("notify_muse", R.string.notify_muse)
        toggle(LastCard.OFF, R.string.standby_no_card)
        toggle("developer", R.string.developer_mode)
        section(R.string.settings_calls, R.string.settings_calls_help)
        toggle("call_full_duplex", R.string.call_full_duplex)
        toggle(IncomingCall.BLOCKED, R.string.incoming_block)
        wakeSection = section(R.string.settings_wake, R.string.settings_wake_help).apply { tag = "wake_section" }
        wakePanel = group
        addWakeViews(group)
        section(R.string.settings_automation, R.string.settings_automation_help)
        toggle("automation_api", R.string.automation_api)
        var automationKey = config.optString("automation_key")
        val keyLabel = Ui.bodyText(this, 14f).apply { text = getString(R.string.automation_key_label); setPadding(0, 20, 0, 0) }
        val keyView = Ui.bodyText(this, 16f).apply { tag = "automation_key"; setTextIsSelectable(true); text = automationKey }
        fun showKey() { keyView.text = automationKey; keyLabel.visibility = if (automationKey.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE; keyView.visibility = keyLabel.visibility }
        showKey()
        val keyHint = Ui.bodyText(this, 14f).apply {
            tag = "automation_key_hint"; text = getString(R.string.automation_key_hint); visibility = android.view.View.GONE
        }
        fun newKey() { automationKey = Automation.newKey(); showKey(); keyHint.visibility = android.view.View.VISIBLE }
        group.addView(keyLabel); group.addView(keyView); group.addView(keyHint)
        group.addView(Ui.secondaryButton(this, getString(R.string.automation_new_key)).apply {
            tag = "automation_new_key"
            setOnClickListener { newKey() }
        })
        toggles.getValue("automation_api").setOnCheckedChangeListener { _, on ->
            if (on && automationKey.isEmpty()) newKey()
        }
        content.addView(Ui.secondaryButton(this, getString(R.string.licenses_row)).apply {
            tag = "open_licenses"
            // A separate screen on top: this form, with anything typed and not yet saved, stays as it is underneath.
            setOnClickListener { startActivity(android.content.Intent(this@SettingsActivity, LicensesActivity::class.java)) }
        })
        content.addView(Ui.primaryButton(this, getString(R.string.save_settings)).apply {
            setOnClickListener {
                val save = {
                    val result = JSONObject()
                    textFields.forEach { (key, view) ->
                        val value = view.text.toString().trim()
                        if (value.isNotEmpty()) result.put(key, value)
                    }
                    toggles.forEach { (key, view) -> result.put(key, view.isChecked) }
                    if (result.optBoolean("automation_api") && automationKey.isEmpty()) automationKey = Automation.newKey()
                    if (automationKey.isNotEmpty()) result.put("automation_key", automationKey)
                    // Not in the form: as they are stored now, which may be newer than this screen.
                    val stored = AppSettings.read(this@SettingsActivity)
                    for (key in listOf(WakeWord.SWITCH, WakeWord.SENSITIVITY)) stored.opt(key)?.let { result.put(key, it) }
                    val port = result.optString("mqtt_port")
                    if (port.isNotEmpty() && (port.toIntOrNull() ?: 0) !in 1..65535) {
                        Toast.makeText(this@SettingsActivity, R.string.invalid_port, Toast.LENGTH_LONG).show()
                    } else {
                        // Nothing to apply, then: the service goes on, and with it Hey Muse, whose switch above works without Save.
                        val unchanged = AppSettings.same(result, stored)
                        try {
                            AppSettings.write(this@SettingsActivity, result)
                            if (!unchanged) GadgetService.stop(this@SettingsActivity)
                            keyHint.visibility = android.view.View.GONE
                            Toast.makeText(this@SettingsActivity, if (unchanged) R.string.settings_saved_unchanged else R.string.settings_saved, Toast.LENGTH_LONG).show()
                            finish()
                        } catch (_: Exception) {
                            Toast.makeText(this@SettingsActivity, R.string.settings_save_failed, Toast.LENGTH_LONG).show()
                        }
                    }
                }
                if (toggles.getValue("developer").isChecked && !config.optBoolean("developer")) {
                    AlertDialog.Builder(this@SettingsActivity).setTitle(R.string.developer_mode)
                        .setMessage(R.string.developer_warning)
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.enable_developer) { _, _ -> save() }.show()
                } else save()
            }
        })
        setContentView(scroll)
    }

    @android.annotation.SuppressLint("UseSwitchCompatOrMaterialCode")
    private fun addWakeViews(panel: LinearLayout) {
        wakeSwitch = Switch(this).apply {
            tag = WakeWord.SWITCH
            text = getString(R.string.wake_switch)
            setTextColor(getColor(R.color.ink))
            setPadding(0, 18, 0, 18)
            setOnClickListener { if (isChecked) turnWakeOn() else WakeWord.setEnabled(this@SettingsActivity, false); refreshWake() }
        }
        wakeLine = Ui.bodyText(this, 15f).apply {
            tag = "wake_line"
            setTextColor(getColor(R.color.ink_dim))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        wakeOverlay = Ui.secondaryButton(this, getString(R.string.probe_grant_overlay)).apply {
            tag = "wake_overlay"
            setOnClickListener { Startup.openOverlaySettings(this@SettingsActivity) }
        }
        wakeNotifications = Ui.secondaryButton(this, getString(R.string.wake_notification_settings)).apply {
            tag = "wake_notifications"
            setOnClickListener { Startup.openNotificationSettings(this@SettingsActivity) }
        }
        wakeLevels = RadioGroup(this).apply {
            tag = WakeWord.SENSITIVITY
            addView(Ui.bodyText(this@SettingsActivity, 14f).apply { text = getString(R.string.wake_sensitivity); setPadding(0, 12, 0, 0) })
            for ((level, label) in WakeWord.LEVELS.zip(listOf(R.string.wake_low, R.string.wake_default, R.string.wake_high))) {
                addView(RadioButton(this@SettingsActivity).apply {
                    id = View.generateViewId()
                    tag = "${WakeWord.SENSITIVITY}_$level"
                    text = getString(label)
                    setTextColor(getColor(R.color.ink))
                    setOnClickListener { WakeWord.setSensitivity(this@SettingsActivity, level) }
                })
            }
        }
        for (view in listOf(wakeSwitch, wakeLine, wakeOverlay, wakeNotifications, wakeLevels)) panel.addView(view)
    }

    /**
     * Nothing shows until the engine has said whether it works here, and nothing after that when it doesn't, unless the switch
     * is on from before: then it can be turned off. Without a microphone a line takes the switch's place.
     */
    private fun refreshWake() {
        val known = WakeWord.loadStatus()
        val works = known && WakeWord.checkStatus().optBoolean("ok")
        val leftOn = known && !works && WakeWord.enabled(this)
        val ready = works || leftOn
        wakeSection.visibility = if (ready) View.VISIBLE else View.GONE
        if (!ready) wakePanel.visibility = View.GONE
        val usable = WakeWord.available(this)
        val missing = WakeWord.canEnable(this)
        val line = when {
            missing != null -> missing
            (wakeRefused || WakeWord.enabled(this)) && !CallSession.permissionCheck(this) -> getString(R.string.wake_needs_permission)
            WakeWord.stoppedByItself() -> getString(R.string.wake_stopped)
            // Not while the switch is starting the service: it is armed by then.
            WakeWord.enabled(this) && !GadgetService.running && !WakeWord.isArmed() -> getString(R.string.wake_needs_service)
            else -> null
        }
        fun show(view: View, on: Boolean) { view.visibility = if (on) View.VISIBLE else View.GONE }
        show(wakeSwitch, usable || leftOn); show(wakeLevels, usable)
        show(wakeLine, ready && line != null)
        if (wakeLine.text.toString() != line.orEmpty()) wakeLine.text = line.orEmpty()
        show(wakeOverlay, usable && Hardware.isTv(this) && !Settings.canDrawOverlays(this))
        show(wakeNotifications, usable && !Hardware.isTv(this) && !GadgetService.notificationsVisible(this))
        wakeSwitch.isChecked = WakeWord.enabled(this)
        wakeLevels.findViewWithTag<RadioButton>("${WakeWord.SENSITIVITY}_${WakeWord.sensitivity(this)}").isChecked = true
    }

    /** What is missing, then what it means (the first time), then the permission; only then is the switch on. */
    private fun turnWakeOn() {
        wakeRefused = false
        if (WakeWord.canEnable(this) != null || wakeDialog != null) return
        val prefs = getSharedPreferences(CallActivity.PREFS, MODE_PRIVATE)
        if (prefs.getBoolean(DISCLOSURE_KEY, false)) { askThenTurnWakeOn(); return }
        wakeDialog = AlertDialog.Builder(this)
            .setMessage(R.string.wake_disclosure)
            .setPositiveButton(R.string.wake_turn_on) { _, _ ->
                prefs.edit().putBoolean(DISCLOSURE_KEY, true).apply()
                askThenTurnWakeOn()
            }
            .setNegativeButton(R.string.wake_cancel, null)
            .setOnDismissListener { wakeDialog = null }
            .show()
    }

    private fun askThenTurnWakeOn() {
        if (CallSession.permissionCheck(applicationContext)) WakeWord.setEnabled(this, true) else requestMic(this)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_MIC) return
        wakeGranted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        wakeRefused = !wakeGranted
        // The answer comes before onResume; a screen that was never covered is in front already.
        if (GadgetApplication.visibleActivity.get() === this) finishTurningOn()
        refreshWake()
    }

    private fun finishTurningOn() {
        if (!wakeGranted) return
        wakeGranted = false
        WakeWord.setEnabled(this, true)
    }

    override fun onStart() {
        super.onStart()
        WakeWord.observe(wakeObserver)
        (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.registerAudioDeviceCallback(deviceCallback, Handler(Looper.getMainLooper()))
    }

    /** Also back from the system's permission pages. */
    override fun onResume() { super.onResume(); finishTurningOn(); refreshWake() }

    /** A press here is a user's, so Hey Muse may listen again. A screen in front alone is not: Muse can bring it there. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean { WakeWord.userActed(this, event); return super.dispatchKeyEvent(event) }
    override fun dispatchTouchEvent(event: MotionEvent): Boolean { WakeWord.userActed(this, event); return super.dispatchTouchEvent(event) }

    override fun onStop() {
        WakeWord.unobserve(wakeObserver)
        (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.unregisterAudioDeviceCallback(deviceCallback)
        super.onStop()
    }

    override fun onDestroy() {
        wakeDialog?.dismiss()
        super.onDestroy()
    }
}
