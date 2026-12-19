package ai.muse.gadgeteverywhere

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.system.Os
import android.widget.Toast
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform

/** App-startup prerequisites shared by every entry point. */
object Startup {
    /** Boot the Chaquopy runtime once; safe to call from any thread. */
    @Synchronized
    fun ensurePython(context: Context) {
        if (Python.isStarted()) return
        // Python's os.environ is the process environment as it is when the
        // interpreter starts; androidtv.compat reads this to find libopus and
        // the wake word engine.
        Os.setenv("MUSE_NATIVE_LIB_DIR", context.applicationInfo.nativeLibraryDir, true)
        Python.start(AndroidPlatform(context))
    }

    /** The system page that allows showing above other apps; some builds have none, and then this says so. */
    fun openOverlaySettings(activity: Activity) = openSettings(activity,
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${activity.packageName}")))

    /** The system page for this app's notifications; before Android 8 there is none, and the page about the app has them. */
    fun openNotificationSettings(activity: Activity) = openSettings(activity,
        if (Build.VERSION.SDK_INT >= 26) Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
        else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${activity.packageName}")))

    /**
     * The battery exemption: ask Android directly, so one tap shows the "Allow" dialog for this app. Where a build
     * has no such page, fall back to the whole list; and where it has neither, [openSettings] says so.
     */
    // Staying connected in the background is this app's main job, and the user's own tap on a button starts this.
    @SuppressLint("BatteryLife")
    fun openBatterySettings(activity: Activity, start: (Intent) -> Unit = activity::startActivity) {
        val power = activity.getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!power.isIgnoringBatteryOptimizations(activity.packageName)) {
            try {
                start(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.fromParts("package", activity.packageName, null)))
                return
            } catch (_: ActivityNotFoundException) {
                // Not on this build: the list below is the next best page.
            } catch (_: SecurityException) {
                // Here but closed to other apps, which is the same to us.
            }
        }
        openSettings(activity, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), start)
    }

    /**
     * Open a system settings page that may not exist on this build
     * (TVs often lack the battery-exemption list). Never crash: say so.
     */
    fun openSettings(activity: Activity, intent: Intent, start: (Intent) -> Unit = activity::startActivity) {
        try {
            start(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(activity, R.string.probe_settings_missing, Toast.LENGTH_LONG).show()
        } catch (_: SecurityException) {
            Toast.makeText(activity, R.string.probe_settings_missing, Toast.LENGTH_LONG).show()   // closed to other apps
        }
    }

    /** BLE permissions the pairing window needs (Android 12+ runtime model). */
    val BLE_PERMISSIONS: Array<String> =
        if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT,
            )
        } else {
            emptyArray()
        }

    /** Subset of [BLE_PERMISSIONS] the user hasn't granted yet. */
    fun missingBlePermissions(activity: Context): List<String> =
        missingPermissions(activity, BLE_PERMISSIONS)

    /** Notification runtime permission (Android 13+). The foreground
     *  service's own notification is exempt, but the service-ERROR alert
     *  (`showError`, plain `notify`) needs this grant to be seen. */
    val NOTIFICATION_PERMISSIONS: Array<String> =
        if (Build.VERSION.SDK_INT >= 33) {
            arrayOf(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            emptyArray()
        }

    /** Subset of [perms] the user hasn't granted yet (23+ API). */
    fun missingPermissions(activity: Context, perms: Array<String>): List<String> =
        perms.filter {
            activity.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
}
