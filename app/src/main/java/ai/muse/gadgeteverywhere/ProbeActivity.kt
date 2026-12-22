package ai.muse.gadgeteverywhere

import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.chaquo.python.Python
import org.json.JSONObject
import java.io.File

/** Capability probe. Answers, on-device:
 *  1. Is BLE advertising (peripheral mode) supported? (gating for native pairing)
 *  2. Does upstream musegadget + cryptography import under Chaquopy?
 *  3. Are the two runtime prerequisites granted (overlay for tv.launch,
 *     battery exemption so OEMs don't kill the service)?
 */
class ProbeActivity : Activity() {

    private lateinit var pyBlock: TextView
    private lateinit var deviceCard: LinearLayout
    private lateinit var btCard: LinearLayout
    private lateinit var prereqCard: LinearLayout
    private lateinit var firstAction: View
    private lateinit var healthCard: LinearLayout
    private lateinit var healthRows: LinearLayout
    private lateinit var healthNote: TextView
    @Volatile private var lastReport = ""
    private var checking = false
    /** The battery answer changed while a check was running: one more follows it. */
    private var again = false
    /** The battery page was opened from here; coming back, the rows are read again. */
    private var askedAboutBattery = false
    private lateinit var againButton: android.widget.Button
    private lateinit var saveButton: android.widget.Button
    private var shareButton: android.widget.Button? = null

    companion object {
        /** The health check itself: a JSON result, or the failure's class name. Replaceable so tests can hold it. */
        @androidx.annotation.VisibleForTesting
        internal var diagnoser: (Context) -> Any = { app ->
            try {
                Startup.ensurePython(app)
                val (proxy, noProxy) = ProxyEnv.current(app)
                val android = Doctor.androidChecks(app).toString()
                val state = JSONObject().put("state", GadgetService.lastState).apply {
                    // The running service's last registration with Muse, for the Service row.
                    val registeredAt = DeviceBridge.current?.connection?.optLong("registered_at", 0L) ?: 0L
                    if (registeredAt > 0) put("registered_at", registeredAt)
                }.toString()
                JSONObject(Python.getInstance().getModule("androidtv.doctor")
                    .callAttr("diagnose_json", app.filesDir.absolutePath, android, state, proxy, noProxy).toString())
            } catch (e: Exception) {
                // The class only: messages can carry paths or parameters.
                Log.e("ProbeActivity", "Health check failed: ${e.javaClass.simpleName}")
                e.javaClass.simpleName
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val (scroll, content) = Ui.screenFrame(this)

        content.addView(Ui.twoToneTitle(this, getString(R.string.diagnostics), "", 28f))
        content.addView(Ui.bodyText(this, 15f).apply { text = getString(R.string.diagnostics_intro) })
        content.addView(Ui.primaryButton(this, getString(R.string.probe_controls)).apply {
            setOnClickListener { startActivity(Intent(this@ProbeActivity, ControlActivity::class.java)) }
        })
        healthCard = section(content, getString(R.string.health_title))
        buildHealthCard()
        content.addView(actionsRow())
        content.addView(setupRow())
        deviceCard = section(content, getString(R.string.probe_section_device))
        btCard = section(content, getString(R.string.probe_section_bluetooth))
        prereqCard = section(content, getString(R.string.probe_section_prereqs))
        val pyCard = section(content, getString(R.string.probe_section_python))
        pyBlock = Ui.monoBlock(this)
        pyCard.addView(pyBlock)
        content.addView(footer())

        setContentView(scroll)

        // TV d-pad starts somewhere visible; touch users never notice.
        // Posted: requestFocus before first attach doesn't always stick.
        firstAction.post { firstAction.requestFocus() }

        runProbe()
        runHealthCheck()
    }

    private fun buildHealthCard() {
        healthRows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        healthNote = Ui.bodyText(this, 13f)
        againButton = Ui.secondaryButton(this, getString(R.string.health_run_again)).apply {
            tag = "health_run_again"
            setOnClickListener { runHealthCheck() }
        }
        saveButton = Ui.secondaryButton(this, getString(R.string.health_save)).apply {
            tag = "health_save"
            setOnClickListener { saveReport() }
        }
        val buttons = mutableListOf<android.widget.Button>(againButton, saveButton)
        if (!Hardware.isTv(this)) {
            shareButton = Ui.secondaryButton(this, getString(R.string.health_share)).apply {
                tag = "health_share"
                setOnClickListener { shareReport() }
            }
            buttons.add(shareButton!!)
        }
        buttons.add(Ui.secondaryButton(this, getString(R.string.report_open)).apply {
            tag = "health_report"
            setOnClickListener { ReportActivity.open(this@ProbeActivity) }
        })
        updateHealthButtons()
        healthCard.addView(healthRows)
        healthCard.addView(healthNote)
        healthCard.addView(Ui.actions(this, *buttons.toTypedArray()))
    }

    override fun onResume() {
        super.onResume()
        // The answer may have changed in the system's dialog. Not on every resume, and never a second check at once:
        // one that is running already may have read the old answer, so it is followed by one more.
        if (askedAboutBattery) {
            askedAboutBattery = false
            runProbe()
            if (checking) again = true else runHealthCheck()
        }
    }

    /** Run again waits for a running check; Save and Share wait for a report. Disabled buttons are skipped by the D-pad. */
    private fun updateHealthButtons() {
        againButton.isEnabled = !checking
        val hasReport = lastReport.isNotEmpty()
        saveButton.isEnabled = hasReport
        shareButton?.isEnabled = hasReport
    }

    /** Runs on a worker and straight into Python: it must work while the service is stopped. */
    private fun runHealthCheck() {
        if (checking) return
        checking = true
        lastReport = ""
        val hadFocus = againButton.hasFocus()
        updateHealthButtons()
        if (hadFocus) firstAction.requestFocus()   // a disabled button drops focus; the D-pad keeps a place to start
        healthRows.removeAllViews()
        healthNote.text = getString(R.string.health_running)
        val app = applicationContext
        Thread {
            val result = diagnoser(app)
            runOnUiThread { if (!isDestroyed) showHealth(result) }
        }.start()
    }

    private fun showHealth(outcome: Any) {
        checking = false
        if (again) { again = false; runHealthCheck(); return }
        healthRows.removeAllViews()
        val result = outcome as? JSONObject
        if (result == null) {
            lastReport = ""
            healthNote.text = getString(R.string.health_failed, outcome.toString())
            updateHealthButtons()
            return
        }
        lastReport = result.getString("report")
        healthNote.text = ""
        updateHealthButtons()
        val checks = result.getJSONArray("checks")
        for (i in 0 until checks.length()) {
            val check = checks.getJSONObject(i)
            val tone = Ui.run {
                brand(when (check.getString("status")) { "ok" -> R.color.ok; "fail" -> R.color.bad; else -> R.color.warn })
            }
            // In the screen's language; lastReport stays English.
            val (name, detail, next) = HealthText.render(this, check)
            healthRows.addView(Ui.statusRow(this, name, HealthText.status(this, check.getString("status")), tone).first)
            healthRows.addView(Ui.bodyText(this, 13f).apply {
                text = detail + if (next.isEmpty()) "" else "\n" + getString(R.string.health_next, next)
                setTextColor(Ui.run { brand(R.color.ink_dim) })
            })
        }
    }

    private fun shareReport() {
        if (lastReport.isEmpty()) return
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, lastReport)
        startActivity(Intent.createChooser(send, getString(R.string.health_share_title)))
    }

    private fun saveReport() {
        if (lastReport.isEmpty()) return
        val report = lastReport
        Thread {
            val saved = try {
                val dir = File(filesDir, "workspace/diagnostics").apply { mkdirs() }
                File(dir, "report-${System.currentTimeMillis() / 1000}.txt").apply { writeText(report) }
                    .relativeTo(File(filesDir, "workspace")).path
            } catch (_: java.io.IOException) { null }
            runOnUiThread {
                healthNote.text = if (saved == null) getString(R.string.health_save_failed) else getString(R.string.health_saved, "workspace/$saved")
            }
        }.start()
    }

    private fun cardMargin(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            topMargin = Ui.run { this@ProbeActivity.dp(10) }
        }

    private fun section(parent: LinearLayout, title: String): LinearLayout {
        val card = Ui.card(this).apply { layoutParams = cardMargin() }
        card.addView(Ui.sectionTitle(this, title))
        parent.addView(card)
        return card
    }

    private fun actionsRow(): View {
        val serviceButton = Ui.primaryButton(this, getString(R.string.probe_start_service)).apply {
            setOnClickListener { GadgetService.start(this@ProbeActivity) }
        }
        val pairButton = Ui.primaryButton(this, getString(R.string.probe_pair)).apply {
            setOnClickListener {
                startActivity(Intent(this@ProbeActivity, PairActivity::class.java))
            }
        }
        val resetButton = Ui.secondaryButton(this, getString(R.string.probe_reset)).apply {
            setOnClickListener {
                android.app.AlertDialog.Builder(this@ProbeActivity).setTitle(R.string.probe_reset)
                    .setMessage(R.string.reset_confirm).setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.probe_reset) { _, _ -> resetPairing() }.show()
            }
        }
        val demoButton = Ui.secondaryButton(this, getString(R.string.probe_demo)).apply {
            setOnClickListener { runDemo() }
        }
        firstAction = serviceButton
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(Ui.actions(this@ProbeActivity, serviceButton, pairButton))
            addView(Ui.actions(this@ProbeActivity, resetButton, demoButton))
        }
    }

    private fun resetPairing() {
                GadgetService.stop(this@ProbeActivity)
                Thread {
                try {
                    Startup.ensurePython(this@ProbeActivity)
                    Python.getInstance().getModule("androidtv.pairing")
                        .callAttr("reset_pairing", filesDir.absolutePath)
                    runOnUiThread { android.widget.Toast.makeText(this, R.string.probe_reset_done, android.widget.Toast.LENGTH_LONG).show() }
                } catch (_: Exception) {
                    runOnUiThread { android.widget.Toast.makeText(this, R.string.service_error, android.widget.Toast.LENGTH_LONG).show() }
                }
                }.start()
    }

    private fun runDemo() {
        Thread {
            try {
                Startup.ensurePython(this)
                val out = Python.getInstance().getModule("androidtv.probe").callAttr("probe_demo", TvControl(this)).toString()
                runOnUiThread { pyBlock.text = getString(R.string.probe_demo_append, pyBlock.text, out) }
            } catch (e: Exception) {
                runOnUiThread { pyBlock.text = getString(R.string.probe_demo_failed, pyBlock.text, e.javaClass.simpleName) }
            }
        }.start()
    }

    private fun setupRow(): View {
        val overlayButton = Ui.secondaryButton(this, getString(R.string.probe_grant_overlay)).apply {
            // tv.launch needs SYSTEM_ALERT_WINDOW (background-start
            // exemption). No permission needed to open our own page.
            setOnClickListener { Startup.openOverlaySettings(this@ProbeActivity) }
        }
        val batteryButton = Ui.secondaryButton(this, getString(R.string.probe_battery)).apply {
            tag = "probe_battery"
            setOnClickListener {
                // OEM task killers murder background services; the exemption
                // is the user's call, we just put the question to them.
                askedAboutBattery = true
                Startup.openBatterySettings(this@ProbeActivity)
            }
        }
        return Ui.actions(this, overlayButton, batteryButton)
    }

    private fun footer(): View {
        return TextView(this).apply {
            text = packageName
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Ui.run { brand(R.color.ink_faint) })
            layoutParams = cardMargin()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        runProbe()
    }

    /** Green dot = good, red = blocking, amber = needs attention, none = info. */
    private fun toneForGood(ok: Boolean?): Int? = when (ok) {
        true -> Ui.run { brand(R.color.ok) }
        false -> Ui.run { brand(R.color.bad) }
        null -> null
    }

    private fun toneForAttention(granted: Boolean?): Int? = when (granted) {
        true -> Ui.run { brand(R.color.ok) }
        false -> Ui.run { brand(R.color.warn) }
        null -> null
    }

    private fun runProbe() {
        // Device card (static info, no dots).
        deviceCard.removeViews(1, deviceCard.childCount - 1)
        deviceCard.addView(
            Ui.statusRow(
                this, "model", "${Build.MANUFACTURER} ${Build.MODEL}",
            ).first,
        )
        deviceCard.addView(
            Ui.statusRow(
                this, "android",
                "${Build.VERSION.RELEASE} (sdk ${Build.VERSION.SDK_INT})",
            ).first,
        )

        // Bluetooth card.
        btCard.removeViews(1, btCard.childCount - 1)
        try {
            val adapter: BluetoothAdapter? =
                (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
            btCard.addView(
                Ui.statusRow(
                    this, "enabled", adapter?.isEnabled.toString(),
                    toneForGood(adapter?.isEnabled),
                ).first,
            )
            btCard.addView(
                Ui.statusRow(
                    this, "advertising",
                    adapter?.isMultipleAdvertisementSupported.toString(),
                    toneForGood(adapter?.isMultipleAdvertisementSupported),
                ).first,
            )
            // The flag above is advisory; a null advertiser is the real veto
            // (emulators, peripheral-less boxes). Pairing refuses on null.
            val peripheral = adapter?.bluetoothLeAdvertiser != null
            btCard.addView(
                Ui.statusRow(
                    this, "peripheral ready", peripheral.toString(),
                    toneForGood(if (adapter == null) null else peripheral),
                ).first,
            )
            btCard.addView(
                Ui.statusRow(
                    this, "offloaded filtering",
                    adapter?.isOffloadedFilteringSupported.toString(),
                ).first,
            )
        } catch (e: SecurityException) {
            btCard.addView(
                Ui.statusRow(
                    this, "bluetooth", "PERMISSION_DENIED",
                    Ui.run { brand(R.color.bad) },
                ).first,
            )
        }

        // Prerequisites card.
        prereqCard.removeViews(1, prereqCard.childCount - 1)
        try {
            val overlay = Settings.canDrawOverlays(this)
            prereqCard.addView(
                Ui.statusRow(
                    this, "overlay granted", overlay.toString(),
                    toneForAttention(overlay),
                ).first,
            )
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            val battery = power.isIgnoringBatteryOptimizations(packageName)
            prereqCard.addView(
                Ui.statusRow(
                    this, "battery unrestricted", battery.toString(),
                    toneForAttention(battery),
                ).first,
            )
        } catch (e: Exception) {
            prereqCard.addView(
                Ui.statusRow(
                    this, "prerequisites", "UNKNOWN",
                    Ui.run { brand(R.color.bad) },
                ).first,
            )
        }

        pyBlock.text = getString(R.string.probe_python_waiting)
        Thread {
            val pyLine = try {
                Startup.ensurePython(this)
                val py = Python.getInstance()
                val result = py.getModule("androidtv.probe").callAttr("probe").toString()
                val tv = py.getModule("androidtv.probe")
                    .callAttr("probe_tv", TvControl(this)).toString()
                "python: $result\ntv-bridge: $tv"
            } catch (e: Exception) {
                "python: FAILED ${e.javaClass.simpleName}: ${e.message ?: getString(R.string.err_no_detail)}"
            }
            runOnUiThread {
                pyBlock.text = pyLine
            }
        }.start()
    }
}
