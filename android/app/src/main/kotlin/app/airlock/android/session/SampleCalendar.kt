package app.airlock.android.session

import app.airlock.core.Tools
import java.time.LocalDate

/**
 * A fictional calendar for trying "Propose a meeting time" without real data (Settings → Private tools, demo mode). Port of
 * web/src/app/sampleCalendar.ts: built relative to today so "next week" always has a believable mix of busy and free time;
 * floating local times, so it reads the same in every time zone. Only its busy times are ever kept.
 */
object SampleCalendar {
    private fun pad(n: Int) = n.toString().padStart(2, '0')
    private fun date(c: LocalDate) = "${c.year}${pad(c.monthValue)}${pad(c.dayOfMonth)}"
    private fun stamp(c: LocalDate, h: Int, mi: Int = 0) = "${date(c)}T${pad(h)}${pad(mi)}00"

    fun ics(now: Long, tz: String): String {
        val mon = Tools.nextMonday(now, tz)
        fun day(offset: Int): LocalDate = mon.plusDays(offset.toLong())
        fun ev(uid: String, summary: String, start: String, end: String, extra: List<String> = emptyList()) = listOf(
            "BEGIN:VEVENT", "UID:$uid@sample.airlock", "DTSTART${if (start.length == 8) ";VALUE=DATE" else ""}:$start", "DTEND${if (end.length == 8) ";VALUE=DATE" else ""}:$end", "SUMMARY:$summary",
        ) + extra + "END:VEVENT"
        return (
            listOf("BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Airlock//Sample calendar (fictional)//EN") +
                ev("standup", "Team stand-up", stamp(day(-7), 9), stamp(day(-7), 9, 30), listOf("RRULE:FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR")) +
                ev("workshop", "Planning workshop", stamp(day(0), 9, 30), stamp(day(0), 17)) +
                ev("dentist", "Dentist", stamp(day(1), 10), stamp(day(1), 11, 30)) +
                ev("review", "Design review", stamp(day(1), 13), stamp(day(1), 15)) +
                ev("focus", "Focus time", stamp(day(2), 9, 30), stamp(day(2), 14)) +
                ev("away", "Day off", date(day(3)), date(day(4))) +
                ev("lunch", "Lunch with a friend", stamp(day(4), 12), stamp(day(4), 13, 30)) +
                ev("call", "Weekly call", stamp(day(4), 15), stamp(day(4), 17)) +
                "END:VCALENDAR"
            ).joinToString("\r\n")
    }
}
