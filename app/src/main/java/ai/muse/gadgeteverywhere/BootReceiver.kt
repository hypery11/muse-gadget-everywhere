package ai.muse.gadgeteverywhere

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.io.File

/** Restart the service at boot and after an app update, but only once the device has paired. */
class BootReceiver : BroadcastReceiver() {
    companion object {
        fun shouldStart(action: String?, paired: Boolean): Boolean =
            paired && (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED)

        /** A service started from here has no microphone, so Hey Muse waits for the app to be opened and a notice says so. */
        internal fun handle(context: Context, action: String?, paired: Boolean) {
            if (!shouldStart(action, paired)) return
            WakeWord.deviceRestarted()
            GadgetService.start(context)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        handle(context, intent.action, File(context.filesDir, "musegadget/pairing.json").exists())
    }
}
