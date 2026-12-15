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
    }

    override fun onReceive(context: Context, intent: Intent) {
        val paired = File(context.filesDir, "musegadget/pairing.json").exists()
        if (shouldStart(intent.action, paired)) GadgetService.start(context)
    }
}
