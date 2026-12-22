package ai.muse.gadgeteverywhere

import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.system.Os
import android.system.OsConstants

/** Fills [DeviceFacts] from this device. [paired] is what the caller knows, null when it doesn't. */
object DeviceFactsReader {
    fun read(context: Context, paired: Boolean?): DeviceFacts {
        val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        return DeviceFacts(
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
            androidRelease = Build.VERSION.RELEASE,
            sdk = Build.VERSION.SDK_INT,
            appVersion = version,
            variant = if (version.endsWith("-modern")) "modern" else "universal",
            abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty(),
            pageSize = Os.sysconf(OsConstants._SC_PAGESIZE),
            kind = when {
                Hardware.isTv(context) -> "TV"
                context.resources.configuration.smallestScreenWidthDp >= 600 -> "Tablet"
                else -> "Phone"
            },
            bluetooth = when {
                adapter == null -> "none"
                adapter.isEnabled -> "on"
                else -> "off"
            },
            advertising = Doctor.advertisingSupported(context),
            microphone = Hardware.micAvailable(context),
            camera = Hardware.cameraAvailable(context),
            touch = context.packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN),
            paired = paired,
            connected = GadgetService.lastState == "connected",
        )
    }
}
