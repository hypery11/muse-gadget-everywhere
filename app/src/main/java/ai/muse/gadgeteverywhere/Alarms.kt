package ai.muse.gadgeteverywhere

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/** An alarm for a time of day, or with [hour] null something that rings once: a timer, or an alarm that was snoozed. */
data class Alarm(
    val id: String, val label: String, val hour: Int?, val minute: Int, val days: Set<Int>,
    /** When it rings next. */
    val at: Long,
    /** The same moment on the clock that nobody can set, and the boot that clock belongs to; for a timer. */
    val elapsedAt: Long = 0, val boot: Int = 0,
    /** For a time of day: the moment it was set for, and in which time zone. [at] is another one while the clock is wrong. */
    val meant: Long = at, val zone: String = "",
) {
    val isTimer get() = hour == null

    fun stored(): JSONObject = JSONObject().put("id", id).put("label", label).put("hour", hour ?: JSONObject.NULL).put("minute", minute)
        .put("days", JSONArray(days.sorted())).put("at", at).put("elapsed_at", elapsedAt).put("boot", boot)
        .put("meant", meant).put("zone", zone)

    /** What Muse and the app's own list are told. */
    fun described(now: Long): JSONObject = JSONObject().put("id", id).put("label", label).put("kind", if (isTimer) "timer" else "alarm").apply {
        if (hour != null) put("time", String.format(Locale.ROOT, "%02d:%02d", hour, minute)).put("days", JSONArray(AlarmTimes.dayNames(days)))
        put("rings_at", date(at)).put("rings_in_s", (at - now).coerceAtLeast(0) / 1000)
    }

    companion object {
        fun date(at: Long): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZZZZZ", Locale.ROOT).format(Date(at))

        fun read(json: JSONObject): Alarm {
            val days = json.getJSONArray("days")
            return Alarm(json.getString("id"), json.getString("label"), if (json.isNull("hour")) null else json.getInt("hour"), json.getInt("minute"),
                (0 until days.length()).map { days.getInt(it) }.toSet(), json.getLong("at"), json.optLong("elapsed_at"), json.optInt("boot"),
                json.getLong("meant"), json.getString("zone"))
        }
    }
}

/**
 * The alarms and timers of this device. Android's alarm clock wakes it for them, so they ring without a network, without Muse and
 * while the service is stopped. They are kept in the app's private settings, because Android forgets its alarms at a restart;
 * [restore] sets them again then, and when the clock or the time zone changes. Main thread only.
 */
object Alarms {
    const val MAX = 50
    const val MAX_TIMER_S = 7 * 86_400
    private const val TAG = "Alarms"
    private const val STORE = "alarms"
    private const val SET = "json"
    /** Missed ones that Muse was not told of, because the service was not there yet, and ones that nobody has seen in the app's list. */
    private const val UNTOLD = "untold"
    private const val UNSEEN = "unseen"
    private const val MAX_MISSED = 20
    /** Android 15 lets no sound start from the broadcast after a boot, so what is due then is an alarm a moment later. */
    private const val SOON_MS = 2000L

    @Volatile internal var now: () -> Long = { System.currentTimeMillis() }
    @Volatile internal var snoozeMs = 9 * 60_000L
    /** Tells Muse's side about an alarm; false when the service does not run. Tests listen in. */
    @Volatile internal var report: (String, JSONObject) -> Boolean = { type, data -> DeviceBridge.current?.run { emit(type, data); true } ?: false }

    fun all(context: Context): List<Alarm> = read(context, SET).sortedBy { it.at }

    private fun read(context: Context, key: String): List<Alarm> = try {
        val saved = JSONArray(context.getSharedPreferences(STORE, Context.MODE_PRIVATE).getString(key, "[]"))
        (0 until saved.length()).map { Alarm.read(saved.getJSONObject(it)) }
    } catch (e: Exception) {
        Log.w(TAG, "could not read the alarms: ${e.javaClass.simpleName}")
        emptyList()
    }

    fun next(context: Context): Alarm? = all(context).firstOrNull()

    private fun save(context: Context, alarms: List<Alarm>, key: String = SET) {
        val json = JSONArray().apply { alarms.forEach { put(it.stored()) } }
        check(context.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit().putString(key, json.toString()).commit()) { "could not save the alarm" }
    }

    /** Rings at [time] on [days], or once at the next such time without them. */
    fun setAlarm(context: Context, time: String, days: List<String>, label: String): Alarm {
        val (hour, minute) = AlarmTimes.parseTime(time)
        val on = AlarmTimes.parseDays(days)
        val zone = TimeZone.getDefault()
        return add(context, Alarm(UUID.randomUUID().toString(), checked(label), hour, minute, on, AlarmTimes.next(hour, minute, on, now(), zone), zone = zone.id))
    }

    fun setTimer(context: Context, seconds: Int, label: String): Alarm {
        require(seconds in 1..MAX_TIMER_S) { "seconds must be 1..$MAX_TIMER_S" }
        return add(context, once(context, checked(label), seconds * 1000L))
    }

    private fun checked(label: String): String {
        require(label.length <= 100) { "label must be 100 characters or less" }
        return label.trim()
    }

    private fun once(context: Context, label: String, inMs: Long) =
        Alarm(UUID.randomUUID().toString(), label, null, 0, emptySet(), now() + inMs, SystemClock.elapsedRealtime() + inMs, boot(context))

    private fun boot(context: Context) = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)

    private fun add(context: Context, alarm: Alarm, snoozed: Boolean = false): Alarm {
        val before = all(context)
        require(snoozed || before.size < MAX) { "at most $MAX alarms and timers" }   // one that rings must not get lost for that
        save(context, before + alarm)
        schedule(context, alarm)
        return alarm
    }

    fun delete(context: Context, id: String): Boolean {
        val before = all(context)
        val gone = before.firstOrNull { it.id == id } ?: return false
        save(context, before - gone)
        manager(context).cancel(intent(context, gone.id))
        return true
    }

    fun snooze(context: Context, alarms: List<Alarm>) = alarms.forEach { add(context, once(context, it.label, snoozeMs), snoozed = true) }

    /** Android's alarm for [id] went off. */
    internal fun fired(context: Context, id: String) {
        val alarm = all(context).firstOrNull { it.id == id } ?: return   // deleted meanwhile
        look(context, alarm) { settle(context, it); Ringer.ring(context, it) }
    }

    /** What the clock of now makes of [alarm]: it is missed, it is time to [ring], or it is set again. */
    private fun look(context: Context, alarm: Alarm, ring: (Alarm) -> Unit) {
        val now = now()
        if (alarm.hour == null) {
            // What is left of a timer stays the same, whatever the clock says.
            val at = if (alarm.boot == boot(context)) now + (alarm.elapsedAt - SystemClock.elapsedRealtime()) else alarm.at
            val moved = alarm.copy(at = at, meant = at)
            when (AlarmTimes.due(at, now)) {
                AlarmTimes.Due.MISSED -> missed(context, moved)
                AlarmTimes.Due.RING -> ring(moved)
                AlarmTimes.Due.WAIT -> set(context, alarm, moved)
            }
            return
        }
        when (AlarmTimes.due(alarm.at, alarm.meant, now)) {
            AlarmTimes.Due.MISSED -> missed(context, alarm.copy(at = alarm.meant))
            AlarmTimes.Due.RING -> ring(alarm)
            AlarmTimes.Due.WAIT -> {
                val zone = TimeZone.getDefault()
                val at = AlarmTimes.next(alarm.hour, alarm.minute, alarm.days, now, zone)
                set(context, alarm, if (zone.id == alarm.zone) alarm.copy(at = at) else alarm.copy(at = at, meant = at, zone = zone.id))
            }
        }
    }

    private fun set(context: Context, before: Alarm, after: Alarm) {
        if (after != before) save(context, all(context).map { if (it.id == after.id) after else it })
        schedule(context, after)
    }

    /** It has had its turn: an alarm with days waits for the next one, everything else is done. */
    private fun settle(context: Context, alarm: Alarm) {
        manager(context).cancel(intent(context, alarm.id))   // Android may still have it, when it was the clock that was moved
        val others = all(context).filter { it.id != alarm.id }
        if (alarm.hour == null || alarm.days.isEmpty()) { save(context, others); return }
        val zone = TimeZone.getDefault()
        val at = AlarmTimes.next(alarm.hour, alarm.minute, alarm.days, now(), zone)
        val again = alarm.copy(at = at, meant = at, zone = zone.id)
        save(context, others + again)
        schedule(context, again)
    }

    private fun missed(context: Context, alarm: Alarm) {
        settle(context, alarm)
        RingerService.showMissed(context, alarm)
        save(context, (read(context, UNSEEN) + alarm).takeLast(MAX_MISSED), UNSEEN)
        // After a restart this comes before the service.
        if (!tell(alarm)) save(context, (read(context, UNTOLD) + alarm).takeLast(MAX_MISSED), UNTOLD)
    }

    private fun tell(alarm: Alarm) = report("alarm.missed", JSONObject().put("id", alarm.id).put("label", alarm.label).put("was_due", Alarm.date(alarm.at)))

    /** The service is there now. */
    internal fun tellMissed(context: Context) {
        val left = read(context, UNTOLD)
        if (left.isNotEmpty()) save(context, left.filterNot { tell(it) }, UNTOLD)
    }

    /** For the app's list: a TV has no notification that shows them. */
    fun missed(context: Context): List<Alarm> = read(context, UNSEEN)
    fun missedSeen(context: Context) { if (missed(context).isNotEmpty()) save(context, emptyList(), UNSEEN) }

    /** Sets every alarm again: after a restart or an update, and when the clock or the time zone has changed. */
    internal fun restore(context: Context) = all(context).forEach { alarm -> look(context, alarm) { schedule(context, it, now() + SOON_MS) } }

    fun exact(context: Context): Boolean = Build.VERSION.SDK_INT < 31 || manager(context).canScheduleExactAlarms()

    private fun manager(context: Context) = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    private fun intent(context: Context, id: String): PendingIntent = PendingIntent.getBroadcast(context, 0,
        // The id is in the address, because two intents that differ only in their extras are the same to Android.
        Intent(context, AlarmReceiver::class.java).setAction(AlarmReceiver.RING).setData(Uri.parse("alarm:$id")),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun schedule(context: Context, alarm: Alarm, at: Long = alarm.at) {
        val ring = intent(context, alarm.id)
        val show = PendingIntent.getActivity(context, 0, Intent(context, AlarmsActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        try {
            if (exact(context)) { manager(context).setAlarmClock(AlarmManager.AlarmClockInfo(at, show), ring); return }
        } catch (_: SecurityException) { }   // taken away since it was asked
        manager(context).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, ring)
    }
}

/** Android's alarm clock, and the system's word that its alarms are gone or that the clock is another one. */
class AlarmReceiver : BroadcastReceiver() {
    companion object { const val RING = "ai.muse.gadgeteverywhere.action.RING" }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            RING -> Alarms.fired(context.applicationContext, intent.data?.schemeSpecificPart ?: return)
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED -> Alarms.restore(context.applicationContext)
        }
    }
}
