import AirlockCore
import AirlockSeal
import AirlockTools
import Foundation

/// A tool call waiting for the user's decision (shown as a consent card in its conversation).
struct PendingConsent: Identifiable, Sendable, Hashable {
    let id: String
    let threadID: String
    let tool: ToolName
    let request: ToolRequest
}

/// What the UI shows about where free times come from (never the calendar's contents).
enum CalendarInfo: Sendable, Hashable {
    /// The user's own calendars through EventKit (busy times only, read when a tool call is allowed).
    case device
    /// An imported .ics file, or the built-in fictional one.
    case file(events: Int, importedAt: Date, sample: Bool)
}

/// An imported calendar as saved (encrypted, local only): busy blocks, nothing else.
struct StoredCalendar: Codable, Sendable {
    let data: CalendarData
    let sample: Bool
}

/// Hands a consent question to the session and waits for the card's answer.
struct SessionConsentBroker: ConsentBroker {
    let ask: @Sendable (ConsentRequest) async -> ConsentDecision
    func decide(_ request: ConsentRequest) async -> ConsentDecision { await ask(request) }
}

/// Private tools with consent (F-23) — the native port of the tools part of `web/src/app/session.ts`.
///
/// Guarantees: a tool runs only after its card is answered "Allow" (or the user chose "Always allow" for the
/// date tool); every reply goes through the egress gate inside `ToolLoop` (INV-5); the calendar is read on
/// this device and only free time ranges can leave.
extension AirlockSession {
    static var nowMs: Int { Int(Date().timeIntervalSince1970 * 1000) }
    static var localZone: String { TimeZone.current.identifier }

    var calendarToolEnabled: Bool { services.config.bool("feature_tools_calendar") }

    // MARK: Calendar

    func loadCalendar() async {
        if prefs.useDeviceCalendar, DeviceCalendar.shared.access == .granted {
            calendarInfo = .device
        } else if let stored = await services.conversations.calendar() {
            setFileCalendar(stored.data, sample: stored.sample)
        }
    }

    private func setFileCalendar(_ data: CalendarData?, sample: Bool) {
        calendarData = data
        calendarInfo = data.map { .file(events: $0.events.count, importedAt: Date(timeIntervalSince1970: Double($0.importedAt) / 1000), sample: sample) }
    }

    /// Asks for read access to the user's calendars (the system prompt), then uses them for free times.
    @discardableResult
    func useDeviceCalendar() async -> Bool {
        guard await DeviceCalendar.shared.requestAccess() else { return false }
        setPrefs { $0.useDeviceCalendar = true }
        calendarData = nil
        calendarInfo = .device
        return true
    }

    /// Reads an .ics export on this device and keeps only busy blocks (encrypted). False if it holds no events.
    @discardableResult
    func importCalendar(_ icsText: String, sample: Bool = false) async -> Bool {
        let data = ICS.parse(icsText, now: Self.nowMs)
        guard !data.events.isEmpty else { return false }
        do { try await services.conversations.saveCalendar(StoredCalendar(data: data, sample: sample)) } catch { Self.log.error("Calendar save failed") }
        setPrefs { $0.useDeviceCalendar = false }
        setFileCalendar(data, sample: sample)
        return true
    }

    /// Loads the built-in fictional calendar (for trying "Propose a meeting time").
    @discardableResult
    func useSampleCalendar() async -> Bool {
        await importCalendar(SampleCalendar.ics(now: Self.nowMs, timeZone: Self.localZone), sample: true)
    }

    func removeCalendar() async {
        do { try await services.conversations.deleteCalendar() } catch { Self.log.error("Calendar delete failed") }
        setPrefs { $0.useDeviceCalendar = false }
        calendarData = nil
        calendarInfo = nil
    }

    private var busyCalendar: BusyCalendar? {
        switch calendarInfo {
        case .device?: .live { from, to in DeviceCalendar.shared.busy(from: from, to: to) }
        case .file?: calendarData.map { .imported($0) }
        case nil: nil
        }
    }

    // MARK: Consent

    /// The consent card's buttons. "Always" also skips the card for this tool from now on.
    func answerConsent(_ id: String, _ decision: ConsentDecision, always: Bool = false) {
        guard let pending = consents.first(where: { $0.id == id }) else { return }
        if always, decision == .allow, !prefs.toolsAlwaysAllow.contains(pending.tool) {
            setPrefs { $0.toolsAlwaysAllow.append(pending.tool) }
        }
        consents.removeAll { $0.id == id }
        consentWaiters.removeValue(forKey: id)?.resume(returning: decision)
    }

    func resetAlwaysAllow() {
        setPrefs { $0.toolsAlwaysAllow = [] }
    }

    /// Answers every open card of a conversation with "Don't allow" (the answer ended, or the conversation went away).
    func dropConsents(_ threadID: String? = nil) {
        for c in consents where threadID == nil || c.threadID == threadID { answerConsent(c.id, .deny) }
    }

    private func ask(_ request: ConsentRequest, threadID: String) async -> ConsentDecision {
        let id = "\(threadID)-\(request.id)-\(UUID().uuidString.prefix(8))"
        return await withCheckedContinuation { continuation in
            consentWaiters[id] = continuation
            consents.append(PendingConsent(id: id, threadID: threadID, tool: request.tool, request: request.request))
        }
    }

    /// Tools for an answer: dates and roles always; free time only with a calendar and the flag on. Never offline.
    func toolSetup(threadID: String, entities: EntityMap) -> ToolSetup? {
        guard services.online() else { return nil }
        var tools: [any PrivateTool] = [DateContextTool(), EntityRoleTool()]
        let calendar = calendarToolEnabled ? busyCalendar : nil
        if calendar != nil { tools.append(CalendarTool()) }
        let broker = SessionConsentBroker { [weak self] request in
            await self?.ask(request, threadID: threadID) ?? .deny
        }
        return ToolSetup(
            tools: tools, context: ToolContext(now: Self.nowMs, timeZone: Self.localZone, entities: entities, calendar: calendar),
            gate: EgressGate(patterns: services.patterns, vault: vault), broker: broker, maxRounds: max(1, services.config.int("tool_max_rounds")),
            alwaysAllow: Set(prefs.toolsAlwaysAllow))
    }
}
