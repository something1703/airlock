import AirlockCore
import AirlockDetect
import AirlockSeal
import Foundation

// Private tools (F-23, docs/02-ARCHITECTURE.md §6.3, docs/04-PROMPTS.md §6) — the native port of web/src/engine/tools.ts.
//
// The cloud model answering a *sealed* request may ask for help from tools that run on this device:
//   today_context   — today's date and the coming days (no time zone or location: those are quasi-identifiers)
//   get_entity_role — the role behind a placeholder ("the user's landlord"), never the real value
//   find_free_slots — free times from the user's calendar (EventKit busy times, or an imported .ics);
//                     only free ranges leave, never event titles, places or attendees
// Every call asks the user first. Every result — including refusals — goes through `EgressGate.sealToolResult`
// before it is returned to the model (INV-5).

public enum ToolName: String, Sendable, Hashable, Codable, CaseIterable {
    case todayContext = "today_context"
    case findFreeSlots = "find_free_slots"
    case getEntityRole = "get_entity_role"
}

/// A value in a tool's JSON reply.
public enum ToolValue: Sendable, Hashable {
    case string(String)
    case int(Int)
    case strings([String])
}

/// A tool's reply: a flat JSON object with a fixed key order, so what the user is shown is what is sent.
public struct ToolPayload: Sendable, Hashable {
    public var fields: [Field]

    public struct Field: Sendable, Hashable {
        public let key: String
        public let value: ToolValue
    }

    public init(_ fields: KeyValuePairs<String, ToolValue>) {
        self.fields = fields.map { Field(key: $0.key, value: $0.value) }
    }

    public subscript(key: String) -> ToolValue? { fields.first { $0.key == key }?.value }

    static func quoted(_ s: String) -> String {
        guard let data = try? JSONSerialization.data(withJSONObject: [s], options: [.withoutEscapingSlashes]) else { return "\"\"" }
        return String(String(decoding: data, as: UTF8.self).dropFirst().dropLast())
    }

    /// Compact JSON, keys in declaration order.
    public var json: String {
        let body = fields.map { f -> String in
            let v: String =
                switch f.value {
                case .string(let s): Self.quoted(s)
                case .int(let n): "\(n)"
                case .strings(let a): "[" + a.map(Self.quoted).joined(separator: ",") + "]"
                }
            return "\(Self.quoted(f.key)):\(v)"
        }
        return "{" + body.joined(separator: ",") + "}"
    }

    public static let declined = ToolPayload(["error": .string("user_declined")])
    public static let withheld = ToolPayload([
        "error": .string("withheld"), "message": .string("This result contained private details, so it was not shared."),
    ])
    public static let limit = ToolPayload(["error": .string("tool_limit_reached"), "message": .string("Answer now without more tools.")])
    public static let unknownTool = ToolPayload(["error": .string("unknown_tool")])
    public static let failed = ToolPayload(["error": .string("tool_failed")])
}

/// Where busy times come from. Both forms carry **only time ranges**.
public enum BusyCalendar: Sendable {
    /// An .ics file the user imported (parsed by `ICS.parse`).
    case imported(CalendarData)
    /// Busy ranges read on demand (EventKit on Apple platforms): `(from, to)` in ms → busy intervals.
    case live(@Sendable (_ from: Int, _ to: Int) -> [Interval])

    func busy(from: Int, to: Int, localTZ: String) -> [Interval] {
        switch self {
        case .imported(let data): ICS.busyIntervals(data, from: from, to: to, localTZ: localTZ)
        case .live(let read): ICS.merge(read(from, to).filter { $0.end > from && $0.start < to })
        }
    }
}

/// Everything a tool may read. Raw values in `entities` must never appear in a tool's output (the gate checks).
public struct ToolContext: Sendable {
    /// Milliseconds since 1970.
    public var now: Int
    /// The user's IANA zone (local computations only — it is never sent).
    public var timeZone: String
    public var entities: EntityMap
    public var calendar: BusyCalendar?

    public init(now: Int, timeZone: String, entities: EntityMap, calendar: BusyCalendar?) {
        self.now = now
        self.timeZone = timeZone
        self.entities = entities
        self.calendar = calendar
    }

    var today: CivilDate { Civil.zonedParts(now, timeZone).date }
}

/// What a tool call is asking for, for the consent card. Structured, so the app owns (and localises) the wording.
public enum ToolRequest: Sendable, Hashable {
    public enum Range: Sendable, Hashable {
        case thisWeek, nextWeek
        case on(String)
        case between(String, String)
    }
    public enum Subject: Sendable, Hashable {
        case you
        case entity(PrivacyCategory, number: String)
        case unknown
    }
    case today
    /// `range` and `minutes` are nil when the model's dates couldn't be read.
    case freeTime(range: Range?, minutes: Int?, maxResults: Int)
    /// `role` is the vetted role that would be shared, or nil when only the kind of detail would be.
    case role(Subject, role: String?)
    case unknownTool
    case overLimit
}

/// A tool that runs on the device.
public protocol PrivateTool: Sendable {
    var name: ToolName { get }
    /// What the model reads — descriptions matter.
    var spec: ToolSpec { get }
    func describe(_ args: [String: Any], _ ctx: ToolContext) -> ToolRequest
    func run(_ args: [String: Any], _ ctx: ToolContext) -> ToolPayload
}

public struct DateContextTool: PrivateTool {
    public init() {}
    public let name = ToolName.todayContext
    public var spec: ToolSpec {
        ToolSpec(
            name: name.rawValue,
            description:
                "Get today's date, the weekday, and the dates of this week, next week and the next 14 days, for scheduling and for resolving phrases like \"next Tuesday\". Does not reveal the user's location or time zone.",
            parameters: [])
    }

    public func describe(_ args: [String: Any], _ ctx: ToolContext) -> ToolRequest { .today }

    static func dayEntry(_ c: CivilDate) -> String { "\(Civil.weekdayShort[Civil.weekday(c)]) \(Civil.isoDate(c))" }

    public func run(_ args: [String: Any], _ ctx: ToolContext) -> ToolPayload {
        let today = ctx.today
        let tw = Civil.week(of: today, offsetWeeks: 0)
        let nw = Civil.week(of: today, offsetWeeks: 1)
        let upcoming = (0..<14).map { Self.dayEntry(Civil.fromDayNumber(Civil.dayNumber(today) + 1 + $0)) }
        return ToolPayload([
            "today": .string(Civil.isoDate(today)), "weekday": .string(Civil.weekdayLong[Civil.weekday(today)]),
            "this_week": .string("\(Self.dayEntry(tw.start)) to \(Self.dayEntry(tw.end))"),
            "next_week": .string("\(Self.dayEntry(nw.start)) to \(Self.dayEntry(nw.end))"), "upcoming": .strings(upcoming),
        ])
    }
}

public struct SlotQuery: Sendable, Hashable {
    public var startDate: CivilDate
    public var endDate: CivilDate
    public var minMinutes: Int
    public var maxResults: Int
}

public struct Slot: Sendable, Hashable {
    public var start: Int
    public var end: Int
    public var label: String
}

public struct CalendarTool: PrivateTool {
    public init() {}
    public let name = ToolName.findFreeSlots
    public var spec: ToolSpec {
        ToolSpec(
            name: name.rawValue,
            description:
                "Find times when the user is free, to suggest meeting times. Returns only free time ranges in the user's local time, never event details.",
            parameters: [
                ToolParameter(name: "start_date", kind: .string, description: "First day to search, as an ISO date (YYYY-MM-DD)."),
                ToolParameter(name: "end_date", kind: .string, description: "Last day to search (inclusive), as an ISO date (YYYY-MM-DD)."),
                ToolParameter(name: "min_minutes", kind: .integer, description: "How long the meeting is, in minutes."),
                ToolParameter(
                    name: "max_results", kind: .integer, description: "Maximum number of free slots to return (default 3).", optional: true),
            ])
    }

    static func clampInt(_ v: Any?, _ lo: Int, _ hi: Int, _ fallback: Int) -> Int {
        var n: Double?
        if let x = v as? NSNumber, !(v is Bool) { n = x.doubleValue } else if let s = v as? String { n = Double(s.trimmingCharacters(in: .whitespaces)) }
        guard let n, n.isFinite else { return fallback }
        return min(hi, max(lo, Int(n.rounded())))
    }

    /// Validated, clamped query: never before today, at most 31 days, 15–240 minutes, 1–5 results.
    public static func query(from args: [String: Any], _ ctx: ToolContext) -> SlotQuery? {
        guard let s = Civil.parseISODate(args["start_date"]), let e = Civil.parseISODate(args["end_date"]), Civil.dayNumber(e) >= Civil.dayNumber(s)
        else { return nil }
        let startDay = max(Civil.dayNumber(s), Civil.dayNumber(ctx.today))
        let endDay = min(Civil.dayNumber(e), startDay + 30)
        guard endDay >= startDay else { return nil }
        return SlotQuery(
            startDate: Civil.fromDayNumber(startDay), endDate: Civil.fromDayNumber(endDay), minMinutes: clampInt(args["min_minutes"], 15, 240, 30),
            maxResults: clampInt(args["max_results"], 1, 5, 3))
    }

    static func range(_ q: SlotQuery, _ ctx: ToolContext) -> ToolRequest.Range {
        let s = Civil.dayNumber(q.startDate)
        let e = Civil.dayNumber(q.endDate)
        for (offset, name) in [(0, ToolRequest.Range.thisWeek), (1, .nextWeek)] {
            let w = Civil.week(of: ctx.today, offsetWeeks: offset)
            if s >= Civil.dayNumber(w.start) && e <= Civil.dayNumber(w.end) && e - s >= 3 { return name }
        }
        return s == e ? .on(Civil.dayLabel(q.startDate)) : .between(Civil.dayLabel(q.startDate), Civil.dayLabel(q.endDate))
    }

    public func describe(_ args: [String: Any], _ ctx: ToolContext) -> ToolRequest {
        let q = Self.query(from: args, ctx)
        return .freeTime(range: q.map { Self.range($0, ctx) }, minutes: q?.minMinutes, maxResults: q?.maxResults ?? 3)
    }

    /// Free slots of `minMinutes` within working hours (9–17, weekdays), never in the past (≥ 1 h from now). Spreads
    /// across days: the first free slot of each day comes first, then second slots, so two proposals are on different days.
    public static func freeSlots(_ calendar: BusyCalendar?, _ q: SlotQuery, now: Int, timeZone tz: String) -> [Slot] {
        let align = 30 * Civil.minuteMs
        let len = q.minMinutes * Civil.minuteMs
        let startDay = Civil.dayNumber(q.startDate)
        let endDay = Civil.dayNumber(q.endDate)
        let from = Civil.zonedToUTC(Civil.midnight(q.startDate), tz)
        let to = Civil.zonedToUTC(Civil.midnight(Civil.fromDayNumber(endDay + 1)), tz)
        let busy = calendar?.busy(from: from, to: to, localTZ: tz) ?? []
        let earliest = now + 60 * Civil.minuteMs
        var perDay: [[Slot]] = []
        for dn in startDay...endDay {
            let day = Civil.fromDayNumber(dn)
            let wd = Civil.weekday(day)
            if wd == 0 || wd == 6 { continue }
            let ws = max(Civil.zonedToUTC(CivilDateTime(y: day.y, m: day.m, d: day.d, h: 9), tz), earliest)
            let we = Civil.zonedToUTC(CivilDateTime(y: day.y, m: day.m, d: day.d, h: 17), tz)
            var slots: [Slot] = []
            var cursor = ws
            for b in busy.filter({ $0.end > ws && $0.start < we }) + [Interval(start: we, end: we)] {
                let s = (cursor + align - 1) / align * align
                if s + len <= min(b.start, we) { slots.append(Slot(start: s, end: s + len, label: Civil.slotLabel(start: s, end: s + len, tz))) }
                cursor = max(cursor, b.end)
                if cursor >= we { break }
            }
            if !slots.isEmpty { perDay.append(slots) }
        }
        var picked: [Slot] = []
        var round = 0
        while picked.count < q.maxResults && perDay.contains(where: { $0.count > round }) {
            for d in perDay where d.count > round && picked.count < q.maxResults { picked.append(d[round]) }
            round += 1
        }
        return picked.sorted { $0.start < $1.start }
    }

    public func run(_ args: [String: Any], _ ctx: ToolContext) -> ToolPayload {
        guard let calendar = ctx.calendar else {
            return ToolPayload(["error": .string("no_calendar"), "message": .string("The user hasn't shared a calendar. Suggest times without it.")])
        }
        guard let q = Self.query(from: args, ctx) else {
            return ToolPayload(["error": .string("invalid_dates"), "message": .string("Use ISO dates (YYYY-MM-DD), start on or before end.")])
        }
        let slots = Self.freeSlots(calendar, q, now: ctx.now, timeZone: ctx.timeZone)
        if slots.isEmpty {
            return ToolPayload(["slots": .strings([]), "note": .string("The user has no free time of that length in that range.")])
        }
        return ToolPayload([
            "slots": .strings(slots.map(\.label)), "duration_minutes": .int(q.minMinutes), "note": .string("Times are in the user's local time."),
        ])
    }
}

public struct EntityRoleTool: PrivateTool {
    public init() {}
    public let name = ToolName.getEntityRole
    public var spec: ToolSpec {
        ToolSpec(
            name: name.rawValue, description: "Get more context about a placeholder's role, without revealing identity.",
            parameters: [ToolParameter(name: "placeholder", kind: .string, description: "The placeholder exactly as written, e.g. [[PERSON_1]].")])
    }

    static func placeholder(_ v: Any?) -> PlaceholderID? {
        guard var s = (v as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) else { return nil }
        if s.hasPrefix("[[") { s.removeFirst(2) }
        if s.hasSuffix("]]") { s.removeLast(2) }
        return PlaceholderID(string: s.uppercased())
    }

    /// The role as it may leave: only words from the shared role vocabulary (`RoleVocabulary`, FX-07), else nothing.
    /// "my landlord" → "the user's landlord".
    public static func vettedRole(_ hint: String?) -> String? {
        guard let hint, !hint.isEmpty, RoleVocabulary.allows(Sealer.rewriteRole(hint)) else { return nil }
        let t = hint.trimmingCharacters(in: .whitespacesAndNewlines)
        let lower = t.lowercased()
        if lower == "me" { return "the user" }
        if lower == "my" || lower.hasPrefix("my ") || lower.hasPrefix("my'") { return "the user's" + t.dropFirst(2) }
        return t
    }

    public func describe(_ args: [String: Any], _ ctx: ToolContext) -> ToolRequest {
        guard let id = Self.placeholder(args["placeholder"]), let e = ctx.entities[id] else { return .role(.unknown, role: nil) }
        if e.id.isMe { return .role(.you, role: Self.vettedRole(e.roleHint)) }
        let number = e.id.description.split(separator: "_").last.map(String.init) ?? ""
        return .role(.entity(e.category, number: number), role: Self.vettedRole(e.roleHint))
    }

    public func run(_ args: [String: Any], _ ctx: ToolContext) -> ToolPayload {
        guard let id = Self.placeholder(args["placeholder"]), let e = ctx.entities[id] else { return ToolPayload(["error": .string("unknown_placeholder")]) }
        if e.id.isMe {
            return ToolPayload(["placeholder": .string(id.token), "kind": .string("person"), "role": .string("the user — the person you are helping")])
        }
        return ToolPayload([
            "placeholder": .string(id.token), "kind": .string(e.category.rawValue),
            "role": .string(Self.vettedRole(e.roleHint) ?? "no further context available"),
        ])
    }
}
