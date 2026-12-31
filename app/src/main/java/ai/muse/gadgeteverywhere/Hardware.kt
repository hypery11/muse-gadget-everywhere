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

    // Attached inputs that are simply there when something listens. A Bluetooth headset is
    // not one of them: all-day Hey Muse listening stays on the built-in microphone and never
    // holds the SCO link open, so a TV whose only microphone is a headset must not offer it.
    private val externalInputs = setOf(
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
    )

    // For a call, a voice note and dictation ScoRoute selects a Bluetooth headset as the
    // communication device, so its microphone really reaches those.
    private val bluetoothInputs = setOf(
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

    private fun inputTypes(context: Context): IntArray {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        return audio?.getDevices(AudioManager.GET_DEVICES_INPUTS)?.map { it.type }?.toIntArray() ?: IntArray(0)
    }

    private fun declared(context: Context) =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE)

    /** The microphone feature, or an attached input; a stub built-in mic does not count. */
    fun micAvailable(context: Context): Boolean {
        micOverride?.let { return it }
        return micAvailable(declared(context), inputTypes(context))
    }

    /** The rule alone: a declared feature, or an attached input of an external kind. */
    fun micAvailable(declared: Boolean, inputTypes: IntArray): Boolean =
        declared || inputTypes.any { it in externalInputs }

    /** [micAvailable], or a Bluetooth headset: a call, a voice note and dictation route to it. */
    fun callMicAvailable(context: Context): Boolean {
        micOverride?.let { return it }
        return callMicAvailable(declared(context), inputTypes(context))
    }

    /** The rule alone: [micAvailable], or a Bluetooth headset input. */
    fun callMicAvailable(declared: Boolean, inputTypes: IntArray): Boolean =
        micAvailable(declared, inputTypes) || inputTypes.any { it in bluetoothInputs }

    fun cameraAvailable(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)

    fun isTv(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
}
