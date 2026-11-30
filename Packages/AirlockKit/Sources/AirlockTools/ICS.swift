import Foundation

// .ics (RFC 5545) — just enough to know when the user is busy. The native port of `parseIcs` in web/src/engine/tools.ts.

public enum ICSZone: Sendable, Hashable, Codable {
    case utc, floating
    case tz(String)
}

public struct ICSTime: Sendable, Hashable, Codable {
    public var date: CivilDateTime
    public var zone: ICSZone
    public var allDay: Bool
}

public struct RRule: Sendable, Hashable, Codable {
    public enum Freq: String, Sendable, Hashable, Codable { case daily = "DAILY", weekly = "WEEKLY", monthly = "MONTHLY", yearly = "YEARLY" }
    public struct ByDay: Sendable, Hashable, Codable {
        /// 0 = Sunday.
        public var wd: Int
        /// The ordinal for MONTHLY ("2TU" → 2, "-1FR" → -1, plain → 0).
        public var n: Int
    }
    public var freq: Freq
    public var interval: Int
    public var count: Int?
    public var until: ICSTime?
    public var byDay: [ByDay]?
    public var byMonthDay: [Int]?
}

/// A busy block. **Deliberately no title, description, location, organiser or attendees.**
public struct BusyEvent: Sendable, Hashable, Codable {
    public var start: ICSTime
    /// Timed events: length in ms.
    public var durationMs: Int
    /// All-day events: number of days.
    public var days: Int
    public var rrule: RRule?
    public var exdates: [ICSTime]
}

/// What Airlock keeps of an imported calendar (stored encrypted on this device, never synced).
public struct CalendarData: Sendable, Hashable, Codable {
    public var v = 1
    /// Milliseconds since 1970.
    public var importedAt: Int
    public var events: [BusyEvent]
    /// VEVENTs ignored: cancelled, marked free, or unreadable.
    public var skipped: Int
}

/// Reads an .ics file into busy blocks.
///
/// Guarantees: only timing properties are read (DTSTART, DTEND, DURATION, RRULE, EXDATE, RECURRENCE-ID, STATUS,
/// TRANSP, UID). SUMMARY, DESCRIPTION, LOCATION, ATTENDEE and ORGANIZER are never read, so they cannot be
/// stored, shown to a model, or leak.
public enum ICS {
    static let weekdayCodes = ["SU", "MO", "TU", "WE", "TH", "FR", "SA"]
    static let maxRecurrenceSteps = 20_000

    struct Prop {
        let name: String
        let params: [String: String]
        let value: String
    }

    /// Unfolds continuation lines (RFC 5545 §3.1).
    static func unfold(_ text: String) -> [String] {
        var out: [String] = []
        let normal = text.replacingOccurrences(of: "\r\n", with: "\n").replacingOccurrences(of: "\r", with: "\n")
        for line in normal.components(separatedBy: "\n") {
            if (line.hasPrefix(" ") || line.hasPrefix("\t")) && !out.isEmpty {
                out[out.count - 1] += line.dropFirst()
            } else if !line.isEmpty {
                out.append(line)
            }
        }
        return out
    }

    static func parseLine(_ line: String) -> Prop? {
        var inQuote = false
        var colon: String.Index?
        for i in line.indices {
            let ch = line[i]
            if ch == "\"" {
                inQuote.toggle()
            } else if ch == ":" && !inQuote {
                colon = i
                break
            }
        }
        guard let colon else { return nil }
        let head = line[..<colon].components(separatedBy: ";")
        var params: [String: String] = [:]
        for p in head.dropFirst() {
            guard let eq = p.firstIndex(of: "="), eq > p.startIndex else { continue }
            var v = String(p[p.index(after: eq)...])
            if v.hasPrefix("\"") { v.removeFirst() }
            if v.hasSuffix("\"") { v.removeLast() }
            params[p[..<eq].uppercased()] = v
        }
        return Prop(name: (head.first ?? "").uppercased(), params: params, value: String(line[line.index(after: colon)...]))
    }

    /// IANA zone from a TZID (also accepts Outlook-style "/mozilla.org/…/Europe/London" prefixes); else floating.
    static func zone(for tzid: String?) -> ICSZone {
        guard let tzid, !tzid.isEmpty else { return .floating }
        if Civil.isValidTimeZone(tzid) { return .tz(tzid) }
        let parts = tzid.components(separatedBy: "/")
        for n in [3, 2] where parts.count >= n {
            let tail = parts.suffix(n).joined(separator: "/")
            if Civil.isValidTimeZone(tail) { return .tz(tail) }
        }
        return .floating
    }

    static func digits(_ s: Substring) -> Int? { s.utf8.allSatisfy { $0 >= 48 && $0 <= 57 } ? Int(s) : nil }

    static func parseTime(_ value: String, params: [String: String]) -> ICSTime? {
        let v = value.trimmingCharacters(in: .whitespaces)
        let u = Array(v)
        if u.count == 8, let y = digits(v.prefix(4)), let m = digits(v.dropFirst(4).prefix(2)), let d = digits(v.dropFirst(6)) {
            return ICSTime(date: CivilDateTime(y: y, m: m, d: d), zone: .floating, allDay: true)
        }
        if params["VALUE"] == "DATE" { return nil }
        let z = u.count == 16 && u[15] == "Z"
        guard u.count == 15 || z, u[8] == "T", let y = digits(v.prefix(4)), let m = digits(v.dropFirst(4).prefix(2)),
            let d = digits(v.dropFirst(6).prefix(2)), let h = digits(v.dropFirst(9).prefix(2)), let mi = digits(v.dropFirst(11).prefix(2)),
            let s = digits(v.dropFirst(13).prefix(2)), m >= 1, m <= 12, d >= 1, d <= Civil.daysInMonth(y, m), h <= 23, mi <= 59
        else { return nil }
        return ICSTime(date: CivilDateTime(y: y, m: m, d: d, h: h, mi: mi, s: s), zone: z ? .utc : zone(for: params["TZID"]), allDay: false)
    }

    private static let durationRx = try? NSRegularExpression(pattern: #"^([+-])?P(?:(\d+)W)?(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?)?$"#)

    /// ISO 8601 duration as used by iCalendar (P1W, P1D, PT1H30M …) → ms; nil if unreadable or negative.
    public static func parseDuration(_ value: String) -> Int? {
        let v = value.trimmingCharacters(in: .whitespaces)
        let ns = v as NSString
        guard let m = durationRx?.firstMatch(in: v, range: NSRange(location: 0, length: ns.length)) else { return nil }
        func group(_ i: Int) -> Int { m.range(at: i).location == NSNotFound ? 0 : Int(ns.substring(with: m.range(at: i))) ?? 0 }
        if m.range(at: 1).location != NSNotFound, ns.substring(with: m.range(at: 1)) == "-" { return nil }
        return (((group(2) * 7 + group(3)) * 24 + group(4)) * 60 + group(5)) * Civil.minuteMs + group(6) * 1000
    }

    static func parseRRule(_ value: String) -> RRule? {
        var parts: [String: String] = [:]
        for kv in value.components(separatedBy: ";") {
            guard let eq = kv.firstIndex(of: "="), eq > kv.startIndex else { continue }
            parts[kv[..<eq].uppercased()] = String(kv[kv.index(after: eq)...])
        }
        guard let freq = parts["FREQ"].flatMap({ RRule.Freq(rawValue: $0) }) else { return nil }
        var rule = RRule(freq: freq, interval: max(1, parts["INTERVAL"].flatMap { Int($0) } ?? 1))
        if let c = parts["COUNT"] { rule.count = max(1, Int(c) ?? 1) }
        if let u = parts["UNTIL"] { rule.until = parseTime(u, params: [:]) }
        if let b = parts["BYDAY"] {
            rule.byDay = b.components(separatedBy: ",").compactMap { code in
                let c = code.trimmingCharacters(in: .whitespaces).uppercased()
                guard c.count >= 2, let wd = weekdayCodes.firstIndex(of: String(c.suffix(2))) else { return nil }
                let ordinal = c.dropLast(2)
                if ordinal.isEmpty { return RRule.ByDay(wd: wd, n: 0) }
                guard let n = Int(ordinal), abs(n) <= 99 else { return nil }
                return RRule.ByDay(wd: wd, n: n)
            }
        }
        if let b = parts["BYMONTHDAY"] {
            rule.byMonthDay = b.components(separatedBy: ",").compactMap { Int($0.trimmingCharacters(in: .whitespaces)) }.filter { $0 != 0 && abs($0) <= 31 }
        }
        return rule
    }

    /// Instant of an iCalendar time; floating and all-day times are read in the user's zone.
    public static func instant(of t: ICSTime, localTZ: String) -> Int {
        if t.allDay { return Civil.zonedToUTC(Civil.midnight(t.date.date), localTZ) }
        switch t.zone {
        case .utc: return Civil.utcMs(t.date)
        case .tz(let tz): return Civil.zonedToUTC(t.date, tz)
        case .floating: return Civil.zonedToUTC(t.date, localTZ)
        }
    }

    public static func parse(_ text: String, now: Int) -> CalendarData {
        var events: [(event: BusyEvent, uid: String?)] = []
        var overridden: [String: [ICSTime]] = [:]
        var skipped = 0
        var current: [Prop]?
        var nested = 0
        for line in unfold(text) {
            guard let p = parseLine(line) else { continue }
            if p.name == "BEGIN" {
                if p.value.uppercased() == "VEVENT" && current == nil { current = [] } else if current != nil { nested += 1 }
                continue
            }
            if p.name == "END" {
                if nested > 0 {
                    nested -= 1
                } else if p.value.uppercased() == "VEVENT", let props = current {
                    if let ev = build(props, overridden: &overridden) { events.append(ev) } else { skipped += 1 }
                    current = nil
                }
                continue
            }
            if current != nil && nested == 0 { current?.append(p) }
        }
        let out = events.map { item -> BusyEvent in
            var ev = item.event
            if let uid = item.uid, ev.rrule != nil { ev.exdates += overridden[uid] ?? [] }
            return ev
        }
        return CalendarData(importedAt: now, events: out, skipped: skipped)
    }

    private static func build(_ props: [Prop], overridden: inout [String: [ICSTime]]) -> (event: BusyEvent, uid: String?)? {
        func get(_ n: String) -> Prop? { props.first { $0.name == n } }
        let uid = get("UID")?.value.trimmingCharacters(in: .whitespaces)
        let start = get("DTSTART").flatMap { parseTime($0.value, params: $0.params) }
        if let rid = get("RECURRENCE-ID"), let uid, !uid.isEmpty, let t = parseTime(rid.value, params: rid.params) {
            // A moved or cancelled occurrence of a recurring event: the original slot is no longer busy.
            overridden[uid, default: []].append(t)
        }
        guard let start else { return nil }
        if get("STATUS")?.value.trimmingCharacters(in: .whitespaces).uppercased() == "CANCELLED" { return nil }
        if get("TRANSP")?.value.trimmingCharacters(in: .whitespaces).uppercased() == "TRANSPARENT" { return nil }
        let end = get("DTEND").flatMap { parseTime($0.value, params: $0.params) }
        let duration = get("DURATION").flatMap { parseDuration($0.value) }
        var durationMs = 0
        var days = 0
        if start.allDay {
            if let end, end.allDay {
                days = Civil.dayNumber(end.date.date) - Civil.dayNumber(start.date.date)
            } else if let duration {
                days = Int((Double(duration) / Double(Civil.dayMs)).rounded())
            } else {
                days = 1
            }
            if days <= 0 { return nil }
        } else {
            if let end, !end.allDay { durationMs = instant(of: end, localTZ: "UTC") - instant(of: start, localTZ: "UTC") } else { durationMs = duration ?? 0 }
            if durationMs <= 0 { return nil }
        }
        var exdates: [ICSTime] = []
        for ex in props where ex.name == "EXDATE" {
            for v in ex.value.components(separatedBy: ",") { if let t = parseTime(v, params: ex.params) { exdates.append(t) } }
        }
        let event = BusyEvent(start: start, durationMs: durationMs, days: days, rrule: get("RRULE").flatMap { parseRRule($0.value) }, exdates: exdates)
        return (event, uid?.isEmpty == false ? uid : nil)
    }

    /// Candidate start dates of a recurrence, ascending from DTSTART; `visit` returns false to stop.
    static func recurrenceDates(start: CivilDate, rule r: RRule, visit: (CivilDate) -> Bool) {
        let startDay = Civil.dayNumber(start)
        let plainDays = (r.byDay ?? []).filter { $0.n == 0 }.map(\.wd)
        var steps = 0
        func emit(_ c: CivilDate) -> Bool {
            steps += 1
            return steps <= maxRecurrenceSteps && visit(c)
        }
        switch r.freq {
        case .daily:
            var k = 0
            while true {
                let c = Civil.fromDayNumber(startDay + k * r.interval)
                k += 1
                if plainDays.isEmpty || plainDays.contains(Civil.weekday(c)) {
                    if !emit(c) { return }
                } else if k > maxRecurrenceSteps * 7 {
                    return
                }
            }
        case .weekly:
            let monday = startDay - (Civil.weekday(start) + 6) % 7
            let offsets = Set((plainDays.isEmpty ? [Civil.weekday(start)] : plainDays).map { ($0 + 6) % 7 }).sorted()
            var w = 0
            while w <= maxRecurrenceSteps {
                for off in offsets {
                    let day = monday + w * 7 * r.interval + off
                    if day >= startDay, !emit(Civil.fromDayNumber(day)) { return }
                }
                w += 1
            }
        case .monthly:
            var k = 0
            while k <= maxRecurrenceSteps {
                let mi = start.m - 1 + k * r.interval
                k += 1
                let y = start.y + mi / 12
                let m = mi % 12 + 1
                let dim = Civil.daysInMonth(y, m)
                var ds: Set<Int> = []
                if let byMonthDay = r.byMonthDay, !byMonthDay.isEmpty {
                    for n in byMonthDay { ds.insert(n > 0 ? n : dim + 1 + n) }
                } else if let byDay = r.byDay, !byDay.isEmpty {
                    for b in byDay {
                        let all = (1...dim).filter { Civil.weekday(CivilDate(y: y, m: m, d: $0)) == b.wd }
                        if b.n == 0 {
                            ds.formUnion(all)
                        } else {
                            let i = b.n > 0 ? b.n - 1 : all.count + b.n
                            if all.indices.contains(i) { ds.insert(all[i]) }
                        }
                    }
                } else {
                    ds.insert(start.d)
                }
                for d in ds.sorted() where d >= 1 && d <= dim {
                    let c = CivilDate(y: y, m: m, d: d)
                    if Civil.dayNumber(c) >= startDay, !emit(c) { return }
                }
            }
        case .yearly:
            var k = 0
            while k <= maxRecurrenceSteps {
                let y = start.y + k * r.interval
                k += 1
                if start.d <= Civil.daysInMonth(y, start.m), !emit(CivilDate(y: y, m: start.m, d: start.d)) { return }
            }
        }
    }

    /// Busy intervals of one event that overlap [from, to).
    public static func occurrences(of ev: BusyEvent, from: Int, to: Int, localTZ: String) -> [Interval] {
        var out: [Interval] = []
        func at(_ c: CivilDate) -> Interval {
            var t = ev.start
            t.date.y = c.y
            t.date.m = c.m
            t.date.d = c.d
            let s = instant(of: t, localTZ: localTZ)
            let e =
                ev.start.allDay
                ? Civil.zonedToUTC(Civil.midnight(Civil.fromDayNumber(Civil.dayNumber(c) + ev.days)), localTZ) : s + ev.durationMs
            return Interval(start: s, end: e)
        }
        func push(_ iv: Interval) { if iv.end > from && iv.start < to { out.append(iv) } }
        guard let r = ev.rrule else {
            push(at(ev.start.date.date))
            return out
        }
        var untilMs = Int.max
        var untilDay = Int.max
        if let u = r.until {
            untilDay = Civil.dayNumber(u.date.date) + 1
            untilMs =
                u.allDay ? Civil.zonedToUTC(Civil.midnight(Civil.fromDayNumber(untilDay)), localTZ) - 1 : instant(of: u, localTZ: localTZ)
        }
        enum Key: Hashable { case day(Int), time(Int) }
        let excluded = Set(ev.exdates.map { x -> Key in x.allDay || ev.start.allDay ? .day(Civil.dayNumber(x.date.date)) : .time(instant(of: x, localTZ: localTZ)) })
        // Days well before the window are skipped without time-zone maths (unless COUNT needs them counted).
        let spanDays = ev.start.allDay ? ev.days : (ev.durationMs + Civil.dayMs - 1) / Civil.dayMs
        let firstUsefulDay = Civil.floorDiv(from, Civil.dayMs) - 2 - spanDays
        let lastDay = Civil.floorDiv(to, Civil.dayMs) + 2
        var count = 0
        recurrenceDates(start: ev.start.date.date, rule: r) { c in
            let dn = Civil.dayNumber(c)
            if dn > untilDay || dn > lastDay { return false }
            count += 1
            if let limit = r.count, count > limit { return false }
            if dn < firstUsefulDay { return true }
            let iv = at(c)
            if iv.start > untilMs { return false }
            if excluded.contains(ev.start.allDay ? .day(dn) : .time(iv.start)) { return true }
            push(iv)
            return true
        }
        return out
    }

    /// All busy intervals in [from, to), sorted and merged.
    public static func busyIntervals(_ cal: CalendarData, from: Int, to: Int, localTZ: String) -> [Interval] {
        merge(cal.events.flatMap { occurrences(of: $0, from: from, to: to, localTZ: localTZ) })
    }

    /// Sorts and merges overlapping or touching intervals.
    public static func merge(_ intervals: [Interval]) -> [Interval] {
        var merged: [Interval] = []
        for iv in intervals.sorted(by: { $0.start < $1.start }) {
            if let last = merged.last, iv.start <= last.end {
                merged[merged.count - 1].end = max(last.end, iv.end)
            } else {
                merged.append(iv)
            }
        }
        return merged
    }
}
