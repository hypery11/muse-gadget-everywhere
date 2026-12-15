package ai.muse.gadgeteverywhere

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

/** What this device really has. Some TV boxes declare a microphone they don't have. */
object Hardware {
    private val externalInputs = buildSet {
        add(AudioDeviceInfo.TYPE_USB_DEVICE)
        add(AudioDeviceInfo.TYPE_USB_HEADSET)
        add(AudioDeviceInfo.TYPE_WIRED_HEADSET)
        add(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        if (Build.VERSION.SDK_INT >= 31) add(AudioDeviceInfo.TYPE_BLE_HEADSET)
    }

    /** Tests only: pretend the microphone is present (true) or absent (false). */
    @Volatile var micOverride: Boolean? = null

    /** The microphone feature, or an attached input; a stub built-in mic does not count. */
    fun micAvailable(context: Context): Boolean {
        micOverride?.let { return it }
        val declared = context.packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE)
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val types = audio?.getDevices(AudioManager.GET_DEVICES_INPUTS)?.map { it.type }?.toIntArray() ?: IntArray(0)
        return micAvailable(declared, types)
    }

    /** The rule alone: a declared feature, or an attached input of an external kind. */
    fun micAvailable(declared: Boolean, inputTypes: IntArray): Boolean =
        declared || inputTypes.any { it in externalInputs }

    fun cameraAvailable(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)

    fun isTv(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
}
