import AirlockCore
import AirlockTools
import SwiftUI
import UniformTypeIdentifiers

// Private tools UI (F-23): the consent card (Gemini asks → you decide), the per-answer log of exactly what was
// shared, and Settings → Private tools. The native twin of `web/src/ui/tools.tsx`.

enum ToolCopy {
    static func glyph(_ tool: String) -> Glyph {
        switch ToolName(rawValue: tool) {
        case .todayContext?: .date
        case .findFreeSlots?: .target
        case .getEntityRole?: .person
        case nil: .question
        }
    }

    static func name(_ tool: String) -> String {
        switch ToolName(rawValue: tool) {
        case .todayContext?: String(localized: "Today’s date")
        case .findFreeSlots?: String(localized: "Your free time")
        case .getEntityRole?: String(localized: "A placeholder’s role")
        case nil: String(localized: "A tool Airlock doesn’t have")
        }
    }

    /// What Gemini asked for.
    static func title(_ request: ToolRequest) -> String {
        switch request {
        case .today: return String(localized: "Gemini wants to know today’s date")
        case .freeTime(let range, _, _):
            switch range {
            case .thisWeek?: return String(localized: "Gemini wants to check your free time this week")
            case .nextWeek?: return String(localized: "Gemini wants to check your free time next week")
            case .on(let day)?: return String(localized: "Gemini wants to check your free time on \(day)")
            case .between(let a, let b)?: return String(localized: "Gemini wants to check your free time from \(a) to \(b)")
            case nil: return String(localized: "Gemini wants to check your free time")
            }
        case .role(let subject, _):
            switch subject {
            case .you: return String(localized: "Gemini wants more context about you")
            case .entity(let category, let number): return String(localized: "Gemini wants more context about \(category.label) \(number)")
            case .unknown: return String(localized: "Gemini wants more context about a placeholder")
            }
        case .unknownTool: return String(localized: "Gemini asked for a tool Airlock doesn’t have")
        case .overLimit: return String(localized: "Gemini asked for more than Airlock allows in one answer")
        }
    }

    /// Exactly what would be shared.
    static func shares(_ request: ToolRequest, calendar: CalendarInfo?) -> String {
        switch request {
        case .today: return String(localized: "Today’s date and weekday, so it can work out dates like “next Tuesday”. Not your location or time zone.")
        case .freeTime(_, let minutes, let maxResults):
            let source: String
            switch calendar {
            case .device?: source = String(localized: "your calendar on this device")
            case .file(_, _, let sample)?: source = sample ? String(localized: "the sample calendar") : String(localized: "the calendar you imported")
            case nil: source = String(localized: "your calendar")
            }
            if let minutes {
                return String(localized: "Up to \(maxResults) free \(minutes)-minute slots from \(source). Never event names, places or who you’re meeting.")
            }
            return String(localized: "Up to \(maxResults) free slots from \(source). Never event names, places or who you’re meeting.")
        case .role(_, let role):
            if let role { return String(localized: "Only the role you see on the chip (“\(role)”). Never the real name or detail.") }
            return String(localized: "Only the kind of detail it is. Never the real name or detail.")
        case .unknownTool, .overLimit: return String(localized: "Nothing is shared.")
        }
    }

    static func status(_ status: ToolActivity.Status) -> (text: String, tint: Color, glyph: Glyph?) {
        switch status {
        case .asking: (String(localized: "Waiting for you"), Palette.review, nil)
        case .allowed: (String(localized: "Shared"), Palette.seal, .check)
        case .declined: (String(localized: "You said no"), Palette.text2, nil)
        case .withheld: (String(localized: "Withheld: it held a private detail"), Palette.risk, .stop)
        case .invalid: (String(localized: "Not available"), Palette.text2, nil)
        case .limit: (String(localized: "Stopped: too many requests"), Palette.text2, nil)
        }
    }

    static func pretty(_ json: String) -> String {
        guard let data = json.data(using: .utf8), let obj = try? JSONSerialization.jsonObject(with: data),
            let out = try? JSONSerialization.data(withJSONObject: obj, options: [.prettyPrinted, .withoutEscapingSlashes])
        else { return json }
        return String(decoding: out, as: UTF8.self)
    }
}

/// Inline card: what Gemini asked for, exactly what would be shared, and the choice.
struct ConsentCard: View {
    let session: AirlockSession
    let consent: PendingConsent
    @AccessibilityFocusState private var focused: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(alignment: .top, spacing: 12) {
                Icon(ToolCopy.glyph(consent.tool.rawValue), size: 20).foregroundStyle(Palette.cloud)
                    .frame(width: 40, height: 40).background(Palette.cloudTint, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                VStack(alignment: .leading, spacing: 4) {
                    HStack(spacing: 5) {
                        ScaledIcon(.question, size: 14, relativeTo: .footnote)
                        Text("Gemini is asking first")
                    }
                    .font(.footnote.weight(.semibold)).foregroundStyle(Palette.cloud)
                    Text(ToolCopy.title(consent.request)).font(.headline).foregroundStyle(Palette.text).fixedSize(horizontal: false, vertical: true)
                        .accessibilityAddTraits(.isHeader)
                    Text(ToolCopy.shares(consent.request, calendar: session.calendarInfo)).font(.footnote).foregroundStyle(Palette.text2)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            .accessibilityElement(children: .combine)
            .accessibilityFocused($focused)
            FlowLayout {
                Button("Allow once") { session.answerConsent(consent.id, .allow) }.buttonStyle(.primary)
                Button("Don’t allow") { session.answerConsent(consent.id, .deny) }.buttonStyle(.secondary)
                // Offered for the date only: free times and roles are asked for every time.
                if consent.tool == .todayContext {
                    Button("Always allow") { session.answerConsent(consent.id, .allow, always: true) }.buttonStyle(.ghost)
                        .accessibilityLabel(Text("Always allow today’s date without asking"))
                }
            }
            Text("Airlock checks the result for private details before it goes back to Gemini.").font(.footnote).foregroundStyle(Palette.text2)
                .fixedSize(horizontal: false, vertical: true)
        }
        .card(padding: 16, border: Palette.cloud.opacity(0.5))
        .enter()
        .onAppear { focused = true }
    }
}

/// What Gemini asked for while answering, and the exact (gate-checked) reply each request got.
struct ToolLog: View {
    let tools: [ToolActivity]
    @State private var open: Set<String> = []

    var body: some View {
        if !tools.isEmpty {
            VStack(alignment: .leading, spacing: 6) {
                ForEach(tools) { tool in row(tool) }
            }
            .accessibilityElement(children: .contain)
            .accessibilityLabel(Text("Private tools Gemini asked for"))
        }
    }

    private func row(_ tool: ToolActivity) -> some View {
        let status = ToolCopy.status(tool.status)
        let expanded = open.contains(tool.id)
        return VStack(alignment: .leading, spacing: 6) {
            Button {
                if expanded { open.remove(tool.id) } else { open.insert(tool.id) }
            } label: {
                HStack(spacing: 8) {
                    ScaledIcon(ToolCopy.glyph(tool.tool), size: 15, relativeTo: .footnote).foregroundStyle(Palette.text2)
                    Text(ToolCopy.name(tool.tool)).font(.footnote.weight(.semibold)).foregroundStyle(Palette.text)
                    Spacer(minLength: 6)
                    HStack(spacing: 4) {
                        if let g = status.glyph { ScaledIcon(g, size: 12, relativeTo: .footnote) }
                        Text(status.text)
                    }
                    .font(.footnote).foregroundStyle(status.tint)
                    if tool.shared != nil { Icon(.chevron, size: 12).foregroundStyle(Palette.text2).rotationEffect(.degrees(expanded ? 90 : 0)) }
                }
                .frame(minHeight: 36)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .disabled(tool.shared == nil)
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(Text(verbatim: "\(ToolCopy.name(tool.tool)), \(status.text)"))
            .accessibilityHint(tool.shared == nil ? Text(verbatim: "") : Text("Shows exactly what went back to Gemini"))
            if expanded, let shared = tool.shared {
                VStack(alignment: .leading, spacing: 4) {
                    Text("Exactly what went back to Gemini:").font(.footnote).foregroundStyle(Palette.text2)
                    Text(verbatim: ToolCopy.pretty(shared)).font(.airlockMono).foregroundStyle(Palette.text).textSelection(.enabled)
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
                .padding(.bottom, 6)
            }
        }
        .padding(.horizontal, 12)
        .background(Palette.bg, in: RoundedRectangle(cornerRadius: Metrics.controlRadius, style: .continuous))
    }
}

/// Shown with "Propose a meeting time": where the free times come from, and how to add them.
struct MeetingHint: View {
    let session: AirlockSession

    var body: some View {
        HStack(alignment: .top, spacing: 10) {
            ScaledIcon(.date, size: 16).foregroundStyle(Palette.cloud).padding(.top, 2)
            VStack(alignment: .leading, spacing: 6) {
                Text(line).font(.footnote).foregroundStyle(Palette.text).fixedSize(horizontal: false, vertical: true)
                if session.calendarInfo == nil {
                    Button("Set up in Settings") { session.go(.settings) }.buttonStyle(AirlockButtonStyle(kind: .ghost, compact: true))
                }
            }
        }
        .padding(12)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Palette.cloudTint.opacity(0.6), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
        .accessibilityElement(children: .contain)
    }

    private var line: String {
        switch session.calendarInfo {
        case .device?: String(localized: "Gemini can ask for your free times. Airlock reads only when you’re busy, on this device, and asks you before sharing any slot.")
        case .file(_, _, let sample)?:
            sample
                ? String(localized: "Gemini can ask for free times from the sample calendar (fictional). Airlock asks you before sharing any slot.")
                : String(localized: "Gemini can ask for free times from the calendar you imported. Airlock asks you before sharing any slot.")
        case nil: String(localized: "Without a calendar, Gemini suggests a meeting without specific times. Add one to get real free slots.")
        }
    }
}

/// Settings → Private tools: choose where free times come from, reset "Always allow".
struct PrivateToolsCard: View {
    let session: AirlockSession
    @State private var note: (ok: Bool, text: String)?
    @State private var importing = false

    private static let icsType = UTType(filenameExtension: "ics") ?? .plainText

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Private tools").font(.headline).foregroundStyle(Palette.text).accessibilityAddTraits(.isHeader)
            Text(
                "When it helps, Gemini can ask for a few facts that stay on this device: today’s date, the role behind a placeholder, or your free time. You decide each time. Airlock checks every answer for private details before it goes back."
            )
            .font(.footnote).foregroundStyle(Palette.text2).fixedSize(horizontal: false, vertical: true)
            HStack(alignment: .top, spacing: 12) {
                Icon(.date, size: 20).foregroundStyle(Palette.cloud)
                    .frame(width: 40, height: 40).background(Palette.cloudTint, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                VStack(alignment: .leading, spacing: 2) {
                    Text(calendarTitle).font(.subheadline.weight(.semibold)).foregroundStyle(Palette.text)
                    Text(calendarLine).font(.footnote).foregroundStyle(Palette.text2).fixedSize(horizontal: false, vertical: true)
                }
            }
            .accessibilityElement(children: .combine)
            if !session.calendarToolEnabled {
                Text("The free-time tool is switched off for now.").font(.footnote).foregroundStyle(Palette.text2)
            }
            FlowLayout {
                if session.calendarInfo != .device {
                    Button("Use my calendar") {
                        Task {
                            let ok = await session.useDeviceCalendar()
                            note =
                                ok
                                ? (true, String(localized: "Airlock can now read when you’re busy. Nothing else is read."))
                                : (false, String(localized: "Airlock can’t read your calendar. You can allow it in the Settings app, or import an .ics file instead."))
                        }
                    }
                    .buttonStyle(.secondary)
                    .accessibilityHint(Text("Asks for permission to read when you are busy. Event names, places and people are never read."))
                }
                Button(session.calendarInfo == nil ? String(localized: "Import .ics file…") : String(localized: "Replace with an .ics file…")) { importing = true }
                    .buttonStyle(.secondary)
                if session.calendarInfo == nil {
                    Button("Use a sample calendar") {
                        Task {
                            await session.useSampleCalendar()
                            note = (true, String(localized: "Sample calendar loaded. It’s fictional."))
                        }
                    }
                    .buttonStyle(.ghost)
                } else {
                    Button("Remove calendar") {
                        Task {
                            await session.removeCalendar()
                            note = nil
                        }
                    }
                    .buttonStyle(.danger)
                }
            }
            if let note {
                Text(verbatim: note.text).font(.footnote).foregroundStyle(note.ok ? Palette.seal : Palette.risk).fixedSize(horizontal: false, vertical: true)
            }
            if !session.prefs.toolsAlwaysAllow.isEmpty {
                ViewThatFits(in: .horizontal) {
                    HStack { alwaysLine; Spacer(minLength: 8); askEveryTime }
                    VStack(alignment: .leading, spacing: 6) { alwaysLine; askEveryTime }
                }
            }
        }
        .card()
        .fileImporter(isPresented: $importing, allowedContentTypes: [Self.icsType, .calendarEvent]) { result in
            guard case .success(let url) = result else { return }
            Task { await read(url) }
        }
    }

    private var alwaysLine: some View {
        Text("Always allowed: \(session.prefs.toolsAlwaysAllow.map { ToolCopy.name($0.rawValue).lowercased() }.joined(separator: ", ")).")
            .font(.footnote).foregroundStyle(Palette.text2)
    }

    private var askEveryTime: some View {
        Button("Ask me every time") { session.resetAlwaysAllow() }.buttonStyle(AirlockButtonStyle(kind: .ghost, compact: true))
    }

    /// The file is read on this device (5 MB at most) and only busy blocks are kept.
    private func read(_ url: URL) async {
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        guard let data = try? Data(contentsOf: url), data.count <= 5_000_000 else {
            note = (false, String(localized: "That file is too large or can’t be read. Export a smaller calendar (5 MB at most)."))
            return
        }
        let ok = await session.importCalendar(String(decoding: data, as: UTF8.self))
        note =
            ok
            ? (true, String(localized: "Calendar imported. Only busy times were kept."))
            : (false, String(localized: "Airlock couldn’t find any events in that file. Choose an .ics calendar export."))
    }

    private var calendarTitle: String {
        switch session.calendarInfo {
        case .device?: String(localized: "Your calendar on this device")
        case .file(_, _, let sample)?: sample ? String(localized: "Sample calendar (fictional)") : String(localized: "Your imported calendar")
        case nil: String(localized: "No calendar yet")
        }
    }

    private var calendarLine: String {
        switch session.calendarInfo {
        case .device?:
            String(localized: "Airlock reads only when you’re busy, at the moment you allow a request. Event names, places and people are never read.")
        case .file(let events, let importedAt, _)?:
            String(
                localized:
                    "\(events) busy times · imported \(importedAt.formatted(date: .abbreviated, time: .omitted)) · event names, places and people were never read."
            )
        case nil:
            String(localized: "Let Gemini suggest meeting times from your calendar, or import an .ics file. It’s read on this device and never uploaded.")
        }
    }
}

#Preview("Consent card") {
    let session = PreviewSession.make(scenario: .seeded)
    return ScreenScroll {
        ConsentCard(
            session: session,
            consent: PendingConsent(id: "1", threadID: "t", tool: .findFreeSlots, request: .freeTime(range: .nextWeek, minutes: 60, maxResults: 2)))
        ConsentCard(session: session, consent: PendingConsent(id: "2", threadID: "t", tool: .todayContext, request: .today))
        ToolLog(tools: [
            ToolActivity(id: "a", tool: "today_context", status: .allowed, shared: #"{"today":"2026-11-18","weekday":"Wednesday"}"#),
            ToolActivity(id: "b", tool: "find_free_slots", status: .declined, shared: #"{"error":"user_declined"}"#),
        ])
    }
}

#Preview("Private tools settings") {
    ScreenScroll { PrivateToolsCard(session: PreviewSession.make(scenario: .seeded)) }
}
