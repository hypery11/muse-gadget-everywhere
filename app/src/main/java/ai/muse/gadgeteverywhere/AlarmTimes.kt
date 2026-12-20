package ai.muse.gadgeteverywhere

import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

/** When alarms ring. No Android and no clock of its own, so that plain tests can ask about any day and any time zone. */
object AlarmTimes {
    /** The device was off or the clock was moved: an alarm that is later than this is told as missed, and does not ring. */
    const val LATE_MS = 10 * 60_000L

    enum class Due { WAIT, RING, MISSED }

    private val TIME = Regex("([01]?[0-9]|2[0-3]):([0-5][0-9])")
    private val DAYS = listOf("mon", "tue", "wed", "thu", "fri", "sat", "sun")

    /** "07:30" as hour and minute. */
    fun parseTime(text: String): Pair<Int, Int> {
        val match = requireNotNull(TIME.matchEntire(text)) { "time must be HH:MM on the 24-hour clock" }
        return match.groupValues[1].toInt() to match.groupValues[2].toInt()
    }

    /** 1 for Monday to 7 for Sunday. */
    fun parseDays(names: List<String>): Set<Int> = names.map { name ->
        val index = DAYS.indexOf(name.lowercase(Locale.ROOT))
        require(index >= 0) { "days must be mon, tue, wed, thu, fri, sat or sun" }
        index + 1
    }.toSet()

    fun dayNames(days: Set<Int>): List<String> = DAYS.filterIndexed { index, _ -> index + 1 in days }

    /**
     * The first time after [after] that a clock in [zone] shows this time, on one of [days], or on any day without them. On a
     * day whose clock skips the time it is that much later, and on one that shows it twice it is one of the two.
     */
    fun next(hour: Int, minute: Int, days: Set<Int>, after: Long, zone: TimeZone): Long {
        val calendar = GregorianCalendar(zone, Locale.US)
        for (ahead in 0..8) {
            calendar.timeInMillis = after
            calendar.add(Calendar.DAY_OF_MONTH, ahead)
            calendar.set(Calendar.HOUR_OF_DAY, hour); calendar.set(Calendar.MINUTE, minute)
            calendar.set(Calendar.SECOND, 0); calendar.set(Calendar.MILLISECOND, 0)
            val at = calendar.timeInMillis
            val day = (calendar.get(Calendar.DAY_OF_WEEK) + 5) % 7 + 1
            if (at > after && (days.isEmpty() || day in days)) return at
        }
        error("no such day")
    }

    fun due(at: Long, now: Long): Due = when {
        now < at -> Due.WAIT
        now - at <= LATE_MS -> Due.RING
        else -> Due.MISSED
    }

    /**
     * The same for an alarm that was set for the moment [meant] and, on the clock of now, comes at [at]. A box whose clock has no
     * battery starts with a date long past and gets the right one from the network later: [at] follows every such clock, so
     * only [meant] can tell that an alarm was missed.
     */
    fun due(at: Long, meant: Long, now: Long): Due = if (due(at, now) == Due.RING) Due.RING else due(meant, now)
}
