package ai.muse.gadgeteverywhere

import android.content.Context
import android.text.format.DateUtils
import org.json.JSONObject
import java.util.IllegalFormatException

/**
 * A health check row in the language of a [Context]. Android's own checks ([Doctor]) carry their string resources and
 * arguments; the service side's (androidtv/doctor.py) carry keys, looked up in the tables below. A key that is not
 * there shows the English that doctor.py wrote, which is also what the report says.
 */
object HealthText {
    // androidtv/tests/test_health_check.py reads these tables: every key doctor.py sends is in them, with its English.
    private val NAMES = mapOf(
        "pairing" to R.string.health_name_pairing,
        "sdk_token" to R.string.health_name_sdk_token,
        "service" to R.string.health_name_service,
        "network" to R.string.health_name_network,
        "root_cas" to R.string.health_name_root_cas,
        "clock" to R.string.health_name_clock,
    )
    private val DETAILS = mapOf(
        "service_connected" to R.string.health_detail_service_connected,
        "service_waiting" to R.string.health_detail_service_waiting,
        "service_unpaired" to R.string.health_detail_service_unpaired,
        "service_stopped" to R.string.health_detail_service_stopped,
        "service_error" to R.string.health_detail_service_error,
        "service_unknown" to R.string.health_detail_service_unknown,
        "clock_unreachable" to R.string.health_detail_clock_unreachable,
        "clock_missing" to R.string.health_detail_clock_missing,
        "clock_off" to R.plurals.health_detail_clock_off,
        "clock_ok" to R.string.health_detail_clock_ok,
    )
    private val NEXTS = mapOf(
        "pairing_ok" to R.string.health_next_pairing_ok,
        "pairing_fix" to R.string.health_next_pairing_fix,
        "token_ok" to R.string.health_next_token_ok,
        "token_fix" to R.string.health_next_token_fix,
        "tcp_ok" to R.string.health_next_tcp_ok,
        "tcp_fix" to R.string.health_next_tcp_fix,
        "cas_ok" to R.string.health_next_cas_ok,
        "cas_fix" to R.string.health_next_cas_fix,
        "generic_fix" to R.string.health_next_generic_fix,
        "service_wait" to R.string.health_next_service_wait,
        "service_pair" to R.string.health_next_service_pair,
        "service_start" to R.string.health_next_service_start,
        "service_start_report" to R.string.health_next_service_start_report,
        "service_start_if" to R.string.health_next_service_start_if,
        "clock_fix_network" to R.string.health_next_clock_fix_network,
        "clock_check" to R.string.health_next_clock_check,
        "clock_auto" to R.string.health_next_clock_auto,
    )
    /** What the service is doing, in service_waiting: doctor.py sends the English word, which the report keeps. */
    private val STATES = mapOf(
        "connecting" to R.string.health_state_connecting,
        "reconnecting" to R.string.health_state_reconnecting,
        "starting" to R.string.health_state_starting,
    )

    /** The name, the detail and the next step ("" for none) of [check]. */
    fun render(context: Context, check: JSONObject): Triple<String, String, String> {
        val args = check.optJSONArray("args")?.let { list -> Array<Any>(list.length()) { list.get(it) } } ?: emptyArray()
        val nameRes = check.optInt("name_res")
        if (nameRes != 0) {
            val next = check.optInt("next_res")
            return Triple(
                context.getString(nameRes),
                text(context, check.optInt("detail_res"), args) ?: check.optString("detail"),
                if (next == 0) "" else context.getString(next),
            )
        }
        val name = NAMES[check.optString("key")]?.let(context::getString) ?: check.optString("name")
        if (check.optString("detail_key") == "service_waiting")
            (args.firstOrNull() as? String)?.let { STATES[it] }?.let { args[0] = context.getString(it) }
        var detail = DETAILS[check.optString("detail_key")]?.let { text(context, it, args) }
            ?.let { sentence -> registered(context, sentence, check.optLong("registered_at")) }
            ?: check.optString("detail")   // with whatever doctor.py added in English
        val tail = check.optString("device_tail")
        if (tail.isNotEmpty()) {
            // doctor.py put the same sentence in English after upstream's words, which stay English.
            val english = Locales.english(context).getString(R.string.health_device_tail, "", tail)
            detail = context.getString(R.string.health_device_tail, detail.removeSuffix(english), tail)
        }
        val next = NEXTS[check.optString("next_key")]?.let(context::getString) ?: check.optString("next")
        return Triple(name, detail, next)
    }

    /** The word for a check's result: ok, warn or fail. */
    fun status(context: Context, status: String): String = when (status) {
        "ok" -> context.getString(R.string.health_status_ok)
        "warn" -> context.getString(R.string.health_status_warn)
        "fail" -> context.getString(R.string.health_status_fail)
        else -> status.uppercase()
    }

    /** A string or, counted by the first argument, a plural; null when the arguments do not fit it. */
    private fun text(context: Context, id: Int, args: Array<Any>): String? = try {
        if (context.resources.getResourceTypeName(id) == "plurals")
            context.resources.getQuantityString(id, (args.firstOrNull() as? Number)?.toInt() ?: 0, *args)
        else context.getString(id, *args)
    } catch (_: IllegalFormatException) { null }

    /** [sentence], and when the service last registered with Muse: [at] in seconds, 0 for never. Never later than now. */
    private fun registered(context: Context, sentence: String, at: Long): String {
        if (at <= 0) return sentence
        val now = System.currentTimeMillis()
        val ago = DateUtils.getRelativeTimeSpanString(minOf(at * 1000, now), now, DateUtils.SECOND_IN_MILLIS)
        return context.getString(R.string.health_registered, sentence, ago)
    }
}
