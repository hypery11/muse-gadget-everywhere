package ai.muse.gadgeteverywhere

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi

/**
 * Routes call audio to a connected Bluetooth headset (glasses, earbuds) over HFP/SCO, so its
 * microphone reaches a call and the answer plays in the same place. Without this Android only
 * sends playback to the headset (A2DP); capture stays on the built-in microphone.
 *
 * Reference counted: a call and the microphone it opens each hold it, a voice note holds it
 * alone. The first holder switches the audio mode to MODE_IN_COMMUNICATION and selects the
 * headset as the communication device; the last one gives both back. When no headset is
 * connected, or the system refuses, [acquire] returns false and nothing is changed, so callers
 * fall back to the built-in microphone and speaker exactly as before.
 *
 * SCO takes a moment to connect after it is selected; [acquire] waits up to [waitMs] for the
 * system to confirm the route. Audio opened before that confirmation may start on the built-in
 * microphone and switch over, so a short wait is a trade-off, not a requirement.
 */
object ScoRoute {
    private const val TAG = "ScoRoute"

    private val lock = Object()
    private var holders = 0
    /** The headset selected as communication device (API 31+), for [preferredInput]. */
    private var device: AudioDeviceInfo? = null
    /** The audio mode before the first holder changed it; restored by the last release. */
    private var previousMode: Int? = null
    /** True while this route is in effect (a headset was selected and not yet given back). */
    @Volatile var active: Boolean = false
        private set

    /**
     * Takes the route. True when a Bluetooth headset is (being) routed to; false when there is
     * none to route to, in which case nothing was taken and [release] must not be called for it.
     */
    fun acquire(context: Context, waitMs: Long = 700): Boolean {
        synchronized(lock) {
            if (holders > 0) {
                if (!active) return false
                holders++
                return true
            }
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
            val routed = try {
                if (Build.VERSION.SDK_INT >= 31) routeModern(context, am) else routeLegacy(am)
            } catch (e: Exception) {
                Log.w(TAG, "SCO route refused: ${e.javaClass.simpleName}")
                false
            }
            if (!routed) {
                device = null
                previousMode = null
                return false
            }
            holders = 1
            active = true
        }
        if (waitMs > 0) awaitRoute(context, waitMs)
        return true
    }

    /** Gives the route back; the last holder restores the previous mode and device. Safe to call extra times. */
    fun release(context: Context) {
        synchronized(lock) {
            if (holders == 0) return
            if (--holders > 0) return
            active = false
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            try {
                if (Build.VERSION.SDK_INT >= 31) am?.clearCommunicationDevice()
                else {
                    @Suppress("DEPRECATION")
                    am?.stopBluetoothSco()
                    @Suppress("DEPRECATION")
                    am?.isBluetoothScoOn = false
                }
            } catch (e: Exception) {
                Log.w(TAG, "SCO release refused: ${e.javaClass.simpleName}")
            }
            // Only undo our own mode change: another app may have set a mode of its own meanwhile.
            val previous = previousMode
            if (am != null && previous != null && am.mode == AudioManager.MODE_IN_COMMUNICATION) {
                try { am.mode = previous } catch (_: Exception) {}
            }
            device = null
            previousMode = null
            Log.i(TAG, "SCO route released")
        }
    }

    /**
     * A Bluetooth headset with a microphone is connected, whether or not the route is taken.
     * A plain Bluetooth speaker has no SCO/BLE input and does not count.
     */
    fun headsetConnected(context: Context): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return try {
            am.getDevices(AudioManager.GET_DEVICES_INPUTS).any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }
        } catch (_: Exception) { false }
    }

    /** The selected headset as an input device, to prefer for capture; null when not routed. */
    fun preferredInput(): AudioDeviceInfo? = synchronized(lock) { if (active) device else null }

    @RequiresApi(31)
    private fun routeModern(context: Context, am: AudioManager): Boolean {
        // Selecting a Bluetooth communication device needs the runtime permission on Android 12+.
        if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            Log.i(TAG, "no BLUETOOTH_CONNECT permission; staying on the built-in microphone")
            return false
        }
        val headsets = am.availableCommunicationDevices.filter {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
        }
        // Classic SCO first: it is the HFP microphone glasses and most earbuds expose.
        val headset = headsets.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO } ?: headsets.firstOrNull()
            ?: return false
        previousMode = am.mode
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        if (!am.setCommunicationDevice(headset)) {
            am.mode = previousMode!!
            previousMode = null
            Log.w(TAG, "setCommunicationDevice refused for type=${headset.type}")
            return false
        }
        device = headset
        Log.i(TAG, "SCO route selected: type=${headset.type}")
        return true
    }

    @Suppress("DEPRECATION")
    private fun routeLegacy(am: AudioManager): Boolean {
        if (!am.isBluetoothScoAvailableOffCall) return false
        val inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
        if (inputs.none { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }) return false
        previousMode = am.mode
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        am.startBluetoothSco()
        am.isBluetoothScoOn = true
        Log.i(TAG, "SCO route started (legacy)")
        return true
    }

    /** Waits until the system confirms the headset is the communication device, or [waitMs] passes. */
    private fun awaitRoute(context: Context, waitMs: Long) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val deadline = System.currentTimeMillis() + waitMs
        while (System.currentTimeMillis() < deadline) {
            val confirmed = if (Build.VERSION.SDK_INT >= 31) {
                val current = try { am.communicationDevice } catch (_: Exception) { null }
                current != null && (current.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    current.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            } else {
                @Suppress("DEPRECATION")
                am.isBluetoothScoOn
            }
            if (confirmed) {
                Log.i(TAG, "SCO route confirmed")
                return
            }
            try { Thread.sleep(50) } catch (_: InterruptedException) { return }
        }
        Log.i(TAG, "SCO route not confirmed within ${waitMs}ms; continuing, it may switch over")
    }
}
