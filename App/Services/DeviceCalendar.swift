import AirlockTools
import EventKit
import Foundation

/// Busy times from the user's calendars (EventKit, read-only), for the free-time tool.
///
/// Guarantees: reads **only** each event's start, end, availability and status. Titles, notes, places,
/// attendees and calendar names are never read, so they can't be stored, shown to a model, or leak. Nothing is
/// written to the calendar, and nothing read here is saved: busy ranges are fetched when a tool call the user
/// allowed needs them, turned into free slots on this device, and dropped.
final class DeviceCalendar: @unchecked Sendable {
    static let shared = DeviceCalendar()

    private let store = EKEventStore()

    enum Access: Sendable { case granted, notAsked, denied }

    var access: Access {
        switch EKEventStore.authorizationStatus(for: .event) {
        case .fullAccess: .granted
        case .notDetermined: .notAsked
        default: .denied
        }
    }

    /// Shows the system prompt (once). Returns whether Airlock may read busy times.
    func requestAccess() async -> Bool {
        (try? await store.requestFullAccessToEvents()) ?? false
    }

    /// Busy ranges overlapping [from, to), in milliseconds since 1970. Events marked free or cancelled don't count.
    func busy(from: Int, to: Int) -> [Interval] {
        guard access == .granted, to > from else { return [] }
        let predicate = store.predicateForEvents(
            withStart: Date(timeIntervalSince1970: Double(from) / 1000), end: Date(timeIntervalSince1970: Double(to) / 1000), calendars: nil)
        return store.events(matching: predicate).compactMap { event in
            guard event.availability != .free, event.status != .canceled, let start = event.startDate, let end = event.endDate, end > start
            else { return nil }
            return Interval(start: Int(start.timeIntervalSince1970 * 1000), end: Int(end.timeIntervalSince1970 * 1000))
        }
    }
}

/// A fictional calendar for trying "Propose a meeting time" without real data (the twin of
/// `web/src/app/sampleCalendar.ts`). Built relative to today, in floating local times.
enum SampleCalendar {
    static func ics(now: Int, timeZone: String) -> String {
        let monday = Civil.dayNumber(Civil.nextMonday(now: now, timeZone))
        func two(_ n: Int) -> String { n < 10 ? "0\(n)" : "\(n)" }
        func date(_ offset: Int) -> String {
            let c = Civil.fromDayNumber(monday + offset)
            return "\(c.y)\(two(c.m))\(two(c.d))"
        }
        func stamp(_ offset: Int, _ h: Int, _ mi: Int = 0) -> String { "\(date(offset))T\(two(h))\(two(mi))00" }
        func event(_ uid: String, _ start: String, _ end: String, _ extra: [String] = []) -> [String] {
            let allDay = start.count == 8
            return ["BEGIN:VEVENT", "UID:\(uid)@sample.airlock", "DTSTART\(allDay ? ";VALUE=DATE" : ""):\(start)", "DTEND\(allDay ? ";VALUE=DATE" : ""):\(end)"]
                + extra + ["END:VEVENT"]
        }
        var lines = ["BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Airlock//Sample calendar (fictional)//EN"]
        lines += event("standup", stamp(-7, 9), stamp(-7, 9, 30), ["RRULE:FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR"])
        lines += event("workshop", stamp(0, 9, 30), stamp(0, 17))
        lines += event("dentist", stamp(1, 10), stamp(1, 11, 30))
        lines += event("review", stamp(1, 13), stamp(1, 15))
        lines += event("focus", stamp(2, 9, 30), stamp(2, 14))
        lines += event("away", date(3), date(4))
        lines += event("lunch", stamp(4, 12), stamp(4, 13, 30))
        lines += event("call", stamp(4, 15), stamp(4, 17))
        lines.append("END:VCALENDAR")
        return lines.joined(separator: "\r\n")
    }
}
