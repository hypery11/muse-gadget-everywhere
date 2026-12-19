package ai.muse.gadgeteverywhere

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap

/**
 * Lends the device a name that the Muse app lists while setup is open, and gives its own name back. Never logs a name.
 *
 * Android advertises only the adapter's own name, so the whole device goes by the lent one for that time. Its own name is
 * written down before the change and stays written down until the device has it again, or the user has chosen another:
 * a crash, a force stop, or Bluetooth being off only delays its return.
 */
object BluetoothName {
    /** What fits in the scan response beside the paired flag. */
    const val MAX_BYTES = 24
    private const val CONFIRM_MS = 5000L
    private const val POLL_MS = 50L
    private const val OWN = "own"
    private const val LENT = "lent"
    private val PREFIXES = listOf("MuseGadget", "Muse Gadget", "MG-")

    /** The device's Bluetooth adapter. A new name shows up some time after [rename] took it. */
    internal interface Radio { val on: Boolean; val name: String?; fun rename(to: String): Boolean }

    @SuppressLint("MissingPermission") // Without the grant these throw, and the callers below expect that.
    private class AdapterRadio(private val adapter: BluetoothAdapter) : Radio {
        override val on get() = adapter.isEnabled
        override val name: String? get() = adapter.name
        override fun rename(to: String): Boolean = adapter.setName(to)
    }

    /** The device's adapter, or null without one; tests replace it. */
    @Volatile internal var radio: () -> Radio? = {
        GadgetApplication.app.getSystemService(BluetoothManager::class.java)?.adapter?.let { AdapterRadio(it) }
    }

    private val record get() = GadgetApplication.app.getSharedPreferences("bluetooth_name", Context.MODE_PRIVATE)

    /** One rename at a time, each waited for, so that none is still on its way when the next one reads the name. */
    private val lock = Any()

    /** Who has the name now. While anybody does, it doesn't go back, however late an earlier give-back gets to run. */
    private val borrowers = ConcurrentHashMap.newKeySet<Any>()
    private var bluetoothOn: BroadcastReceiver? = null

    /** The Muse app shows a device with this name: one of its prefixes, and something after it. */
    fun listed(name: String?): Boolean = PREFIXES.any {
        name != null && name.startsWith(it, ignoreCase = true) && name.drop(it.length).trimStart('-', ' ').isNotEmpty()
    }

    fun fits(name: String): Boolean = name.toByteArray().size <= MAX_BYTES

    /** The Muse app lists it, and the advertisement can carry it. */
    private fun works(name: String?): Boolean = name != null && listed(name) && fits(name)

    /** Whether the device has [now] from us. Some adapters shorten a name, so a beginning of it counts as well, and some change the case. */
    private fun isLent(now: String, lent: String?): Boolean = lent != null && lent.startsWith(now, ignoreCase = true)

    /**
     * Blocks up to 5 s, and longer while an earlier name is still on its way back, so worker threads only. True when the
     * name on air is listed and fits. Whatever it returns, [to] has to give back, and only that ends its loan.
     */
    fun lend(name: String, to: Any = this): Boolean {
        borrowers += to
        return synchronized(lock) {
            try {
                val radio = if (to in borrowers) radio() else null   // it may have given back while this waited
                radio != null && lend(name, radio)
            } catch (_: SecurityException) { false }
        }
    }

    private fun lend(name: String, radio: Radio): Boolean {
        val now = radio.name ?: return false   // a name that isn't known couldn't be given back
        val lent = record.getString(LENT, null)
        // A name that is neither of the two is the user's own new one.
        val own = record.getString(OWN, null)?.takeIf { now == it || isLent(now, lent) }
        if (own == null && works(now)) { forget(); return true }
        if (!write(own ?: now, name)) return works(now)
        // Also when it has the name already: an earlier give-back may have gone unconfirmed, and would still land.
        if (!radio.rename(name)) {
            if (own == null || lent == null) forget() else write(own, lent)
            return works(radio.name)
        }
        if (confirmed(radio, name)) return works(name)
        // Some adapters change a name in other ways. What this one made of it is then the name to know again.
        val got = radio.name
        if (got != null && got != (own ?: now) && listed(got)) write(own ?: now, got)
        return works(got)
    }

    /**
     * Ends the loan of [from]. Returns at once and works on a thread of its own; harmless when nothing was lent. The name
     * goes back once nobody has it any more. That includes a name left over from an earlier run of the app, or from a
     * give-back that failed: the app's start and every screen that opens ask for it.
     */
    fun giveBack(from: Any = this) {
        val had = borrowers.remove(from)
        // While a loan is only beginning there is no record yet, so an ended loan is always looked at.
        if (borrowers.isEmpty() && (had || record.contains(OWN))) restoreSoon()
    }

    /** The same, waited for; true when nothing is left to give back. */
    internal fun giveBackNow(): Boolean {
        borrowers.remove(this)
        return restore()
    }

    private fun restoreSoon() = Thread({ restore() }, "bluetooth-name").start()

    private fun restore(): Boolean = synchronized(lock) {
        val own = record.getString(OWN, null) ?: return true
        if (borrowers.isNotEmpty()) return false
        try {
            val radio = radio() ?: return false
            if (!radio.on) {
                tryAgainWhenBluetoothIsOn()
                if (!radio.on) return false   // it may have been turned on just before that
            }
            val now = radio.name
            // One the user has chosen meanwhile stays.
            val users = now != null && now != own && !isLent(now, record.getString(LENT, null))
            // Set again even when it is there already: a lent name that came too late for lend() would still land.
            val back = users || radio.rename(own) && confirmed(radio, own)
            if (back) forget() else tryAgainWhenBluetoothIsOn()
            back
        } catch (_: SecurityException) { false }
    }

    private fun confirmed(radio: Radio, name: String): Boolean {
        val deadline = SystemClock.elapsedRealtime() + CONFIRM_MS
        while (radio.name != name) {
            if (SystemClock.elapsedRealtime() >= deadline) return false
            Thread.sleep(POLL_MS)
        }
        return true
    }

    /** commit(), because the record has to be on disk before the name changes, and the result says whether it is. */
    @SuppressLint("UseKtx") // KTX's edit() has no result.
    private fun write(own: String?, lent: String?): Boolean = record.edit().putString(OWN, own).putString(LENT, lent).commit()

    private fun forget() {
        write(null, null)
        bluetoothOn?.let { GadgetApplication.app.unregisterReceiver(it) }
        bluetoothOn = null
    }

    private fun tryAgainWhenBluetoothIsOn() {
        if (bluetoothOn != null) return
        bluetoothOn = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1) == BluetoothAdapter.STATE_ON) restoreSoon()
            }
        }.also { GadgetApplication.app.registerReceiver(it, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)) }
    }
}
