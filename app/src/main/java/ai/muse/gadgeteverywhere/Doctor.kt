package ai.muse.gadgeteverywhere

import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The health-check items only Android can answer. The Python side adds pairing, network and clock. Worker threads only.
 * Each item has its name, detail and next step in English for the report, and their string resources and arguments for
 * the screen ([HealthText]).
 */
object Doctor {
    private fun item(name: Int, status: String, detail: Int, next: Int = 0, vararg args: Any): JSONObject =
        JSONObject().put("status", status).put("name_res", name).put("detail_res", detail).put("next_res", next)
            .put("args", JSONArray(args.toList()))

    fun androidChecks(context: Context): JSONArray {
        val english = Locales.english(context)
        val checks = JSONArray()
        for (build in listOf(::notifications, ::bluetooth, ::advertising, ::battery, ::autoStart, ::microphone, ::heyMuse, ::videoCalls, ::camera, ::proxy)) {
            val check = try { build(context) } catch (_: RuntimeException) {
                item(R.string.doctor_check_unknown, "warn", R.string.doctor_unknown_detail)
            }
            val (name, detail, next) = HealthText.render(english, check)
            checks.put(check.put("name", name).put("detail", detail).put("next", next))
        }
        return checks
    }

    private fun notifications(context: Context): JSONObject {
        val missing = Startup.missingPermissions(context, Startup.NOTIFICATION_PERMISSIONS).isNotEmpty() ||
            !(context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).areNotificationsEnabled()
        return if (missing) item(R.string.doctor_notifications, "warn", R.string.doctor_notifications_off, R.string.doctor_notifications_next)
        else item(R.string.doctor_notifications, "ok", R.string.doctor_notifications_on)
    }

    private fun adapter(context: Context) = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private fun bluetooth(context: Context): JSONObject {
        if (Startup.missingBlePermissions(context).isNotEmpty())
            return item(R.string.doctor_bluetooth, "warn", R.string.doctor_bluetooth_permission, R.string.doctor_bluetooth_permission_next)
        val adapter = adapter(context) ?: return item(R.string.doctor_bluetooth, "fail", R.string.doctor_bluetooth_none, R.string.doctor_bluetooth_none_next)
        return if (adapter.isEnabled) item(R.string.doctor_bluetooth, "ok", R.string.doctor_bluetooth_on)
        else item(R.string.doctor_bluetooth, "warn", R.string.doctor_bluetooth_off, R.string.doctor_bluetooth_off_next)
    }

    /** Whether this device can advertise over Bluetooth LE; null when that can't be told now (no permission, or Bluetooth off). */
    internal fun advertisingSupported(context: Context): Boolean? {
        if (Startup.missingBlePermissions(context).isNotEmpty()) return null
        val adapter = adapter(context) ?: return false
        return if (adapter.isEnabled) adapter.bluetoothLeAdvertiser != null else null
    }

    /**
     * [advertisingSupported] for the report and its self-test: null too where Android throws instead of answering, as some
     * devices do with a SecurityException. The health check's own row says such a failure in its own way.
     */
    internal fun advertisingOrNull(context: Context): Boolean? =
        try { advertisingSupported(context) } catch (_: RuntimeException) { null }

    private fun advertising(context: Context): JSONObject = when (advertisingSupported(context)) {
        true -> item(R.string.doctor_advertising, "ok", R.string.doctor_advertising_yes)
        false ->
            if (adapter(context) == null) item(R.string.doctor_advertising, "fail", R.string.doctor_bluetooth_none, R.string.doctor_bluetooth_none_next)
            else item(R.string.doctor_advertising, "fail", R.string.doctor_advertising_no, R.string.doctor_advertising_no_next)
        null ->
            if (Startup.missingBlePermissions(context).isNotEmpty())
                item(R.string.doctor_advertising, "warn", R.string.doctor_bluetooth_permission, R.string.doctor_bluetooth_permission_next)
            else item(R.string.doctor_advertising, "warn", R.string.doctor_bluetooth_off, R.string.doctor_bluetooth_off_next)
    }

    private fun battery(context: Context): JSONObject {
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return if (power.isIgnoringBatteryOptimizations(context.packageName)) item(R.string.doctor_battery, "ok", R.string.doctor_battery_free)
        else item(R.string.doctor_battery, "warn", R.string.doctor_battery_limited, R.string.doctor_battery_next)
    }

    private fun autoStart(context: Context): JSONObject =
        if (File(context.filesDir, "musegadget/pairing.json").exists()) item(R.string.doctor_autostart, "ok", R.string.doctor_autostart_ready)
        else item(R.string.doctor_autostart, "warn", R.string.doctor_autostart_unpaired, R.string.doctor_autostart_next)

    private fun microphone(context: Context): JSONObject =
        if (Hardware.micAvailable(context)) item(R.string.doctor_microphone, "ok", R.string.doctor_microphone_yes)
        else item(R.string.doctor_microphone, "warn", R.string.doctor_microphone_no, R.string.doctor_optional_next)

    private fun heyMuse(context: Context) = voiceFeature(context, R.string.doctor_wake, WakeWord.checkStatus())

    private fun videoCalls(context: Context) = voiceFeature(context, R.string.doctor_video, CallSession.videoStatus.check())

    /** What needs a microphone and a native library, whose [status] is asked for above and loads it the first time. A failure is named by its class only. */
    private fun voiceFeature(context: Context, name: Int, status: JSONObject): JSONObject {
        return when {
            !status.optBoolean("ok") -> item(name, "warn", R.string.doctor_wake_no, R.string.doctor_optional_next, status.optString("error"))
            !Hardware.micAvailable(context) -> item(name, "warn", R.string.doctor_wake_no_mic, R.string.doctor_optional_next)
            else -> item(name, "ok", R.string.doctor_wake_yes)
        }
    }

    private fun camera(context: Context): JSONObject =
        if (Hardware.cameraAvailable(context)) item(R.string.doctor_camera, "ok", R.string.doctor_camera_yes)
        else item(R.string.doctor_camera, "warn", R.string.doctor_camera_no, R.string.doctor_optional_next)

    private fun proxy(context: Context): JSONObject {
        if (ProxyEnv.usesPac(context)) return item(R.string.doctor_proxy, "warn", R.string.doctor_proxy_pac, R.string.doctor_proxy_pac_next)
        val (url, _) = ProxyEnv.current(context)
        return if (url.isEmpty()) item(R.string.doctor_proxy, "ok", R.string.doctor_proxy_none, R.string.doctor_proxy_restart)
        else item(R.string.doctor_proxy, "ok", R.string.doctor_proxy_set, R.string.doctor_proxy_restart, android.net.Uri.parse(url).let { "${it.host}:${it.port}" })
    }
}
