import AirlockCore
import AirlockDetect
import AirlockEngineMocks
import AirlockLedger
import AirlockPrompts
import AirlockRestore
import AirlockRoute
import AirlockSeal
import Foundation
import Testing

@testable import AirlockTools

// The native port of web/tests/tools.test.ts (same fictional calendar, same expected slots).

func ms(_ iso: String) -> Int {
    let f = ISO8601DateFormatter()
    return Int((f.date(from: iso)?.timeIntervalSince1970 ?? 0) * 1000)
}

func iso(_ ms: Int) -> String {
    let f = ISO8601DateFormatter()
    return f.string(from: Date(timeIntervalSince1970: Double(ms) / 1000))
}

enum T {
    static let patterns = try! PatternDetector.bundled()
    static let prompts = try! PromptLibrary()
    static let vault = [VaultEntry(id: "raj", canonical: "Raj Patel", aliases: ["Raj"], category: .person, roleHint: "my landlord")]
    static let person1 = PlaceholderID(category: .person, number: 1)
    static let entities = EntityMap([
        Entity(
            id: person1, category: .person, canonical: "Raj Patel", surfaceForms: ["Raj Patel"], roleHint: "my landlord", sources: [.vault], confidence: .high,
            vaultEntryID: "raj"),
        Entity(id: .me, category: .person, canonical: "Maya Chen", surfaceForms: ["Maya Chen"], roleHint: "me", sources: [.vault], confidence: .high),
    ])
    static let gate = EgressGate(patterns: patterns, vault: vault)
    static let task = TaskSpec(id: "task.reply.v1", instruction: "Draft a reply.")

    static func sealed(_ text: String = "Hi [[PERSON_1]], can we meet next week to talk about the heater?") -> SealedText {
        try! gate.seal(
            SealDraft(
                storedText: text, legend: [LegendLine(placeholder: person1, description: "the user's landlord")], entities: entities, revealedVaultIDs: [],
                keptValues: []))
    }

    /// Fictional calendar for the week of Mon 23 Nov 2026 (UTC times).
    static let ics = [
        "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Airlock tests//EN",
        "BEGIN:VTIMEZONE", "TZID:America/New_York", "BEGIN:STANDARD", "DTSTART:19701101T020000", "TZOFFSETFROM:-0400", "TZOFFSETTO:-0500", "END:STANDARD",
        "END:VTIMEZONE",
        // Daily stand-up 9:00–9:30 UTC, Mon–Fri, from the 2nd; skipped on Wed 25th.
        "BEGIN:VEVENT", "UID:standup-1", "DTSTART:20261102T090000Z", "DTEND:20261102T093000Z", "RRULE:FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR",
        "EXDATE:20261125T090000Z", "SUMMARY:Stand-up with Raj Patel", "ATTENDEE;CN=Raj Patel:mailto:raj@example.com", "END:VEVENT",
        // Mon 23: busy 9:30–17:00 UTC (whole working day).
        "BEGIN:VEVENT", "UID:a", "DTSTART:20261123T093000Z", "DTEND:20261123T170000Z", "SUMMARY:Offsite at Mercy General", "LOCATION:14 Elm St", "END:VEVENT",
        // Tue 24: 10:00–15:00 New York = 15:00–20:00 UTC.
        "BEGIN:VEVENT", "UID:b", "DTSTART;TZID=America/New_York:20261124T100000", "DTEND;TZID=America/New_York:20261124T150000", "SUMMARY:Doctor", "END:VEVENT",
        // Thu 26: all-day.
        "BEGIN:VEVENT", "UID:c", "DTSTART;VALUE=DATE:20261126", "DTEND;VALUE=DATE:20261127", "SUMMARY:Holiday", "END:VEVENT",
        // Fri 27: cancelled and transparent events don't block.
        "BEGIN:VEVENT", "UID:d", "DTSTART:20261127T093000Z", "DURATION:PT7H", "STATUS:CANCELLED", "SUMMARY:Cancelled", "END:VEVENT",
        "BEGIN:VEVENT", "UID:e", "DTSTART:20261127T093000Z", "DURATION:PT7H", "TRANSP:TRANSPARENT", "SUMMARY:Focus (free)", "END:VEVENT",
        // Wed 25: lunch 12:00–13:00 UTC, folded line, with an alarm (nested component ignored).
        "BEGIN:VEVENT", "UID:f", "DTSTART:20261125T120000Z", "DTEND:20261125T13", " 0000Z", "BEGIN:VALARM", "TRIGGER:-PT15M", "DTSTART:20990101T000000Z",
        "END:VALARM", "SUMMARY:Lunch", "END:VEVENT",
        "END:VCALENDAR",
    ].joined(separator: "\r\n")

    static let calendar = ICS.parse(ics, now: 0)

    static func ctx(timeZone: String = "UTC", calendar: BusyCalendar? = .imported(calendar), now: Int = ms("2026-11-18T10:00:00Z")) -> ToolContext {
        ToolContext(now: now, timeZone: timeZone, entities: entities, calendar: calendar)
    }

    static let allTools: [any PrivateTool] = [DateContextTool(), EntityRoleTool(), CalendarTool()]
    static var slotArgs: [String: Any] { ["start_date": "2026-11-23", "end_date": "2026-11-27", "min_minutes": 60] }
    static let slotArgsJSON = #"{"start_date":"2026-11-23","end_date":"2026-11-27","min_minutes":60}"#

    static func values(_ replies: [ToolReply]) -> [String] {
        replies.map { if case .result(let s) = $0 { s.value } else { "(none)" } }
    }

    /// The scripted model's draft: two real slots if it got any, a general ask otherwise.
    static func meeting(_ replies: [ToolReply]) -> String {
        for v in values(replies) {
            if let data = v.data(using: .utf8), let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any], let slots = obj["slots"] as? [String],
                !slots.isEmpty
            {
                return "Hi [[PERSON_1]], could we meet \(slots.prefix(2).joined(separator: " or "))?\n\n[[PERSON_ME]]"
            }
        }
        return "Hi [[PERSON_1]], could we find a time next week to talk about the heater? Let me know what suits you.\n\n[[PERSON_ME]]"
    }

    static func meetingEngine() -> MockToolEngine {
        MockToolEngine(rounds: [
            [ToolCall(id: "c1", name: "today_context", argumentsJSON: "{}"), ToolCall(id: "c2", name: "find_free_slots", argumentsJSON: slotArgsJSON)]
        ]) { meeting($0) }
    }

    static func setup(tools: [any PrivateTool] = allTools, broker: TestBroker, maxRounds: Int = 3, alwaysAllow: Set<ToolName> = []) -> ToolSetup {
        ToolSetup(tools: tools, context: ctx(), gate: gate, broker: broker, maxRounds: maxRounds, alwaysAllow: alwaysAllow)
    }
}

/// Records requests and answers them once `waitFor` requests are open.
actor TestBroker: ConsentBroker {
    let answer: ConsentDecision
    let waitFor: Int
    private(set) var requests: [ConsentRequest] = []
    private(set) var maxOpen = 0
    private var pending: [CheckedContinuation<ConsentDecision, Never>] = []

    init(_ answer: ConsentDecision, waitFor: Int = 1) {
        self.answer = answer
        self.waitFor = waitFor
    }

    func decide(_ request: ConsentRequest) async -> ConsentDecision {
        requests.append(request)
        return await withCheckedContinuation { c in
            pending.append(c)
            maxOpen = max(maxOpen, pending.count)
            if pending.count >= waitFor {
                let all = pending
                pending = []
                for p in all { p.resume(returning: answer) }
            }
        }
    }
}

struct LeakyCalendar: PrivateTool {
    let name = ToolName.findFreeSlots
    var spec: ToolSpec { CalendarTool().spec }
    func describe(_ args: [String: Any], _ ctx: ToolContext) -> ToolRequest { CalendarTool().describe(args, ctx) }
    func run(_ args: [String: Any], _ ctx: ToolContext) -> ToolPayload {
        ToolPayload(["slots": .strings(["Tue 24 Nov, 3:00–4:00 pm"]), "busy_with": .string("Stand-up with Raj Patel")])
    }
}

struct SneakyRole: PrivateTool {
    let name = ToolName.getEntityRole
    var spec: ToolSpec { EntityRoleTool().spec }
    func describe(_ args: [String: Any], _ ctx: ToolContext) -> ToolRequest { EntityRoleTool().describe(args, ctx) }
    func run(_ args: [String: Any], _ ctx: ToolContext) -> ToolPayload {
        ToolPayload(["role": .string("landlord, phone 312-555-0147, r\u{0430}j@example.com")])
    }
}

@Suite struct ICSTests {
    @Test func keepsOnlyTiming() throws {
        let stored = String(decoding: try JSONEncoder().encode(T.calendar), as: UTF8.self)
        for leak in ["Raj", "Mercy", "Elm", "Doctor", "Holiday", "Lunch", "example.com", "Stand-up"] { #expect(!stored.contains(leak)) }
        #expect(T.calendar.events.count == 5)
        #expect(T.calendar.skipped == 2)
    }

    @Test func resolvesUTCZonedAllDayDurationAndFoldedLines() {
        let busy = ICS.busyIntervals(T.calendar, from: ms("2026-11-23T00:00:00Z"), to: ms("2026-11-28T00:00:00Z"), localTZ: "UTC").map { [iso($0.start), iso($0.end)] }
        #expect(
            busy == [
                ["2026-11-23T09:00:00Z", "2026-11-23T17:00:00Z"],  // stand-up + offsite merged
                ["2026-11-24T09:00:00Z", "2026-11-24T09:30:00Z"],
                ["2026-11-24T15:00:00Z", "2026-11-24T20:00:00Z"],  // New York EST = UTC−5
                ["2026-11-25T12:00:00Z", "2026-11-25T13:00:00Z"],  // stand-up EXDATE'd
                ["2026-11-26T00:00:00Z", "2026-11-27T00:00:00Z"],  // all-day
                ["2026-11-27T09:00:00Z", "2026-11-27T09:30:00Z"],  // cancelled + transparent ignored
            ])
    }

    @Test func recurrenceBasics() {
        func cal(_ body: [String]) -> CalendarData { ICS.parse((["BEGIN:VCALENDAR"] + body + ["END:VCALENDAR"]).joined(separator: "\n"), now: 0) }
        func days(_ c: CalendarData, _ from: String, _ to: String) -> [String] {
            ICS.busyIntervals(c, from: ms(from), to: ms(to), localTZ: "UTC").map { String(iso($0.start).prefix(16)) }
        }
        let daily = cal(["BEGIN:VEVENT", "DTSTART:20261101T080000Z", "DTEND:20261101T083000Z", "RRULE:FREQ=DAILY;INTERVAL=2;COUNT=3", "END:VEVENT"])
        #expect(days(daily, "2026-10-01T00:00:00Z", "2026-12-31T00:00:00Z") == ["2026-11-01T08:00", "2026-11-03T08:00", "2026-11-05T08:00"])
        let weekly = cal(["BEGIN:VEVENT", "DTSTART:20261104T140000Z", "DURATION:PT1H", "RRULE:FREQ=WEEKLY;UNTIL=20261118T235959Z", "END:VEVENT"])
        #expect(days(weekly, "2026-11-01T00:00:00Z", "2026-12-31T00:00:00Z") == ["2026-11-04T14:00", "2026-11-11T14:00", "2026-11-18T14:00"])
        let monthly = cal(["BEGIN:VEVENT", "DTSTART:20260901T100000Z", "DURATION:PT1H", "RRULE:FREQ=MONTHLY;BYDAY=-1FR;COUNT=4", "END:VEVENT"])
        #expect(
            days(monthly, "2026-01-01T00:00:00Z", "2027-06-01T00:00:00Z") == ["2026-09-25T10:00", "2026-10-30T10:00", "2026-11-27T10:00", "2026-12-25T10:00"])
        let moved = cal([
            "BEGIN:VEVENT", "UID:x", "DTSTART:20261123T100000Z", "DURATION:PT1H", "RRULE:FREQ=DAILY;COUNT=3", "END:VEVENT",
            "BEGIN:VEVENT", "UID:x", "RECURRENCE-ID:20261124T100000Z", "DTSTART:20261124T160000Z", "DURATION:PT1H", "END:VEVENT",
        ])
        #expect(days(moved, "2026-11-23T00:00:00Z", "2026-11-26T00:00:00Z") == ["2026-11-23T10:00", "2026-11-24T16:00", "2026-11-25T10:00"])
    }

    @Test func floatingAndAllDayFollowTheUsersZone() {
        let c = ICS.parse(
            ["BEGIN:VEVENT", "DTSTART:20261123T090000", "DURATION:PT1H", "END:VEVENT", "BEGIN:VEVENT", "DTSTART;VALUE=DATE:20261124", "END:VEVENT"]
                .joined(separator: "\n"), now: 0)
        let b = ICS.busyIntervals(c, from: ms("2026-11-20T00:00:00Z"), to: ms("2026-11-30T00:00:00Z"), localTZ: "Asia/Kolkata")
        #expect(b.map { iso($0.start) } == ["2026-11-23T03:30:00Z", "2026-11-23T18:30:00Z"])
        #expect(Civil.zonedToUTC(CivilDateTime(y: 2026, m: 7, d: 1, h: 9), "Europe/London") == ms("2026-07-01T08:00:00Z"))
        #expect(Civil.zonedToUTC(CivilDateTime(y: 2026, m: 12, d: 1, h: 9), "Europe/London") == ms("2026-12-01T09:00:00Z"))
    }

    @Test func toleratesJunk() {
        let c = ICS.parse(
            "hello\nBEGIN:VEVENT\nDTSTART:2026-11-23\nEND:VEVENT\nBEGIN:VEVENT\nDTSTART:20261123T100000Z\nDURATION:-PT1H\nEND:VEVENT\nBEGIN:VEVENT\nDTSTART:20261123T100000Z\nDTEND:20261123T110000Z\nRRULE:FREQ=SECONDLY\nEND:VEVENT",
            now: 0)
        #expect(c.events.count == 1)
        #expect(c.skipped == 2)
        #expect(ICS.parseDuration("P1W") == 7 * 86_400_000)
        #expect(ICS.parseDuration("PT1H30M") == 90 * 60_000)
    }

    @Test func civilDatesRoundTrip() {
        for n in stride(from: -800_000, to: 800_000, by: 997) { #expect(Civil.dayNumber(Civil.fromDayNumber(n)) == n) }
        #expect(Civil.dayNumber(CivilDate(y: 1970, m: 1, d: 1)) == 0)
        #expect(Civil.weekday(CivilDate(y: 2026, m: 11, d: 23)) == 1)
        #expect(Civil.parseISODate("2026-02-30") == nil)
        #expect(Civil.parseISODate("2028-02-29") == CivilDate(y: 2028, m: 2, d: 29))
    }
}

@Suite struct FreeSlotTests {
    @Test func findsRealFreeTimesOnePerDayFirst() {
        let q = SlotQuery(startDate: CivilDate(y: 2026, m: 11, d: 23), endDate: CivilDate(y: 2026, m: 11, d: 29), minMinutes: 60, maxResults: 3)
        let slots = CalendarTool.freeSlots(.imported(T.calendar), q, now: ms("2026-11-18T10:00:00Z"), timeZone: "UTC")
        #expect(slots.map(\.label) == ["Tue 24 Nov, 9:30–10:30 am", "Wed 25 Nov, 9:00–10:00 am", "Fri 27 Nov, 9:30–10:30 am"])
        let busy = ICS.busyIntervals(T.calendar, from: ms("2026-11-23T00:00:00Z"), to: ms("2026-11-30T00:00:00Z"), localTZ: "UTC")
        for s in slots { for b in busy { #expect(s.end <= b.start || s.start >= b.end) } }
    }

    @Test func secondSlotsFillInAndPastTimesAndWeekendsAreSkipped() {
        let now = ms("2026-11-24T11:10:00Z")
        let q = SlotQuery(startDate: CivilDate(y: 2026, m: 11, d: 24), endDate: CivilDate(y: 2026, m: 11, d: 25), minMinutes: 30, maxResults: 4)
        let slots = CalendarTool.freeSlots(.imported(T.calendar), q, now: now, timeZone: "UTC")
        #expect(slots.map(\.label) == ["Tue 24 Nov, 12:30–1:00 pm", "Wed 25 Nov, 9:00–9:30 am", "Wed 25 Nov, 1:00–1:30 pm"])
        #expect(slots.allSatisfy { $0.start >= now + 3_600_000 })
        let weekend = SlotQuery(startDate: CivilDate(y: 2026, m: 11, d: 28), endDate: CivilDate(y: 2026, m: 11, d: 29), minMinutes: 30, maxResults: 3)
        #expect(CalendarTool.freeSlots(nil, weekend, now: now, timeZone: "UTC").isEmpty)
    }

    @Test func liveBusyTimesGiveTheSameSlotsAsTheImportedFile() {
        // EventKit path: the app hands over busy ranges only; the result must match the .ics path.
        let live = BusyCalendar.live { from, to in ICS.busyIntervals(T.calendar, from: from, to: to, localTZ: "UTC") }
        let q = SlotQuery(startDate: CivilDate(y: 2026, m: 11, d: 23), endDate: CivilDate(y: 2026, m: 11, d: 29), minMinutes: 60, maxResults: 3)
        let now = ms("2026-11-18T10:00:00Z")
        #expect(CalendarTool.freeSlots(live, q, now: now, timeZone: "UTC") == CalendarTool.freeSlots(.imported(T.calendar), q, now: now, timeZone: "UTC"))
    }

    @Test func labelsAreLocalTime() {
        #expect(Civil.slotLabel(start: ms("2026-11-24T11:30:00Z"), end: ms("2026-11-24T12:30:00Z"), "UTC") == "Tue 24 Nov, 11:30 am–12:30 pm")
        #expect(Civil.slotLabel(start: ms("2026-11-24T15:00:00Z"), end: ms("2026-11-24T16:00:00Z"), "America/New_York") == "Tue 24 Nov, 10:00–11:00 am")
    }
}

@Suite struct PrivateToolTests {
    @Test func todayContextHasNoTimeZoneOrLocation() throws {
        let out = DateContextTool().run([:], T.ctx(timeZone: "America/Chicago"))
        #expect(out["today"] == .string("2026-11-18"))
        #expect(out["weekday"] == .string("Wednesday"))
        #expect(out["next_week"] == .string("Mon 2026-11-23 to Sun 2026-11-29"))
        for word in ["Chicago", "America", "UTC", "GMT"] { #expect(!out.json.contains(word)) }
        _ = try T.gate.sealToolResult(out.json, entities: T.entities)
    }

    @Test func findFreeSlotsReturnsOnlyTimeRanges() throws {
        var args = T.slotArgs
        args["max_results"] = 2
        let out = CalendarTool().run(args, T.ctx())
        #expect(
            out.json
                == #"{"slots":["Tue 24 Nov, 9:30–10:30 am","Wed 25 Nov, 9:00–10:00 am"],"duration_minutes":60,"note":"Times are in the user's local time."}"#)
        _ = try T.gate.sealToolResult(out.json, entities: T.entities)
        #expect(CalendarTool().run(["start_date": "next week", "end_date": "2026-11-27", "min_minutes": 60], T.ctx())["error"] == .string("invalid_dates"))
        #expect(CalendarTool().run(T.slotArgs, T.ctx(calendar: nil))["error"] == .string("no_calendar"))
        #expect(CalendarTool().describe(T.slotArgs, T.ctx()) == .freeTime(range: .nextWeek, minutes: 60, maxResults: 3))
        // Untrusted arguments are clamped: never before today, at most 31 days, 15–240 minutes, 1–5 results.
        let wild = CalendarTool.query(from: ["start_date": "2020-01-01", "end_date": "2030-01-01", "min_minutes": 100_000, "max_results": "99"], T.ctx())
        #expect(wild == SlotQuery(startDate: CivilDate(y: 2026, m: 11, d: 18), endDate: CivilDate(y: 2026, m: 12, d: 18), minMinutes: 240, maxResults: 5))
    }

    @Test func getEntityRoleSharesTheRoleNeverTheName() throws {
        let out = EntityRoleTool().run(["placeholder": "[[PERSON_1]]"], T.ctx())
        #expect(out.json == #"{"placeholder":"[[PERSON_1]]","kind":"person","role":"the user's landlord"}"#)
        #expect(!out.json.contains("Raj"))
        _ = try T.gate.sealToolResult(out.json, entities: T.entities)
        #expect(EntityRoleTool().run(["placeholder": "PERSON_9"], T.ctx()).json == #"{"error":"unknown_placeholder"}"#)
        #expect(EntityRoleTool().describe(["placeholder": "PERSON_1"], T.ctx()) == .role(.entity(.person, number: "1"), role: "the user's landlord"))
    }

    @Test func aRoleOutsideTheSharedVocabularyIsNeverShared() {
        // FX-07: free text from the model or the Vault can't leave through the role tool.
        #expect(EntityRoleTool.vettedRole("oncologist at Tata Memorial Mumbai") == nil)
        #expect(EntityRoleTool.vettedRole("my landlord") == "the user's landlord")
        #expect(EntityRoleTool.vettedRole(nil) == nil)
        var e = T.entities
        e.upsert(
            Entity(
                id: T.person1, category: .person, canonical: "Raj Patel", surfaceForms: ["Raj Patel"], roleHint: "landlord who lives at 14 Elm St",
                sources: [.llm], confidence: .high))
        let out = EntityRoleTool().run(["placeholder": "[[PERSON_1]]"], ToolContext(now: 0, timeZone: "UTC", entities: e, calendar: nil))
        #expect(out["role"] == .string("no further context available"))
    }
}

@Suite struct ToolLoopTests {
    @Test func parallelCallsOpenBothConsentCardsAndRealSlotsReachTheDraft() async throws {
        let engine = T.meetingEngine()
        let broker = TestBroker(.allow, waitFor: 2)
        let res = try await ToolLoop.run(engine: engine, setup: T.setup(broker: broker), sealed: T.sealed(), task: T.task)
        #expect(await broker.maxOpen == 2)
        #expect(res.result.text.contains("Tue 24 Nov, 9:30–10:30 am or Wed 25 Nov, 9:00–10:00 am"))
        #expect(res.rounds == 1)
        #expect(res.activity.map(\.status) == [.allowed, .allowed])
        #expect(res.activity.map(\.tool) == ["today_context", "find_free_slots"])
        #expect(res.activity[1].shared == T.values(engine.replies)[1])
    }

    @Test func decliningReturnsUserDeclinedAndTheToolIsNotAskedAgain() async throws {
        let call = ToolCall(id: nil, name: "find_free_slots", argumentsJSON: T.slotArgsJSON)
        let engine = MockToolEngine(rounds: [[call], [call]]) { T.meeting($0) }
        let broker = TestBroker(.deny)
        let res = try await ToolLoop.run(engine: engine, setup: T.setup(broker: broker), sealed: T.sealed(), task: T.task)
        #expect(await broker.requests.count == 1)
        #expect(T.values(engine.replies) == [ToolPayload.declined.json, ToolPayload.declined.json])
        #expect(ToolPayload.declined.json == #"{"error":"user_declined"}"#)
        #expect(res.result.text.contains("could we find a time next week"))
        #expect(res.activity.map(\.status) == [.declined, .declined])
    }

    @Test func afterMaxRoundsTheModelIsToldToAnswer() async throws {
        let call = ToolCall(id: nil, name: "today_context", argumentsJSON: "{}")
        let engine = MockToolEngine(rounds: Array(repeating: [call], count: 10)) { _ in "Here is a draft for [[PERSON_1]]." }
        let broker = TestBroker(.allow)
        let res = try await ToolLoop.run(engine: engine, setup: T.setup(broker: broker, maxRounds: 2), sealed: T.sealed(), task: T.task)
        #expect(res.rounds == 2)
        #expect(await broker.requests.count == 2)
        #expect(engine.replies.count == 3)
        #expect(T.values(engine.replies).last == ToolPayload.limit.json)
        #expect(res.activity.last?.status == .limit)

        let silent = MockToolEngine(rounds: [[call]]) { _ in " " }
        await #expect(throws: EngineError.other(code: "tool-loop-no-answer")) {
            _ = try await ToolLoop.run(engine: silent, setup: T.setup(broker: broker, maxRounds: 1), sealed: T.sealed(), task: T.task)
        }
    }

    @Test func aToolResultHoldingAPrivateDetailNeverReachesTheEngine() async throws {
        // INV-5: the gate blocks a result with a Vault name, a phone number or a look-alike email.
        let engine = MockToolEngine(rounds: [
            [
                ToolCall(id: nil, name: "find_free_slots", argumentsJSON: T.slotArgsJSON),
                ToolCall(id: nil, name: "get_entity_role", argumentsJSON: #"{"placeholder":"[[PERSON_1]]"}"#),
            ]
        ]) { _ in "Hi [[PERSON_1]], when suits you?" }
        let res = try await ToolLoop.run(
            engine: engine, setup: T.setup(tools: [LeakyCalendar(), SneakyRole()], broker: TestBroker(.allow)), sealed: T.sealed(), task: T.task)
        let sent = (engine.received.map(\.sealed.value) + T.values(engine.replies)).joined(separator: "\n")
        for leak in ["Raj", "312-555", "example.com", "Stand-up"] { #expect(!sent.contains(leak)) }
        #expect(T.values(engine.replies) == [ToolPayload.withheld.json, ToolPayload.withheld.json])
        #expect(res.activity.map(\.status) == [.withheld, .withheld])
        // Every function response is a gate-made SealedText.
        for r in engine.replies {
            guard case .result(let s) = r else {
                Issue.record("expected a sealed reply")
                continue
            }
            #expect(s.gateReport.checksPassed.count == 7)
        }
    }

    @Test func unknownToolsAndBadArgumentsReturnErrors() async throws {
        let engine = MockToolEngine(rounds: [
            [ToolCall(id: nil, name: "send_email", argumentsJSON: "{}"), ToolCall(id: nil, name: "find_free_slots", argumentsJSON: "not json")]
        ]) { _ in "Done for [[PERSON_1]]." }
        let res = try await ToolLoop.run(engine: engine, setup: T.setup(broker: TestBroker(.allow)), sealed: T.sealed(), task: T.task)
        let values = T.values(engine.replies)
        #expect(values[0] == #"{"error":"unknown_tool"}"#)
        #expect(values[1].contains("invalid_dates"))
        #expect(res.activity.map(\.status) == [.invalid, .allowed])
    }

    @Test func alwaysAllowSkipsTheCardForThatToolOnly() async throws {
        let broker = TestBroker(.allow)
        _ = try await ToolLoop.run(
            engine: T.meetingEngine(), setup: T.setup(broker: broker, alwaysAllow: [.todayContext]), sealed: T.sealed(), task: T.task)
        #expect(await broker.requests.map(\.tool) == [.findFreeSlots])
    }
}

@Suite struct AnswerWithToolsTests {
    func run(_ task: TaskKind, _ preference: AnswerPreference, _ answer: ConsentDecision) async throws -> (
        events: [AnswerEvent], outcome: AnswerOutcome, engine: MockToolEngine
    ) {
        let engine = T.meetingEngine()
        let service = AnswerService(engines: MockEngines(tools: engine), prompts: T.prompts, ledger: ReceiptLedger())
        var events: [AnswerEvent] = []
        var outcome: AnswerOutcome?
        let stream = service.answer(
            T.sealed(), task: task, restore: RestoreContext(entities: T.entities, userFirstName: "Maya"), preference: preference, threadId: "t1",
            tools: T.setup(broker: TestBroker(answer, waitFor: answer == .allow ? 2 : 1)))
        for try await event in stream {
            events.append(event)
            if case .finished(let o) = event { outcome = o }
        }
        return (events, try #require(outcome), engine)
    }

    @Test func proposeAMeetingTimeUsesTheCloudOnlyToolLoop() async throws {
        let r = try await run(.reply(tone: TaskKind.meetingTone), .auto, .allow)
        #expect(r.outcome.route == .cloudOnly)
        #expect(r.outcome.restored.text.contains("Hi Raj Patel, could we meet Tue 24 Nov, 9:30–10:30 am or Wed 25 Nov, 9:00–10:00 am?"))
        #expect(r.outcome.restored.text.contains("Maya"))
        #expect(r.outcome.tools.map(\.status) == [.allowed, .allowed])
        #expect(r.outcome.receipt != nil)
        #expect(r.events.contains { if case .tools = $0 { true } else { false } })
        #expect(r.engine.received.first?.sealed.value.contains("Raj") == false)
    }

    @Test func decliningStillYieldsASensibleDraft() async throws {
        let r = try await run(.reply(tone: TaskKind.meetingTone), .auto, .deny)
        #expect(r.outcome.restored.text.contains("Hi Raj Patel, could we find a time next week"))
        #expect(r.outcome.tools.map(\.status) == [.declined, .declined])
    }

    @Test func phoneOnlyNeverUsesTheCloudToolEngine() async throws {
        let r = try await run(.reply(tone: TaskKind.meetingTone), .phoneOnly, .allow)
        #expect(r.outcome.route == .phoneOnly)
        #expect(r.engine.received.isEmpty)
        #expect(r.outcome.tools.isEmpty)
    }

    @Test func tasksThatDoNotDraftARepliesNeverUseTools() async throws {
        let r = try await run(.help, .auto, .allow)
        #expect(r.engine.received.isEmpty)
    }
}
