package ai.muse.gadgeteverywhere

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.speech.SpeechRecognizer

/** What this device really has. Some TV boxes declare a microphone they don't have. */
object Hardware {
    /** Tests only: what [isLocked] answers. */
    @Volatile internal var lockedOverride: Boolean? = null

    /** Behind a PIN, pattern, password or finger right now. Who is at the device then need not be its owner. */
    fun isLocked(context: Context): Boolean =
        lockedOverride ?: (context.getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager).isDeviceLocked

    // Bluetooth headsets count: ScoRoute selects one as the communication device for a call, a
    // voice note and dictation, so its microphone really reaches them. (All-day Hey Muse
    // listening stays on the built-in microphone; it never holds the SCO link open.)
    private val externalInputs = setOf(
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
    )

    /** Tests only: pretend the microphone is present (true) or absent (false). */
    @Volatile var micOverride: Boolean? = null

    /** Tests only: pretend a speech recognizer is installed (true) or not (false). */
    @Volatile var recognizerOverride: Boolean? = null

    /** The one place that asks Android whether any speech recognizer is installed. */
    fun recognizerAvailable(context: Context): Boolean =
        recognizerOverride ?: SpeechRecognizer.isRecognitionAvailable(context)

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
