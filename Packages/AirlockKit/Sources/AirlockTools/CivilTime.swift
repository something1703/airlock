import Foundation

// Calendar dates and time zones for the private tools (the native port of the date helpers in web/src/engine/tools.ts).
// Instants are milliseconds since 1970 (`Int`), as on the web, so the three engines compute the same slots.

/// A calendar date (month 1–12).
public struct CivilDate: Sendable, Hashable, Codable {
    public var y: Int
    public var m: Int
    public var d: Int

    public init(y: Int, m: Int, d: Int) {
        self.y = y
        self.m = m
        self.d = d
    }
}

/// A wall-clock date and time.
public struct CivilDateTime: Sendable, Hashable, Codable {
    public var y: Int
    public var m: Int
    public var d: Int
    public var h: Int
    public var mi: Int
    public var s: Int

    public init(y: Int, m: Int, d: Int, h: Int = 0, mi: Int = 0, s: Int = 0) {
        self.y = y
        self.m = m
        self.d = d
        self.h = h
        self.mi = mi
        self.s = s
    }

    public var date: CivilDate { CivilDate(y: y, m: m, d: d) }
}

/// A busy or free range, in milliseconds since 1970.
public struct Interval: Sendable, Hashable, Codable {
    public var start: Int
    public var end: Int

    public init(start: Int, end: Int) {
        self.start = start
        self.end = end
    }
}

/// Pure date arithmetic (proleptic Gregorian) and IANA time-zone conversion.
public enum Civil {
    static let dayMs = 86_400_000
    static let minuteMs = 60_000

    static func floorDiv(_ a: Int, _ b: Int) -> Int { a >= 0 ? a / b : -((-a + b - 1) / b) }

    /// Days since 1970-01-01.
    public static func dayNumber(_ c: CivilDate) -> Int {
        let y = c.m <= 2 ? c.y - 1 : c.y
        let era = floorDiv(y, 400)
        let yoe = y - era * 400
        let doy = (153 * (c.m + (c.m > 2 ? -3 : 9)) + 2) / 5 + c.d - 1
        let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146_097 + doe - 719_468
    }

    public static func fromDayNumber(_ n: Int) -> CivilDate {
        let z = n + 719_468
        let era = floorDiv(z, 146_097)
        let doe = z - era * 146_097
        let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365
        let doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        let mp = (5 * doy + 2) / 153
        let d = doy - (153 * mp + 2) / 5 + 1
        let m = mp < 10 ? mp + 3 : mp - 9
        return CivilDate(y: yoe + era * 400 + (m <= 2 ? 1 : 0), m: m, d: d)
    }

    /// 0 = Sunday … 6 = Saturday.
    public static func weekday(_ c: CivilDate) -> Int {
        let r = (dayNumber(c) + 4) % 7
        return r < 0 ? r + 7 : r
    }

    static func pad(_ n: Int) -> String { n < 10 ? "0\(n)" : "\(n)" }

    public static func isoDate(_ c: CivilDate) -> String {
        let year = c.y >= 0 && c.y < 1000 ? String(repeating: "0", count: 4 - "\(c.y)".count) + "\(c.y)" : "\(c.y)"
        return "\(year)-\(pad(c.m))-\(pad(c.d))"
    }

    public static func daysInMonth(_ y: Int, _ m: Int) -> Int {
        dayNumber(m == 12 ? CivilDate(y: y + 1, m: 1, d: 1) : CivilDate(y: y, m: m + 1, d: 1)) - dayNumber(CivilDate(y: y, m: m, d: 1))
    }

    /// Strict `YYYY-MM-DD` (rejects 2026-02-30).
    public static func parseISODate(_ value: Any?) -> CivilDate? {
        guard let s = value as? String else { return nil }
        let t = s.trimmingCharacters(in: .whitespacesAndNewlines)
        let parts = t.split(separator: "-", omittingEmptySubsequences: false)
        guard t.utf8.count == 10, parts.count == 3, parts[0].count == 4, parts[1].count == 2, parts[2].count == 2,
            t.utf8.allSatisfy({ ($0 >= 48 && $0 <= 57) || $0 == 45 }), let y = Int(parts[0]), let m = Int(parts[1]), let d = Int(parts[2]),
            m >= 1, m <= 12, d >= 1, d <= daysInMonth(y, m)
        else { return nil }
        return CivilDate(y: y, m: m, d: d)
    }

    /// Milliseconds since 1970 of a wall-clock time read as UTC.
    public static func utcMs(_ c: CivilDateTime) -> Int {
        dayNumber(c.date) * dayMs + ((c.h * 60 + c.mi) * 60 + c.s) * 1000
    }

    public static func isValidTimeZone(_ id: String) -> Bool { id == "UTC" || TimeZone(identifier: id) != nil }

    static func offsetMs(at ms: Int, _ tz: String) -> Int {
        guard tz != "UTC", let zone = TimeZone(identifier: tz) else { return 0 }
        return zone.secondsFromGMT(for: Date(timeIntervalSince1970: Double(floorDiv(ms, 1000)))) * 1000
    }

    /// Wall-clock fields of an instant in an IANA zone.
    public static func zonedParts(_ ms: Int, _ tz: String) -> CivilDateTime {
        let local = floorDiv(ms, 1000) * 1000 + offsetMs(at: ms, tz)
        let day = floorDiv(local, dayMs)
        let rest = (local - day * dayMs) / 1000
        let c = fromDayNumber(day)
        return CivilDateTime(y: c.y, m: c.m, d: c.d, h: rest / 3600, mi: rest % 3600 / 60, s: rest % 60)
    }

    /// The instant a wall-clock time happens in `tz` (DST gaps resolve forward, overlaps to the first).
    public static func zonedToUTC(_ c: CivilDateTime, _ tz: String) -> Int {
        let guess = utcMs(c)
        if tz == "UTC" { return guess }
        let o1 = offsetMs(at: guess, tz)
        var t = guess - o1
        let o2 = offsetMs(at: t, tz)
        if o2 != o1 { t = guess - o2 }
        return t
    }

    static func midnight(_ c: CivilDate) -> CivilDateTime { CivilDateTime(y: c.y, m: c.m, d: c.d) }

    static let weekdayShort = ["Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"]
    static let weekdayLong = ["Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday"]
    static let monthShort = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"]

    /// "Tue 24 Nov"
    public static func dayLabel(_ c: CivilDate) -> String { "\(weekdayShort[weekday(c)]) \(c.d) \(monthShort[c.m - 1])" }

    /// "Tue 24 Nov, 3:00–4:00 pm" (local time; the meridiem is repeated only when it changes).
    public static func slotLabel(start: Int, end: Int, _ tz: String) -> String {
        func clock(_ p: CivilDateTime) -> (t: String, ap: String) { ("\(p.h % 12 == 0 ? 12 : p.h % 12):\(pad(p.mi))", p.h < 12 ? "am" : "pm") }
        let a = zonedParts(start, tz)
        let ca = clock(a)
        let cb = clock(zonedParts(end, tz))
        return "\(dayLabel(a.date)), \(ca.ap == cb.ap ? ca.t : "\(ca.t) \(ca.ap)")–\(cb.t) \(cb.ap)"
    }

    /// Monday and Sunday of the week `offsetWeeks` from the one containing `today`.
    static func week(of today: CivilDate, offsetWeeks: Int) -> (start: CivilDate, end: CivilDate) {
        let monday = dayNumber(today) - (weekday(today) + 6) % 7 + offsetWeeks * 7
        return (fromDayNumber(monday), fromDayNumber(monday + 6))
    }

    /// Monday of next week in `tz`.
    public static func nextMonday(now: Int, _ tz: String) -> CivilDate { week(of: zonedParts(now, tz).date, offsetWeeks: 1).start }
}
