package ai.muse.gadgeteverywhere

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

class AlarmTimesTest {
    @Test fun onlyTheMomentItWasSetForTellsThatAnAlarmWasMissed() {
        val day = 86_400_000L; val meant = 1000 * day
        assertEquals("the clock was wrong when it was set again", AlarmTimes.Due.WAIT, AlarmTimes.due(800 * day, meant, meant - 3_600_000))
        assertEquals(AlarmTimes.Due.RING, AlarmTimes.due(800 * day, meant, 800 * day + 1000))
        assertEquals(AlarmTimes.Due.RING, AlarmTimes.due(800 * day, meant, meant + 60_000))
        assertEquals(AlarmTimes.Due.MISSED, AlarmTimes.due(800 * day, meant, meant + day))
        assertEquals(AlarmTimes.Due.MISSED, AlarmTimes.due(meant, meant, meant + day))
    }

    private val taipei = TimeZone.getTimeZone("Asia/Taipei")
    private val newYork = TimeZone.getTimeZone("America/New_York")

    private fun format(zone: TimeZone) = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = zone }
    private fun at(text: String, zone: TimeZone = taipei) = format(zone).parse(text)!!.time
    private fun next(time: String, days: Set<Int>, after: Long, zone: TimeZone = taipei): String {
        val (hour, minute) = AlarmTimes.parseTime(time)
        return format(zone).format(AlarmTimes.next(hour, minute, days, after, zone))
    }

    @Test fun aTimeStillToComeIsToday() = assertEquals("2026-12-20 07:30", next("07:30", emptySet(), at("2026-12-20 06:00")))
    @Test fun aTimeThatHasPassedIsTomorrow() = assertEquals("2026-12-21 07:30", next("07:30", emptySet(), at("2026-12-20 08:00")))
    @Test fun theMomentItselfIsNotTheNextOne() = assertEquals("2026-12-21 07:30", next("07:30", emptySet(), at("2026-12-20 07:30")))
    @Test fun itRingsOnTheFullMinute() {
        val (hour, minute) = AlarmTimes.parseTime("07:30")
        assertEquals(at("2026-12-20 07:30"), AlarmTimes.next(hour, minute, emptySet(), at("2026-12-20 06:00") + 12_345, taipei))
    }

    // 2026-12-20 is a Sunday.
    @Test fun itWaitsForItsDay() = assertEquals("2026-12-21 07:30", next("07:30", setOf(1, 2, 3, 4, 5), at("2026-12-20 06:00")))
    @Test fun itsOnlyDayTodayAlreadyPassedIsNextWeek() = assertEquals("2026-12-27 07:30", next("07:30", setOf(7), at("2026-12-20 08:00")))
    @Test fun itsOnlyDayIsTodayAndStillToCome() = assertEquals("2026-12-20 07:30", next("07:30", setOf(7), at("2026-12-20 07:29")))
    @Test fun itCrossesTheYear() = assertEquals("2027-01-01 00:05", next("00:05", emptySet(), at("2026-12-31 23:59")))

    /** 02:30 does not exist on 2027-03-14 in New York. An alarm that is silent that day would be the worst answer. */
    @Test fun aTimeThatTheClockSkipsRingsOnceThatDay() {
        val first = AlarmTimes.next(2, 30, emptySet(), at("2027-03-14 00:00", newYork), newYork)
        assertEquals("2027-03-14 03:30", format(newYork).format(first))
        assertEquals("2027-03-15 02:30", next("02:30", emptySet(), first, newYork))
    }

    /** 01:30 comes twice on 2027-11-07 in New York. */
    @Test fun aTimeThatTheClockRepeatsRingsOnceThatDay() {
        val first = AlarmTimes.next(1, 30, emptySet(), at("2027-11-07 00:00", newYork), newYork)
        assertEquals("2027-11-07 01:30", format(newYork).format(first))
        assertEquals("2027-11-08 01:30", next("01:30", emptySet(), first, newYork))
    }

    @Test fun theSameTimeElsewhereIsAnotherMoment() {
        val now = at("2026-12-20 06:00")
        assertEquals("2026-12-20 07:30", next("07:30", emptySet(), now, newYork))
        assertEquals(false, AlarmTimes.next(7, 30, emptySet(), now, taipei) == AlarmTimes.next(7, 30, emptySet(), now, newYork))
    }

    @Test fun timesAreReadStrictly() {
        assertEquals(7 to 5, AlarmTimes.parseTime("07:05"))
        assertEquals(7 to 5, AlarmTimes.parseTime("7:05"))
        assertEquals(0 to 0, AlarmTimes.parseTime("00:00"))
        for (bad in listOf("", "7", "24:00", "07:60", "7:5", "07:30 pm", "-1:00", "07:30:00", "\u0667:\u0663\u0660"))
            assertThrows(bad, IllegalArgumentException::class.java) { AlarmTimes.parseTime(bad) }
    }

    @Test fun daysAreReadAndNamedInOrder() {
        assertEquals(setOf(1, 7), AlarmTimes.parseDays(listOf("sun", "Mon", "sun")))
        assertEquals(listOf("mon", "sun"), AlarmTimes.dayNames(setOf(7, 1)))
        assertEquals(emptySet<Int>(), AlarmTimes.parseDays(emptyList()))
        assertThrows(IllegalArgumentException::class.java) { AlarmTimes.parseDays(listOf("monday")) }
    }

    @Test fun aLateAlarmRingsForAWhileAndIsThenMissed() {
        val at = at("2026-12-20 07:30")
        assertEquals(AlarmTimes.Due.WAIT, AlarmTimes.due(at, at - 1))
        assertEquals(AlarmTimes.Due.RING, AlarmTimes.due(at, at))
        assertEquals(AlarmTimes.Due.RING, AlarmTimes.due(at, at + AlarmTimes.LATE_MS))
        assertEquals(AlarmTimes.Due.MISSED, AlarmTimes.due(at, at + AlarmTimes.LATE_MS + 1))
    }
}
