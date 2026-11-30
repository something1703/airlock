// Private tools (docs/02-ARCHITECTURE.md §6.3, docs/04-PROMPTS.md §6) — a port of web/src/engine/tools.ts.
//
// The cloud model answering a *sealed* request may ask for help from tools that run on this device:
//   today_context   — today's date and the coming days (no time zone or location: those are quasi-identifiers)
//   get_entity_role — the role behind a placeholder ("the user's landlord"), never the real value
//   find_free_slots — free times from a calendar the user imported (.ics, parsed here, never uploaded); only free
//                     ranges leave, never event titles, places or attendees (titles aren't even parsed)
// Every call asks the user first (ConsentBroker). Every result — including refusals — goes through
// EgressGate.sealToolResult before it is returned to the model (INV-5).
package app.airlock.core

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.ceil
import kotlin.math.roundToLong

// MARK: Engine contract (function calling)

enum class ToolName(val wire: String) {
    TODAY_CONTEXT("today_context"), FIND_FREE_SLOTS("find_free_slots"), GET_ENTITY_ROLE("get_entity_role");

    companion object {
        fun fromWire(s: String): ToolName? = entries.firstOrNull { it.wire == s }
    }
}

/** One parameter of a tool: `type` is "string" or "integer". */
data class ToolParam(val type: String, val description: String)

/** A function the cloud model may call. Plain data: the Firebase engine maps it to the SDK's declaration. */
data class ToolDeclaration(val name: ToolName, val description: String, val properties: Map<String, ToolParam> = emptyMap(), val required: List<String> = emptyList())

/** A function call the model asked for. `args` came from the cloud: untrusted input (strings, numbers, booleans, lists, maps, null). */
data class ToolCall(val id: String?, val name: String, val args: Map<String, Any?>?)

/**
 * A function response that passed [EgressGate.sealToolResult] (INV-5). `sealed.value` is the JSON object sent back to the
 * model — the type makes it impossible to hand an engine an unchecked tool result.
 */
class SealedToolResponse(val id: String?, val name: String, val sealed: SealedText)

/** One model turn in a tool conversation: its text, and any function calls it asked for. */
data class ToolTurn(val text: String, val calls: List<ToolCall>, val modelVersion: String, val ranOnDevice: Boolean)

/** One multi-turn tool conversation about one sealed request (INV-4: never reused for another request). */
interface ToolChat {
    suspend fun send(sealed: SealedText, task: TaskSpec, history: SealedHistory?, onText: ((String) -> Unit)? = null): ToolTurn
    suspend fun respond(results: List<SealedToolResponse>, onText: ((String) -> Unit)? = null): ToolTurn
}

/** Cloud-only engine with function calling. Accepts only sealed text and sealed tool responses (INV-1, INV-5). */
interface ToolEngine {
    val route: Route
    fun chat(declarations: List<ToolDeclaration>, addendum: String): ToolChat
}

// MARK: Calendar data (what Airlock keeps of an imported .ics: busy times only)

/** An iCalendar time. `zone` is [UTC], [FLOATING] (read in the user's zone) or an IANA zone id. */
@Serializable
data class IcsTime(val y: Int, val m: Int, val d: Int, val h: Int = 0, val mi: Int = 0, val s: Int = 0, val zone: String = FLOATING, val allDay: Boolean = false) {
    val date: LocalDate get() = LocalDate.of(y, m, d)
    val dateTime: LocalDateTime get() = LocalDateTime.of(y, m, d, h, mi, s)

    companion object {
        const val UTC = "utc"
        const val FLOATING = "floating"
    }
}

/** `byDay`: weekday (0 = Sunday) with the ordinal for MONTHLY ("2TU" → n = 2, "-1FR" → n = -1, plain → 0). */
@Serializable
data class ByDay(val wd: Int, val n: Int)

@Serializable
data class RRule(val freq: String, val interval: Int, val count: Int? = null, val until: IcsTime? = null, val byDay: List<ByDay> = emptyList(), val byMonthDay: List<Int> = emptyList())

/** A busy block. Deliberately no title, description, location, organiser or attendees. */
@Serializable
data class BusyEvent(val start: IcsTime, /** Timed events: length in ms. */ val durationMs: Long, /** All-day events: number of days. */ val days: Int, val rrule: RRule? = null, val exdates: List<IcsTime> = emptyList())

/** Stored encrypted on this device, never synced. `skipped`: events ignored (cancelled, marked free, or unreadable). */
@Serializable
data class CalendarData(val v: Int = 1, val importedAt: Long, val events: List<BusyEvent>, val skipped: Int)

/** A busy or free interval in epoch milliseconds, half-open. */
data class Interval(val start: Long, val end: Long)

data class Slot(val start: Long, val end: Long, val label: String)

data class SlotQuery(val startDate: LocalDate, val endDate: LocalDate, val minMinutes: Int, val maxResults: Int)

/** Everything a tool may read. Raw values in `entities` must never appear in a tool's output (the gate checks). */
data class ToolContext(val now: Long, /** The user's IANA zone (local computations only — it is never sent). */ val timeZone: String, val entities: EntityMap, val calendar: CalendarData?)

/** Consent-card copy for one call: what Gemini asked for, and exactly what would be shared. */
data class ToolDescription(val title: String, val shares: String)

interface PrivateTool {
    val name: ToolName
    val declaration: ToolDeclaration
    fun describe(args: Map<String, Any?>, ctx: ToolContext): ToolDescription
    fun run(args: Map<String, Any?>, ctx: ToolContext): Map<String, Any?>
}

enum class ConsentDecision { ALLOW, DENY }

data class ConsentRequest(val id: String, val tool: ToolName, val title: String, val shares: String)

/** Asks the user. The UI shows a card ("Allow once" / "Don't allow") and resumes the caller with the choice. */
fun interface ConsentBroker {
    suspend fun request(req: ConsentRequest): ConsentDecision
}

enum class ToolStatus(val wire: String) {
    ASKING("asking"), ALLOWED("allowed"), DECLINED("declined"), WITHHELD("withheld"), INVALID("invalid"), LIMIT("limit");

    companion object {
        fun fromWire(s: String): ToolStatus? = entries.firstOrNull { it.wire == s }
    }
}

/** One tool call as the user sees it afterwards. `shared` is the exact JSON returned to Gemini (gate-checked). */
data class ToolActivity(val id: String, val tool: String, val title: String, val status: ToolStatus, val shared: String?)

data class ToolLoopResult(val text: String, val modelVersion: String, val ranOnDevice: Boolean, val rounds: Int, val activity: List<ToolActivity>)

object Tools {
    private const val DAY_MS = 86_400_000L
    private const val MIN_MS = 60_000L

    // MARK: Declarations (what the model reads — descriptions matter)

    val DECLARATIONS: Map<ToolName, ToolDeclaration> = mapOf(
        ToolName.TODAY_CONTEXT to ToolDeclaration(
            ToolName.TODAY_CONTEXT,
            "Get today's date, the weekday, and the dates of this week, next week and the next 14 days, for scheduling and for resolving phrases like \"next Tuesday\". Does not reveal the user's location or time zone.",
        ),
        ToolName.FIND_FREE_SLOTS to ToolDeclaration(
            ToolName.FIND_FREE_SLOTS,
            "Find times when the user is free, to suggest meeting times. Returns only free time ranges in the user's local time, never event details.",
            linkedMapOf(
                "start_date" to ToolParam("string", "First day to search, as an ISO date (YYYY-MM-DD)."),
                "end_date" to ToolParam("string", "Last day to search (inclusive), as an ISO date (YYYY-MM-DD)."),
                "min_minutes" to ToolParam("integer", "How long the meeting is, in minutes."),
                "max_results" to ToolParam("integer", "Maximum number of free slots to return (default 3)."),
            ),
            listOf("start_date", "end_date", "min_minutes"),
        ),
        ToolName.GET_ENTITY_ROLE to ToolDeclaration(
            ToolName.GET_ENTITY_ROLE, "Get more context about a placeholder's role, without revealing identity.",
            linkedMapOf("placeholder" to ToolParam("string", "The placeholder exactly as written, e.g. [[PERSON_1]].")), listOf("placeholder"),
        ),
    )

    // MARK: Civil dates and time zones

    /** 0 = Sunday … 6 = Saturday. */
    fun weekdayOf(d: LocalDate): Int = d.dayOfWeek.value % 7
    private fun day(n: Long): LocalDate = LocalDate.ofEpochDay(n)

    private val ISO_DATE = Regex("^([0-9]{4})-([0-9]{2})-([0-9]{2})$")

    /** Strict `YYYY-MM-DD` (rejects 2026-02-30). */
    fun parseIsoDate(v: Any?): LocalDate? {
        val m = ISO_DATE.find(Js.trim(v as? String ?: return null)) ?: return null
        return runCatching { LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt()) }.getOrNull()
    }

    fun zoneOrNull(tz: String): ZoneId? = runCatching { ZoneId.of(tz) }.getOrNull()
    private fun zone(tz: String): ZoneId = zoneOrNull(tz) ?: ZoneOffset.UTC

    /** Wall-clock fields of an instant in an IANA zone. */
    fun zonedParts(ms: Long, tz: String): LocalDateTime = Instant.ofEpochMilli(ms).atZone(zone(tz)).toLocalDateTime().withNano(0)

    /** The instant a wall-clock time happens in `tz` (DST gaps resolve forward, overlaps to the first). */
    fun zonedToUtc(c: LocalDateTime, tz: String): Long = ZonedDateTime.ofLocal(c, zone(tz), null).toInstant().toEpochMilli()

    // MARK: .ics (RFC 5545) — just enough to know when the user is busy

    private val WEEKDAY_CODES = listOf("SU", "MO", "TU", "WE", "TH", "FR", "SA")

    /** Unfolds continuation lines (RFC 5545 §3.1). */
    private fun unfold(text: String): List<String> {
        val out = ArrayList<String>()
        for (line in text.replace("\r\n", "\n").replace('\r', '\n').split("\n")) {
            if ((line.startsWith(" ") || line.startsWith("\t")) && out.isNotEmpty()) out[out.size - 1] = out.last() + line.substring(1)
            else if (line.isNotEmpty()) out.add(line)
        }
        return out
    }

    private class Prop(val name: String, val params: Map<String, String>, val value: String)

    private fun parseLine(line: String): Prop? {
        var inQuote = false
        var colon = -1
        for (i in line.indices) {
            val ch = line[i]
            if (ch == '"') inQuote = !inQuote
            else if (ch == ':' && !inQuote) {
                colon = i
                break
            }
        }
        if (colon < 0) return null
        val head = line.substring(0, colon).split(";")
        val params = HashMap<String, String>()
        for (p in head.drop(1)) {
            val eq = p.indexOf('=')
            if (eq > 0) params[p.substring(0, eq).uppercase()] = p.substring(eq + 1).removePrefix("\"").removeSuffix("\"")
        }
        return Prop(head[0].uppercase(), params, line.substring(colon + 1))
    }

    private val TZ_TAIL = Regex("([A-Za-z_]+/[A-Za-z_+-]+(?:/[A-Za-z_]+)?)$")

    /** IANA zone from a TZID (also accepts "/mozilla.org/…/Europe/London" prefixes); else floating. */
    private fun zoneFor(tzid: String?): String {
        if (tzid == null) return IcsTime.FLOATING
        // Only region ids: a bare offset or abbreviation in a TZID is not something to trust.
        if (tzid.contains('/') && zoneOrNull(tzid) != null) return tzid
        if (tzid == "UTC" || tzid == "Etc/UTC") return IcsTime.UTC
        val tail = TZ_TAIL.find(tzid)?.groupValues?.get(1)
        if (tail != null && zoneOrNull(tail) != null) return tail
        return IcsTime.FLOATING
    }

    private val DATE_ONLY = Regex("^([0-9]{4})([0-9]{2})([0-9]{2})$")
    private val DATE_TIME = Regex("^([0-9]{4})([0-9]{2})([0-9]{2})T([0-9]{2})([0-9]{2})([0-9]{2})(Z?)$")

    private fun parseIcsTime(value: String, params: Map<String, String>): IcsTime? {
        val v = Js.trim(value)
        val d = DATE_ONLY.find(v)
        if (d != null || params["VALUE"] == "DATE") {
            if (d == null) return null
            val (y, m, dd) = d.destructured
            if (runCatching { LocalDate.of(y.toInt(), m.toInt(), dd.toInt()) }.isFailure) return null
            return IcsTime(y.toInt(), m.toInt(), dd.toInt(), allDay = true)
        }
        val t = DATE_TIME.find(v) ?: return null
        val g = t.groupValues
        val (y, m, dd) = Triple(g[1].toInt(), g[2].toInt(), g[3].toInt())
        val (h, mi, s) = Triple(g[4].toInt(), g[5].toInt(), g[6].toInt())
        if (runCatching { LocalDateTime.of(y, m, dd, h, mi, minOf(s, 59)) }.isFailure) return null
        return IcsTime(y, m, dd, h, mi, minOf(s, 59), if (g[7].isNotEmpty()) IcsTime.UTC else zoneFor(params["TZID"]), false)
    }

    private val DURATION = Regex("^([+-])?P(?:([0-9]+)W)?(?:([0-9]+)D)?(?:T(?:([0-9]+)H)?(?:([0-9]+)M)?(?:([0-9]+)S)?)?$")

    /** ISO 8601 duration as used by iCalendar (P1W, P1D, PT1H30M …) → ms; null if unreadable or negative. */
    fun parseDuration(v: String): Long? {
        val m = DURATION.find(Js.trim(v)) ?: return null
        if (m.groupValues[1] == "-") return null
        val n = (2..6).map { m.groupValues[it].toLongOrNull() ?: 0L }
        return (((n[0] * 7 + n[1]) * 24 + n[2]) * 60 + n[3]) * MIN_MS + n[4] * 1000
    }

    private val BYDAY = Regex("^([+-]?[0-9]{1,2})?(SU|MO|TU|WE|TH|FR|SA)$")

    private fun parseRRule(v: String): RRule? {
        val parts = HashMap<String, String>()
        for (kv in v.split(";")) {
            val eq = kv.indexOf('=')
            if (eq > 0) parts[kv.substring(0, eq).uppercase()] = kv.substring(eq + 1)
        }
        val freq = parts["FREQ"]
        if (freq != "DAILY" && freq != "WEEKLY" && freq != "MONTHLY" && freq != "YEARLY") return null
        val byDay = parts["BYDAY"]?.split(",")?.mapNotNull { code ->
            val m = BYDAY.find(Js.trim(code).uppercase()) ?: return@mapNotNull null
            ByDay(WEEKDAY_CODES.indexOf(m.groupValues[2]), m.groupValues[1].removePrefix("+").toIntOrNull() ?: 0)
        }.orEmpty()
        val byMonthDay = parts["BYMONTHDAY"]?.split(",")?.mapNotNull { it.trim().toIntOrNull() }?.filter { it != 0 && kotlin.math.abs(it) <= 31 }.orEmpty()
        return RRule(
            freq!!, maxOf(1, parts["INTERVAL"]?.toIntOrNull() ?: 1), parts["COUNT"]?.let { maxOf(1, it.toIntOrNull() ?: 1) },
            parts["UNTIL"]?.let { parseIcsTime(it, emptyMap()) }, byDay, byMonthDay,
        )
    }

    /** Instant of an iCalendar time; floating and all-day times are read in the user's zone. */
    fun instantOf(t: IcsTime, localTz: String): Long = when {
        t.allDay -> zonedToUtc(t.date.atStartOfDay(), localTz)
        t.zone == IcsTime.UTC -> t.dateTime.toInstant(ZoneOffset.UTC).toEpochMilli()
        else -> zonedToUtc(t.dateTime, if (t.zone == IcsTime.FLOATING) localTz else t.zone)
    }

    private class Built(val event: BusyEvent, val uid: String?)

    /**
     * Parses an .ics file into busy blocks. Reads only timing properties (DTSTART, DTEND, DURATION, RRULE, EXDATE,
     * RECURRENCE-ID, STATUS, TRANSP, UID): SUMMARY, DESCRIPTION, LOCATION, ATTENDEE and ORGANIZER are never read, so they
     * cannot be stored, shown to a model, or leak.
     */
    fun parseIcs(text: String, now: Long = System.currentTimeMillis()): CalendarData {
        val built = ArrayList<Built>()
        val overridden = HashMap<String, MutableList<IcsTime>>()
        var skipped = 0
        var cur: MutableList<Prop>? = null
        var nested = 0
        for (line in unfold(text)) {
            val p = parseLine(line) ?: continue
            if (p.name == "BEGIN") {
                if (p.value.uppercase() == "VEVENT" && cur == null) cur = ArrayList()
                else if (cur != null) nested++
                continue
            }
            if (p.name == "END") {
                if (nested > 0) nested--
                else if (p.value.uppercase() == "VEVENT" && cur != null) {
                    val ev = buildEvent(cur, overridden)
                    if (ev != null) built.add(ev) else skipped++
                    cur = null
                }
                continue
            }
            if (cur != null && nested == 0) cur.add(p)
        }
        val events = built.map { b -> if (b.uid != null && b.event.rrule != null) b.event.copy(exdates = b.event.exdates + overridden[b.uid].orEmpty()) else b.event }
        return CalendarData(1, now, events, skipped)
    }

    private fun buildEvent(props: List<Prop>, overridden: MutableMap<String, MutableList<IcsTime>>): Built? {
        fun get(n: String): Prop? = props.firstOrNull { it.name == n }
        val uid = get("UID")?.value?.let(Js::trim)?.takeIf { it.isNotEmpty() }
        val start = get("DTSTART")?.let { parseIcsTime(it.value, it.params) }
        val recurrenceId = get("RECURRENCE-ID")
        if (recurrenceId != null && uid != null) {
            // A moved or cancelled occurrence of a recurring event: the original slot is no longer busy.
            parseIcsTime(recurrenceId.value, recurrenceId.params)?.let { overridden.getOrPut(uid) { ArrayList() }.add(it) }
        }
        if (start == null) return null
        if (get("STATUS")?.value?.let(Js::trim)?.uppercase() == "CANCELLED") return null
        if (get("TRANSP")?.value?.let(Js::trim)?.uppercase() == "TRANSPARENT") return null

        val end = get("DTEND")?.let { parseIcsTime(it.value, it.params) }
        val duration = get("DURATION")?.let { parseDuration(it.value) }
        var durationMs = 0L
        var days = 0
        if (start.allDay) {
            days = if (end != null && end.allDay) (end.date.toEpochDay() - start.date.toEpochDay()).toInt() else if (duration != null) (duration.toDouble() / DAY_MS).roundToLong().toInt() else 1
            if (days <= 0) return null
        } else {
            durationMs = if (end != null && !end.allDay) instantOf(end, "UTC") - instantOf(start, "UTC") else (duration ?: 0L)
            if (durationMs <= 0) return null
        }
        val rrule = get("RRULE")?.let { parseRRule(it.value) }
        val exdates = props.filter { it.name == "EXDATE" }.flatMap { ex -> ex.value.split(",").mapNotNull { parseIcsTime(it, ex.params) } }
        return Built(BusyEvent(start, durationMs, days, rrule, exdates), uid)
    }

    /** Candidate start dates of a recurrence, ascending, starting at DTSTART. */
    private fun recurrenceDates(start: LocalDate, r: RRule): Sequence<LocalDate> = sequence {
        val startDay = start.toEpochDay()
        val plainDays = r.byDay.filter { it.n == 0 }.map { it.wd }
        when (r.freq) {
            "DAILY" -> {
                var k = 0L
                while (true) {
                    val c = day(startDay + k * r.interval)
                    if (plainDays.isEmpty() || weekdayOf(c) in plainDays) yield(c)
                    k++
                }
            }
            "WEEKLY" -> {
                val monday = startDay - ((weekdayOf(start) + 6) % 7)
                val offsets = (if (plainDays.isNotEmpty()) plainDays else listOf(weekdayOf(start))).map { (it + 6) % 7 }.distinct().sorted()
                var w = 0L
                while (true) {
                    for (off in offsets) {
                        val d = monday + w * 7 * r.interval + off
                        if (d >= startDay) yield(day(d))
                    }
                    w++
                }
            }
            "MONTHLY" -> {
                var k = 0
                while (true) {
                    val mi = start.monthValue - 1 + k * r.interval
                    val y = start.year + mi / 12
                    val m = mi % 12 + 1
                    val dim = LocalDate.of(y, m, 1).lengthOfMonth()
                    val ds = java.util.TreeSet<Int>()
                    if (r.byMonthDay.isNotEmpty()) for (n in r.byMonthDay) ds.add(if (n > 0) n else dim + 1 + n)
                    else if (r.byDay.isNotEmpty()) {
                        for (b in r.byDay) {
                            val all = (1..dim).filter { weekdayOf(LocalDate.of(y, m, it)) == b.wd }
                            if (b.n == 0) ds.addAll(all)
                            else (if (b.n > 0) all.getOrNull(b.n - 1) else all.getOrNull(all.size + b.n))?.let { ds.add(it) }
                        }
                    } else ds.add(start.dayOfMonth)
                    for (d in ds) {
                        if (d < 1 || d > dim) continue
                        val c = LocalDate.of(y, m, d)
                        if (c.toEpochDay() >= startDay) yield(c)
                    }
                    k++
                }
            }
            else -> {
                var k = 0
                while (true) {
                    val y = start.year + k * r.interval
                    if (start.dayOfMonth <= LocalDate.of(y, start.monthValue, 1).lengthOfMonth()) yield(LocalDate.of(y, start.monthValue, start.dayOfMonth))
                    k++
                }
            }
        }
    }

    private const val MAX_RECURRENCE_STEPS = 20_000

    /** Busy intervals of one event that overlap [fromMs, toMs). */
    fun occurrences(ev: BusyEvent, fromMs: Long, toMs: Long, localTz: String): List<Interval> {
        val out = ArrayList<Interval>()
        fun at(c: LocalDate): Interval {
            val s = instantOf(ev.start.copy(y = c.year, m = c.monthValue, d = c.dayOfMonth), localTz)
            val e = if (ev.start.allDay) zonedToUtc(c.plusDays(ev.days.toLong()).atStartOfDay(), localTz) else s + ev.durationMs
            return Interval(s, e)
        }
        fun push(iv: Interval) {
            if (iv.end > fromMs && iv.start < toMs) out.add(iv)
        }
        val r = ev.rrule
        if (r == null) {
            push(at(ev.start.date))
            return out
        }
        val until = r.until
        val untilMs = if (until == null) Long.MAX_VALUE else if (until.allDay) zonedToUtc(until.date.plusDays(1).atStartOfDay(), localTz) - 1 else instantOf(until, localTz)
        val untilDay = if (until == null) Long.MAX_VALUE else until.date.toEpochDay() + 1
        val excluded = ev.exdates.mapTo(HashSet()) { x -> if (x.allDay || ev.start.allDay) "d${x.date.toEpochDay()}" else "t${instantOf(x, localTz)}" }
        // Days well before the window are skipped without time-zone maths (unless COUNT needs them counted).
        val spanDays = if (ev.start.allDay) ev.days.toLong() else ceil(ev.durationMs.toDouble() / DAY_MS).toLong()
        val firstUsefulDay = Math.floorDiv(fromMs, DAY_MS) - 2 - spanDays
        val lastDay = Math.floorDiv(toMs, DAY_MS) + 2
        var count = 0
        var steps = 0
        for (c in recurrenceDates(ev.start.date, r)) {
            if (++steps > MAX_RECURRENCE_STEPS) break
            val dn = c.toEpochDay()
            if (dn > untilDay || dn > lastDay) break
            count++
            if (r.count != null && count > r.count) break
            if (dn < firstUsefulDay) continue
            val iv = at(c)
            if (iv.start > untilMs) break
            if ((if (ev.start.allDay) "d$dn" else "t${iv.start}") in excluded) continue
            push(iv)
        }
        return out
    }

    /** All busy intervals in [fromMs, toMs), sorted and merged. */
    fun busyIntervals(cal: CalendarData, fromMs: Long, toMs: Long, localTz: String): List<Interval> {
        val merged = ArrayList<Interval>()
        for (iv in cal.events.flatMap { occurrences(it, fromMs, toMs, localTz) }.sortedBy { it.start }) {
            val last = merged.lastOrNull()
            if (last != null && iv.start <= last.end) merged[merged.size - 1] = Interval(last.start, maxOf(last.end, iv.end))
            else merged.add(iv)
        }
        return merged
    }

    // MARK: Free slots

    private val WEEKDAY_SHORT = listOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")
    private val WEEKDAY_LONG = listOf("Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday")
    private val MONTH_SHORT = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

    private fun pad(n: Int): String = n.toString().padStart(2, '0')
    private fun clock(p: LocalDateTime): Pair<String, String> = "${if (p.hour % 12 == 0) 12 else p.hour % 12}:${pad(p.minute)}" to (if (p.hour < 12) "am" else "pm")

    /** "Tue 24 Nov" */
    fun dayLabel(c: LocalDate): String = "${WEEKDAY_SHORT[weekdayOf(c)]} ${c.dayOfMonth} ${MONTH_SHORT[c.monthValue - 1]}"

    /** "Tue 24 Nov, 3:00–4:00 pm" (local time; the meridiem is repeated only when it changes). */
    fun slotLabel(start: Long, end: Long, tz: String): String {
        val a = zonedParts(start, tz)
        val (ta, apA) = clock(a)
        val (tb, apB) = clock(zonedParts(end, tz))
        return "${dayLabel(a.toLocalDate())}, ${if (apA == apB) ta else "$ta $apA"}–$tb $apB"
    }

    /**
     * Free slots of `minMinutes` within working hours (9–17, weekdays), never in the past (≥ 1 h from now), on half-hour
     * boundaries. Spreads across days: the first free slot of each day comes first, then second slots.
     */
    fun freeSlots(cal: CalendarData?, q: SlotQuery, now: Long, tz: String): List<Slot> {
        val align = 30 * MIN_MS
        val len = q.minMinutes * MIN_MS
        val startDay = q.startDate.toEpochDay()
        val endDay = q.endDate.toEpochDay()
        val from = zonedToUtc(q.startDate.atStartOfDay(), tz)
        val to = zonedToUtc(day(endDay + 1).atStartOfDay(), tz)
        val busy = if (cal != null) busyIntervals(cal, from, to, tz) else emptyList()
        val earliest = now + 60 * MIN_MS
        val perDay = ArrayList<List<Slot>>()
        for (dn in startDay..endDay) {
            val d = day(dn)
            val wd = weekdayOf(d)
            if (wd == 0 || wd == 6) continue
            val ws = maxOf(zonedToUtc(d.atTime(9, 0), tz), earliest)
            val we = zonedToUtc(d.atTime(17, 0), tz)
            val slots = ArrayList<Slot>()
            var cursor = ws
            for (b in busy.filter { it.end > ws && it.start < we } + Interval(we, we)) {
                val s = Math.floorDiv(cursor + align - 1, align) * align
                if (s + len <= minOf(b.start, we)) slots.add(Slot(s, s + len, slotLabel(s, s + len, tz)))
                cursor = maxOf(cursor, b.end)
                if (cursor >= we) break
            }
            if (slots.isNotEmpty()) perDay.add(slots)
        }
        val picked = ArrayList<Slot>()
        var round = 0
        while (picked.size < q.maxResults && perDay.any { it.size > round }) {
            for (d in perDay) d.getOrNull(round)?.let { if (picked.size < q.maxResults) picked.add(it) }
            round++
        }
        return picked.sortedBy { it.start }
    }

    // MARK: The tools

    private fun weekOf(today: LocalDate, offsetWeeks: Int): Pair<LocalDate, LocalDate> {
        val monday = today.toEpochDay() - ((weekdayOf(today) + 6) % 7) + offsetWeeks * 7
        return day(monday) to day(monday + 6)
    }

    private fun todayIn(ctx: ToolContext): LocalDate = zonedParts(ctx.now, ctx.timeZone).toLocalDate()

    /** Monday of next week in `tz`; Monday to Friday is the work week. */
    fun nextMonday(now: Long, tz: String): LocalDate = weekOf(zonedParts(now, tz).toLocalDate(), 1).first

    private fun dayEntry(c: LocalDate): String = "${WEEKDAY_SHORT[weekdayOf(c)]} $c"

    val DateContextTool = object : PrivateTool {
        override val name = ToolName.TODAY_CONTEXT
        override val declaration = DECLARATIONS.getValue(name)
        override fun describe(args: Map<String, Any?>, ctx: ToolContext) = ToolDescription(
            "Gemini wants to know today’s date", "Today’s date and weekday, so it can work out dates like “next Tuesday”. Not your location or time zone.",
        )

        override fun run(args: Map<String, Any?>, ctx: ToolContext): Map<String, Any?> {
            val today = todayIn(ctx)
            val tw = weekOf(today, 0)
            val nw = weekOf(today, 1)
            return linkedMapOf(
                "today" to today.toString(), "weekday" to WEEKDAY_LONG[weekdayOf(today)], "this_week" to "${dayEntry(tw.first)} to ${dayEntry(tw.second)}",
                "next_week" to "${dayEntry(nw.first)} to ${dayEntry(nw.second)}", "upcoming" to (1..14).map { dayEntry(today.plusDays(it.toLong())) },
            )
        }
    }

    private fun clampInt(v: Any?, lo: Int, hi: Int, dflt: Int): Int {
        val n = when (v) {
            is Number -> v.toDouble()
            is String -> Js.trim(v).takeIf { it.isNotEmpty() }?.toDoubleOrNull() ?: Double.NaN
            else -> Double.NaN
        }
        return if (n.isFinite()) minOf(hi.toDouble(), maxOf(lo.toDouble(), Math.floor(n + 0.5))).toInt() else dflt
    }

    /** Validated, clamped query: never before today, at most 31 days, 15–240 minutes, 1–5 results. */
    fun slotQueryFrom(args: Map<String, Any?>, ctx: ToolContext): SlotQuery? {
        val s = parseIsoDate(args["start_date"]) ?: return null
        val e = parseIsoDate(args["end_date"]) ?: return null
        if (e.isBefore(s)) return null
        val startDay = maxOf(s.toEpochDay(), todayIn(ctx).toEpochDay())
        val endDay = minOf(e.toEpochDay(), startDay + 30)
        if (endDay < startDay) return null
        return SlotQuery(day(startDay), day(endDay), clampInt(args["min_minutes"], 15, 240, 30), clampInt(args["max_results"], 1, 5, 3))
    }

    private fun rangePhrase(q: SlotQuery, ctx: ToolContext): String {
        val today = todayIn(ctx)
        val s = q.startDate.toEpochDay()
        val e = q.endDate.toEpochDay()
        for ((offset, name) in listOf(0 to "this week", 1 to "next week")) {
            val w = weekOf(today, offset)
            if (s >= w.first.toEpochDay() && e <= w.second.toEpochDay() && e - s >= 3) return name
        }
        return if (s == e) "on ${dayLabel(q.startDate)}" else "from ${dayLabel(q.startDate)} to ${dayLabel(q.endDate)}"
    }

    val CalendarTool = object : PrivateTool {
        override val name = ToolName.FIND_FREE_SLOTS
        override val declaration = DECLARATIONS.getValue(name)
        override fun describe(args: Map<String, Any?>, ctx: ToolContext): ToolDescription {
            val q = slotQueryFrom(args, ctx)
            return ToolDescription(
                if (q != null) "Gemini wants to check your free time ${rangePhrase(q, ctx)}" else "Gemini wants to check your free time",
                "Up to ${q?.maxResults ?: 3} free ${if (q != null) "${q.minMinutes}-minute " else ""}slots from the calendar you imported. Never event names, places or who you’re meeting.",
            )
        }

        override fun run(args: Map<String, Any?>, ctx: ToolContext): Map<String, Any?> {
            val cal = ctx.calendar ?: return linkedMapOf("error" to "no_calendar", "message" to "The user hasn't shared a calendar. Suggest times without it.")
            val q = slotQueryFrom(args, ctx) ?: return linkedMapOf("error" to "invalid_dates", "message" to "Use ISO dates (YYYY-MM-DD), start on or before end.")
            val slots = freeSlots(cal, q, ctx.now, ctx.timeZone)
            return if (slots.isNotEmpty()) linkedMapOf("slots" to slots.map { it.label }, "duration_minutes" to q.minMinutes, "note" to "Times are in the user's local time.")
            else linkedMapOf("slots" to emptyList<String>(), "note" to "The user has no free time of that length in that range.")
        }
    }

    private fun categoryNoun(c: PrivacyCategory): String = when (c) {
        PrivacyCategory.PERSON -> "Person"
        PrivacyCategory.ORG -> "Organisation"
        PrivacyCategory.LOCATION -> "Place"
        PrivacyCategory.CONTACT -> "Contact"
        PrivacyCategory.ID -> "ID"
        PrivacyCategory.DATE -> "Date"
        PrivacyCategory.HEALTH -> "Health detail"
        PrivacyCategory.SECRET -> "Secret"
        PrivacyCategory.QUASI -> "Detail"
    }

    private fun placeholderOf(v: Any?): String? {
        val id = Js.trim(v as? String ?: return null).removePrefix("[[").removeSuffix("]]").uppercase()
        return if (Placeholders.parse(id) != null) id else null
    }

    private val MY = Js.pattern("^my\\b", ignoreCase = true)
    private val ME = Js.pattern("^me$", ignoreCase = true)

    /** A role hint in third person ("my landlord" → "the user's landlord"). */
    private fun thirdPerson(role: String): String = ME.matcher(MY.matcher(Js.trim(role)).replaceFirst("the user's")).replaceFirst("the user")

    /** The role as it may leave: only words from the shared role vocabulary (FX-07), else nothing. */
    private fun vettedRole(hint: String?): String? {
        if (hint.isNullOrEmpty()) return null
        return if (Sealer.isRoleVocabulary(Sealer.rewriteRole(hint))) thirdPerson(hint) else null
    }

    val EntityRoleTool = object : PrivateTool {
        override val name = ToolName.GET_ENTITY_ROLE
        override val declaration = DECLARATIONS.getValue(name)
        override fun describe(args: Map<String, Any?>, ctx: ToolContext): ToolDescription {
            val e = placeholderOf(args["placeholder"])?.let { ctx.entities[it] }
            val label = if (e == null) "a placeholder" else if (e.id == Placeholders.ME) "you" else "${categoryNoun(e.category)} ${e.id.split("_")[1]}"
            val role = vettedRole(e?.roleHint)
            return ToolDescription(
                "Gemini wants more context about $label",
                if (role != null) "Only the role you see on the chip (“$role”). Never the real name or detail." else "Only the kind of detail it is. Never the real name or detail.",
            )
        }

        override fun run(args: Map<String, Any?>, ctx: ToolContext): Map<String, Any?> {
            val id = placeholderOf(args["placeholder"])
            val e = id?.let { ctx.entities[it] } ?: return linkedMapOf("error" to "unknown_placeholder")
            if (e.id == Placeholders.ME) return linkedMapOf("placeholder" to Placeholders.token(e.id), "kind" to "person", "role" to "the user — the person you are helping")
            return linkedMapOf("placeholder" to Placeholders.token(e.id), "kind" to e.category.wire, "role" to (vettedRole(e.roleHint) ?: "no further context available"))
        }
    }

    val ALL: List<PrivateTool> = listOf(DateContextTool, EntityRoleTool, CalendarTool)

    // MARK: JSON (what goes back to the model)

    /** `JSON.stringify` for tool payloads: strings, whole numbers, booleans, null, lists and maps in insertion order. */
    fun stringify(v: Any?): String = when (v) {
        null -> "null"
        is String -> Js.quote(v)
        is Boolean -> v.toString()
        is Int, is Long -> v.toString()
        is Number -> if (v.toDouble() == Math.rint(v.toDouble())) v.toLong().toString() else v.toString()
        is List<*> -> v.joinToString(",", "[", "]") { stringify(it) }
        is Map<*, *> -> v.entries.joinToString(",", "{", "}") { (k, x) -> Js.quote(k.toString()) + ":" + stringify(x) }
        else -> Js.quote(v.toString())
    }

    val DECLINED: Map<String, Any?> = linkedMapOf("error" to "user_declined")
    val WITHHELD: Map<String, Any?> = linkedMapOf("error" to "withheld", "message" to "This result contained private details, so it was not shared.")
    private val LIMIT: Map<String, Any?> = linkedMapOf("error" to "tool_limit_reached", "message" to "Answer now without more tools.")

    // MARK: The tool loop

    /**
     * Runs one sealed request with private tools. Parallel calls in a turn run concurrently (their consent cards show
     * together). A tool the user declined is declined again, silently, for the rest of this answer. After `maxRounds` the
     * model gets `tool_limit_reached` and must answer. Every function response — results, refusals, errors — is sealed by
     * the gate (INV-5); a result the gate blocks is replaced by [WITHHELD], so private text never reaches the engine.
     */
    suspend fun runToolLoop(
        engine: ToolEngine, tools: List<PrivateTool>, context: ToolContext, gate: EgressGate, broker: ConsentBroker, maxRounds: Int, addendum: String,
        sealed: SealedText, task: TaskSpec, history: SealedHistory? = null, alwaysAllow: Set<ToolName> = emptySet(),
        onText: ((String) -> Unit)? = null, onActivity: ((List<ToolActivity>) -> Unit)? = null,
    ): ToolLoopResult {
        val chat = engine.chat(tools.map { it.declaration }, addendum)
        val lock = Any()
        val activity = ArrayList<ToolActivity>()
        val declined = HashSet<ToolName>()
        var seq = 0
        fun publish() = onActivity?.invoke(synchronized(lock) { activity.toList() })
        fun add(a: ToolActivity) = synchronized(lock) { activity.add(a) }
        fun update(id: String, f: (ToolActivity) -> ToolActivity) = synchronized(lock) {
            val i = activity.indexOfFirst { it.id == id }
            if (i >= 0) activity[i] = f(activity[i])
        }
        fun nextId(): String = synchronized(lock) { "tool-${++seq}" }

        /** The gate decides what leaves: the payload if it is clean, else the fixed "withheld" reply. */
        fun seal(call: ToolCall, payload: Map<String, Any?>): Pair<SealedToolResponse, Boolean> = try {
            SealedToolResponse(call.id, call.name, gate.sealToolResult(stringify(payload), context.entities)) to false
        } catch (_: GateBlocked) {
            SealedToolResponse(call.id, call.name, gate.sealToolResult(stringify(WITHHELD), context.entities)) to true
        }

        suspend fun execute(call: ToolCall): SealedToolResponse {
            val id = nextId()
            val args = call.args ?: emptyMap()
            val tool = tools.firstOrNull { it.name.wire == call.name }
            if (tool == null) {
                val (response, _) = seal(call, linkedMapOf("error" to "unknown_tool"))
                add(ToolActivity(id, call.name.take(64), "Gemini asked for a tool Airlock doesn’t have", ToolStatus.INVALID, response.sealed.value))
                publish()
                return response
            }
            val desc = tool.describe(args, context)
            add(ToolActivity(id, tool.name.wire, desc.title, ToolStatus.ASKING, null))
            publish()
            val decision = when {
                synchronized(lock) { tool.name in declined } -> ConsentDecision.DENY
                tool.name in alwaysAllow -> ConsentDecision.ALLOW
                else -> broker.request(ConsentRequest(id, tool.name, desc.title, desc.shares))
            }
            var status: ToolStatus
            val payload: Map<String, Any?> = if (decision == ConsentDecision.DENY) {
                synchronized(lock) { declined.add(tool.name) }
                status = ToolStatus.DECLINED
                DECLINED
            } else {
                try {
                    tool.run(args, context).also { status = ToolStatus.ALLOWED }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    status = ToolStatus.INVALID
                    linkedMapOf("error" to "tool_failed")
                }
            }
            val (response, withheld) = seal(call, payload)
            if (withheld) status = ToolStatus.WITHHELD
            update(id) { it.copy(status = status, shared = response.sealed.value) }
            publish()
            return response
        }

        var turn = chat.send(sealed, task, history, onText)
        var rounds = 0
        while (turn.calls.isNotEmpty()) {
            if (rounds >= maxRounds) {
                val results = turn.calls.map { c ->
                    val (response, _) = seal(c, LIMIT)
                    add(ToolActivity(nextId(), c.name.take(64), "Gemini asked for more than Airlock allows in one answer", ToolStatus.LIMIT, response.sealed.value))
                    response
                }
                publish()
                turn = chat.respond(results, onText)
                break
            }
            rounds++
            val calls = turn.calls
            val results = coroutineScope { calls.map { c -> async { execute(c) } }.awaitAll() }
            turn = chat.respond(results, onText)
        }
        if (Js.trim(turn.text).isEmpty()) throw EngineError(EngineErrorCode.OTHER, "tool-loop-no-answer")
        return ToolLoopResult(turn.text, turn.modelVersion, turn.ranOnDevice, rounds, synchronized(lock) { activity.toList() })
    }
}
