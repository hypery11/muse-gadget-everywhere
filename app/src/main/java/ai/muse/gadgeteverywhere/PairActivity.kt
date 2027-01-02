package ai.muse.gadgeteverywhere

import android.app.Activity
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.EditText
import android.text.InputType
import com.chaquo.python.Python
import java.io.File

/** Pairing screen: opens a 10-minute BLE setup window for the Muse app. */
class PairActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var startButton: Button
    private lateinit var cancelButton: Button
    private lateinit var tokenValue: TextView
    private lateinit var tokenDot: View
    private lateinit var continueButton: Button
    private lateinit var reportButton: Button
    private var transport: BleTransport? = null
    @Volatile private var pairing = false
    @Volatile private var closed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val (scroll, content) = Ui.screenFrame(this)
        scroll.tag = "pair_scroll"

        content.addView(
            Ui.twoToneTitle(
                this,
                getString(R.string.pair_title_a),
                getString(R.string.pair_title_b),
                28f,
            ).apply {
                setPadding(0, 0, 0, Ui.run { this@PairActivity.dp(16) })
            },
        )

        content.addView(Ui.bodyText(this, 15f).apply { text = getString(R.string.pair_intro) })
        if (File(filesDir, "musegadget/pairing.json").isFile) {
            content.addView(Ui.bodyText(this, 15f).apply { text = getString(R.string.pair_already) })
            content.addView(controlsButton())
        }
        content.addView(Ui.sectionTitle(this, getString(R.string.pair_step_token)))
        content.addView(Ui.bodyText(this, 15f).apply { text = getString(R.string.pair_token_help) })
        // Token state card: users see BEFORE tapping whether the import
        // file is staged, instead of learning it from an error.
        val tokenCard = Ui.card(this)
        val (tokenRow, valueView) = Ui.statusRow(
            this, getString(R.string.pair_token_label),
            getString(R.string.pair_token_missing),
            Ui.run { brand(R.color.warn) },
        )
        tokenDot = tokenRow.getChildAt(0)
        tokenValue = valueView
        tokenCard.addView(tokenRow)
        content.addView(tokenCard)
        val input = Ui.field(this, getString(R.string.pair_token_input), type = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD).apply {
            tag = "pair_token_input"
            if (android.os.Build.VERSION.SDK_INT >= 26) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        tokenCard.addView(input)
        tokenCard.addView(Ui.secondaryButton(this, getString(R.string.pair_save_token)).apply {
            setOnClickListener {
                val token = input.text.toString()
                isEnabled = false
                Thread {
                    try {
                        Startup.ensurePython(applicationContext)
                        Python.getInstance().getModule("androidtv.pairing").callAttr("save_sdk_token", filesDir.absolutePath, token)
                        runOnUiThread { input.text.clear(); updateTokenRow(); status.text = getString(R.string.pair_token_saved_local) }
                    } catch (_: Exception) { setStatus(getString(R.string.pair_invalid_token)) }
                    finally { runOnUiThread { isEnabled = true } }
                }.start()
            }
        })
        updateTokenRow()

        content.addView(Ui.sectionTitle(this, getString(R.string.pair_step_phone)))
        content.addView(Ui.bodyText(this, 15f).apply { text = getString(R.string.pair_phone_help) })
        val statusCard = Ui.card(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = Ui.run { this@PairActivity.dp(12) } }
        }
        status = Ui.bodyText(this).apply {
            tag = "pair_status"
            text = getString(R.string.pair_ready)
        }
        statusCard.addView(status)
        content.addView(statusCard)

        startButton = Ui.primaryButton(this, getString(R.string.pair_open_setup)).apply {
            tag = "pair_start"
            setOnClickListener { if (ensurePermissions()) startPairing() }
        }
        cancelButton = Ui.secondaryButton(this, getString(R.string.pair_cancel)).apply {
            tag = "pair_cancel"
            setOnClickListener { finish() }
        }
        content.addView(Ui.actions(this, startButton, cancelButton))
        reportButton = Ui.secondaryButton(this, getString(R.string.report_open)).apply {
            tag = "pair_report"
            visibility = View.GONE
            setOnClickListener { ReportActivity.open(this@PairActivity) }
        }
        content.addView(reportButton)
        continueButton = controlsButton().apply { tag = "pair_continue"; visibility = View.GONE }
        content.addView(continueButton)

        setContentView(scroll)
        startButton.requestFocus()
    }

    /** Refresh the token row from the import file. Cheap; call on show
     *  and after any import attempt (users stage the file between taps). */
    private fun updateTokenRow() {
        val staged = try {
            val dir = getExternalFilesDir("import")
            File(filesDir, "musegadget/sdk_token").isFile || (dir != null && File(dir, "muse_token.txt").let { it.isFile && it.length() in 1..4096 })
        } catch (_: Exception) {
            false
        }
        tokenValue.text = getString(
            if (staged) R.string.pair_token_staged else R.string.pair_token_missing,
        )
        tokenDot.background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(
                Ui.run {
                    brand(if (staged) R.color.ok else R.color.warn)
                },
            )
        }
    }

    private fun controlsButton(): Button = Ui.primaryButton(this, getString(R.string.pair_start_controls)).apply {
        setOnClickListener {
            GadgetService.start(this@PairActivity)
            startActivity(android.content.Intent(this@PairActivity, ControlActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP))
            finish()
        }
    }

    private fun ensurePermissions(): Boolean {
        val missing = Startup.missingBlePermissions(this)
        if (missing.isNotEmpty()) {
            startButton.isEnabled = false
            requestPermissions(missing.toTypedArray(), 1)
            return false
        }
        return true
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() &&
            grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        startButton.isEnabled = true
        if (granted) startPairing()
        else status.text = getString(R.string.pair_retry_permissions)
    }

    internal fun setStatus(text: String) {
        runOnUiThread { if (!closed) status.text = text }
    }

    /** Any thread. Pairing failed, or cannot work here: a report from such a device helps most. */
    internal fun showFailure(text: String) {
        runOnUiThread {
            if (!closed) {
                status.text = text
                reportButton.visibility = View.VISIBLE
            }
        }
    }

    /** Non-null when BLE peripheral mode can't work; the text says why. */
    private fun peripheralBlocker(): String? {
        return try {
            val manager = getSystemService(android.bluetooth.BluetoothManager::class.java)
            val adapter = manager?.adapter
                ?: return getString(R.string.pair_no_adapter)
            if (!adapter.isEnabled) return getString(R.string.pair_bt_off)
            // Null advertiser is the only veto. isMultipleAdvertisementSupported
            // means >1 SIMULTANEOUS sets; a single-ad chipset runs our one
            // advertisement fine, so it must not refuse (matches Probe's
            // ble_peripheral_ready and BleTransport.open's own check).
            if (adapter.bluetoothLeAdvertiser == null) {
                return getString(R.string.pair_no_peripheral)
            }
            null
        } catch (e: SecurityException) {
            getString(R.string.pair_perm_revoked, e.message ?: e.javaClass.simpleName)
        }
    }

    private fun startPairing() {
        if (pairing) return
        pairing = true
        if (reportButton.hasFocus()) cancelButton.requestFocus()
        reportButton.visibility = View.GONE
        hideStartButton()
        setStatus(getString(R.string.pair_starting))
        Thread({ runPairing() }, "pairing").start()
    }

    /**
     * Main thread. Hiding a button that has the focus sends it to the top of the screen on a TV, and the status
     * text below is then off screen: Cancel takes it instead. Someone who has moved on keeps their place.
     */
    internal fun hideStartButton() {
        val hadFocus = startButton.hasFocus()
        startButton.visibility = View.GONE
        if (hadFocus) cancelButton.requestFocus()
    }

    /**
     * Main thread. After a pairing, the button that starts the service is what the user came for; the focus they left on
     * Cancel goes to it, so that OK does not close the screen. Someone who has moved on keeps their place.
     */
    internal fun showContinueButton() {
        continueButton.visibility = View.VISIBLE
        if (cancelButton.hasFocus()) continueButton.requestFocus()
    }

    /** Main thread. The button returns without taking the focus from where the user is; with none anywhere, it takes it. */
    internal fun showStartButton() {
        startButton.visibility = View.VISIBLE
        if (currentFocus == null) startButton.requestFocus()
    }

    /**
     * Any thread. The setup window is over: with a pairing, or closed without one, when its ten minutes ended or Muse went
     * away. That is how pairing fails most, so it offers the report too, unless the person has left the screen.
     */
    internal fun pairingEnded(paired: Boolean) {
        if (paired) {
            runOnUiThread { if (!closed) showContinueButton() }
            setStatus(getString(R.string.pair_paired))
        } else showFailure(getString(R.string.pair_window_closed))
    }

    private fun runPairing() {
        try {
            Startup.ensurePython(this)
            val py = Python.getInstance()
            val filesDir = filesDir.absolutePath

            val module = py.getModule("androidtv.pairing")
            val importFile = getExternalFilesDir("import")?.let { File(it, "muse_token.txt") }
            if (importFile?.isFile == true) {
                require(importFile.length() <= 4096) { getString(R.string.pair_import_too_large) }
                module.callAttr("save_sdk_token", filesDir, importFile.readText())
                check(importFile.delete()) { getString(R.string.pair_import_not_removed) }
            }
            val sdkToken = module.callAttr("get_sdk_token", filesDir)?.toJava(String::class.java)
                ?: throw IllegalStateException(getString(R.string.pair_token_needed))
            runOnUiThread { updateTokenRow() }
            if (closed) return

            val bleName = py.getModule("androidtv.pairing")
                .callAttr("get_ble_name", filesDir)
                .toString()
            // Fail fast with guidance on peripheral-less hardware
            // (emulators, some boxes): transport.open would throw anyway,
            // but this says WHY instead of an exception class name.
            val peripheralError = peripheralBlocker()
            if (peripheralError != null) {
                showFailure(getString(R.string.pair_cant_pair, peripheralError))
                pairing = false
                runOnUiThread { showStartButton() }
                return
            }
            val transport = BleTransport().also { this.transport = it }
            if (closed) return
            transport.open(this, bleName)
            if (closed) { transport.shutdown(); return }
            val onAir = transport.adapterName(this)
            setStatus(
                if (transport.listed) getString(R.string.pair_setup_open, onAir)
                else getString(R.string.pair_setup_rename, bleName, onAir),
            )
            val (proxy, noProxy) = ProxyEnv.current(applicationContext)
            val paired = py.getModule("androidtv.pairing")
                .callAttr("run_pairing", transport, filesDir, sdkToken, 600, proxy, noProxy)
                .toJava(Boolean::class.java)
            pairingEnded(paired)
        } catch (e: Exception) {
            val detail = e.message?.let { ErrorText.translated(this, it) } ?: getString(R.string.err_no_detail)
            showFailure(getString(R.string.pair_failed, e.javaClass.simpleName, detail))
        } finally {
            pairing = false
            try {
                transport?.shutdown()
            } catch (_: Exception) {
            }
            transport = null
            runOnUiThread { if (!closed) showStartButton() }
        }
    }

    override fun onDestroy() {
        closed = true
        try {
            transport?.shutdown()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }
}
