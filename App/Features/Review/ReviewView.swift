import AirlockCore
import AirlockDetect
import AirlockSeal
import SwiftUI

/// The border: exactly what will leave, with every detail under the user's control.
struct ReviewView: View {
    let session: AirlockSession
    @State private var showRaw = false
    @State private var sending = false
    @State private var showDetails = false
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    #if os(iOS)
        @Environment(\.horizontalSizeClass) private var sizeClass
    #endif

    var body: some View {
        Group {
            if let review = session.review {
                if let result = review.result {
                    content(review, result)
                } else {
                    SealingView(review: review, demo: session.services.mode.isDemo)
                }
            } else {
                ScreenScroll { EmptyState(glyph: .shield, title: String(localized: "Nothing to review.")) }
            }
        }
        .overlay {
            if sending { SealDoorOverlay().transition(.opacity) }
        }
        .navigationTitle(Text("Review"))
        #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            // The pinned action bar takes the tab bar's place, so nothing floats over Send (UX-14).
            .toolbarVisibility(.hidden, for: .tabBar)
        #endif
        .sensoryFeedback(.error, trigger: session.blockCount)
        .onChange(of: session.sealRequest) { _, _ in
            guard session.canSealAndSend, !sending else { return }
            Task { await sealAndSend() }
        }
        .sensoryFeedback(.warning, trigger: session.pendingRisks.count) { old, new in new > old }
    }

    private var sideBySide: Bool {
        #if os(macOS)
            return true
        #else
            return sizeClass == .regular
        #endif
    }

    @ViewBuilder
    private func content(_ review: ReviewState, _ result: SealResult) -> some View {
        let entities = result.draft.entities.sorted.filter { e in result.merge.mentions.contains { $0.entityID == e.id } }
        let sealed = entities.filter { $0.action != .keep }
        let replaced = sealed.filter { if case .generalise = $0.action { false } else { true } }.count
        let keptCount = entities.count - sealed.count
        let generalised = result.draft.replacements.filter { $0.kind == .generalised || $0.kind == .bucketed || $0.kind == .redteam }.count
        let risks = session.pendingRisks
        let applied = session.appliedRisks
        ScreenScroll {
            ScreenHeader(
                title: String(localized: "Check before sending"),
                subtitle: String(localized: "This is exactly what will leave your device. Tap a protected detail to send it as written instead."))
            if session.modelPending { ModelReadingCard(progress: review.progress, startedAt: review.startedAt) }
            if !sideBySide {
                Segmented(
                    options: [
                        .init(value: false, title: String(localized: "Leaves your device"), glyph: .shield),
                        .init(value: true, title: String(localized: "You wrote"), glyph: .eye),
                    ], selection: $showRaw, accessibilityTitle: String(localized: "Show"))
            }
            ForEach(Array(result.reasons.enumerated()), id: \.offset) { _, reason in
                if let text = reasonText(reason, pending: risks.count) {
                    Banner(tone: reason.isSevere ? .risk : .warn, title: text)
                }
            }
            if let blocked = review.blocked {
                Banner(
                    tone: .risk, title: String(localized: "Airlock stopped this before it left"),
                    message: String(
                        localized:
                            "The final check found \(Self.list(Set(blocked.map(\.check)).sorted { $0.rawValue < $1.rawValue }.map(\.blockedWords))) still in the text. Protect it above, or edit your message."
                    ))
            }
            if sideBySide {
                HStack(alignment: .top, spacing: 16) {
                    sealedCard(result, replaced: replaced, generalised: generalised, kept: keptCount)
                    rawCard(result)
                }
            } else if showRaw {
                rawCard(result)
            } else {
                sealedCard(result, replaced: replaced, generalised: generalised, kept: keptCount)
            }
            if session.redTeamPending && !session.modelPending {
                HStack(spacing: 12) {
                    ProgressView()
                    VStack(alignment: .leading, spacing: 2) {
                        Text("Checking what someone could still guess…").font(.subheadline.weight(.semibold)).foregroundStyle(Palette.text)
                        Text("Still on your device. You can review and change details meanwhile; sending unlocks when the check is done.")
                            .font(.footnote).foregroundStyle(Palette.text2)
                    }
                }
                .card()
                .accessibilityElement(children: .combine)
                .accessibilityAddTraits(.updatesFrequently)
            }
            if !applied.isEmpty {
                AppliedChanges(risks: applied, entities: result.draft.entities) { r in Task { await session.undoRisk(r) } }
            }
            if !risks.isEmpty {
                Text("What someone could still guess").font(.title3.weight(.semibold)).foregroundStyle(Palette.text).accessibilityAddTraits(.isHeader)
                ForEach(Array(risks.enumerated()), id: \.element.id) { i, r in
                    RiskCard(risk: r, entities: result.draft.entities, index: i) {
                        Task { await session.acceptRisk(r) }
                    } keep: {
                        session.dismissRisk(r)
                    }
                }
            }
            ProtectBar { phrase, category in await session.protect(phrase, as: category) }
                .disabled(session.modelPending)
                .opacity(session.modelPending ? 0.5 : 1)
            if !entities.isEmpty { detailsCard(entities) }
            Text("Gemini sees only the sealed version. Real names come back on your device.").font(.footnote).foregroundStyle(Palette.text2)
        }
        .safeAreaInset(edge: .bottom, spacing: 0) { actionBar(review) }
    }

    /// The details list, collapsed behind "N details found · Show and change".
    private func detailsCard(_ entities: [Entity]) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Button {
                withAnimation(Motion.animation(Motion.easeOut(Motion.med), reduce: reduceMotion)) { showDetails.toggle() }
            } label: {
                HStack(alignment: .firstTextBaseline, spacing: 12) {
                    Text(entities.count == 1 ? String(localized: "1 detail found") : String(localized: "\(entities.count) details found"))
                        .font(.headline).foregroundStyle(Palette.text)
                    Spacer(minLength: 8)
                    Text(showDetails ? "Hide" : "Show and change").font(.footnote).foregroundStyle(Palette.text2)
                    Icon(.chevron, size: 14).foregroundStyle(Palette.text2).rotationEffect(.degrees(showDetails ? 90 : 0))
                }
                .frame(minHeight: 44)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityAddTraits(.isHeader)
            .accessibilityValue(Text(showDetails ? "Expanded" : "Collapsed"))
            .accessibilityHint(Text("Shows every detail with a switch to protect it or send it as written"))
            if showDetails {
                ForEach(entities) { e in
                    EntityRow(entity: e, disabled: session.modelPending) { Task { await session.toggleEntity(e.id) } }
                }
            }
        }
        .card()
        .enter(2)
    }

    /// Task chips and Send / Copy / Cancel, pinned to the bottom of the screen.
    private func actionBar(_ review: ReviewState) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            if session.isRulesOnly {
                Toggle(isOn: Binding(get: { review.acknowledged }, set: { session.setAcknowledged($0) })) {
                    Text("I've read this and it's safe to send. The on-device model wasn't available, so names may not be hidden.")
                }
                .toggleStyle(AcknowledgeStyle())
            }
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    ForEach(TaskOption.allCases, id: \.self) { t in
                        PillButton(title: t.title, selected: review.task == t) { session.setReviewTask(t) }
                    }
                }
                .padding(.horizontal, Metrics.gutter)
            }
            .padding(.horizontal, -Metrics.gutter)
            .accessibilityElement(children: .contain)
            .accessibilityLabel(Text("What do you want?"))
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 10) {
                    sendButton
                    copyButton
                    cancelButton
                }
                VStack(alignment: .leading, spacing: 8) {
                    sendButton
                    HStack(spacing: 10) {
                        copyButton
                        cancelButton
                    }
                }
            }
        }
        .frame(maxWidth: Metrics.readableWidth, alignment: .leading)
        .padding(.horizontal, Metrics.gutter)
        .padding(.vertical, 12)
        .frame(maxWidth: .infinity)
        .background(.bar)
        .overlay(alignment: .top) { Divider().overlay(Palette.stroke) }
        .accessibilityElement(children: .contain)
        .accessibilityLabel(Text("Send"))
    }

    private var locked: Bool { sending || session.redTeamPending || session.modelPending || session.needsAcknowledgement }

    private var sendButton: some View {
        Button {
            Task { await sealAndSend() }
        } label: {
            if session.modelPending {
                IconLabel(title: "Still reading…", glyph: .shield)
            } else if session.redTeamPending {
                IconLabel(title: "Finishing the check…", glyph: .shield)
            } else {
                IconLabel(title: "Seal & send", glyph: .shield)
            }
        }
        .buttonStyle(.primary)
        .disabled(locked)
        .touchKeyboardShortcut(.return, modifiers: .command)
        .accessibilityHint(
            Text(
                session.modelPending
                    ? "Sending unlocks when the on-device model has finished reading"
                    : session.needsAcknowledgement
                        ? "Tick the box above first to confirm you have read the text"
                        : "Runs the final check and sends only the sealed version"))
    }

    @ViewBuilder private var copyButton: some View {
        if session.review?.threadID == nil {
            Button {
                Task { await session.copySealedVersion() }
            } label: {
                IconLabel(title: "Copy sealed version", glyph: .copy)
            }
            .buttonStyle(.secondary)
            .disabled(locked)
            .touchKeyboardShortcut("c", modifiers: [.command, .shift])
            .accessibilityHint(Text("Copies the sealed text to use with any other AI or person. Airlock sends nothing."))
        }
    }

    private var cancelButton: some View {
        Button("Cancel") { session.cancelReview() }.buttonStyle(.ghost)
    }

    private func sealAndSend() async {
        // The gate decides; the door only closes if it passed.
        guard session.gateCheck().isEmpty else {
            await session.send()
            return
        }
        withAnimation(.easeOut(duration: 0.12)) { sending = true }
        try? await Task.sleep(for: .milliseconds(reduceMotion ? 250 : 950))
        await session.send()
        sending = false
    }

    private func sealedCard(_ result: SealResult, replaced: Int, generalised: Int, kept: Int) -> some View {
        VStack(alignment: .leading, spacing: 14) {
            if sideBySide { CardLabel(glyph: .shield, title: String(localized: "Leaves your device")) }
            InlineText(
                pieces: Pieces.draft(result.draft, tappable: !result.modelPending), onChip: { id in Task { await session.toggleEntity(id) } },
                popChips: true)
            FlowLayout(spacing: 14, lineSpacing: 6) {
                CountLabel(value: replaced, label: String(localized: "replaced"))
                CountLabel(value: generalised, label: String(localized: "made less specific"))
                CountLabel(value: kept, label: String(localized: "sent as written"))
                HStack(spacing: 4) {
                    Icon(.device, size: 14)
                    if result.modelPending {
                        Text("Rules checked on this device")
                    } else {
                        Text("Sealed on this device in \(seconds(result.sealDuration)) s")
                    }
                }
                .font(.footnote).foregroundStyle(Palette.text2)
            }
            if !result.modelPending { TimingDetails(timings: result.timings) }
        }
        .card()
        .enter()
        .sensoryFeedback(.selection, trigger: replaced + generalised)
    }

    private func rawCard(_ result: SealResult) -> some View {
        VStack(alignment: .leading, spacing: 14) {
            if sideBySide { CardLabel(glyph: .eye, title: String(localized: "You wrote · stays here")) }
            Text(verbatim: result.normalised.text).font(.body).foregroundStyle(Palette.text).lineSpacing(5).textSelection(.enabled)
        }
        .card()
        .enter()
    }

    private func seconds(_ d: Duration) -> String {
        (Double(d.components.seconds) + Double(d.components.attoseconds) / 1e18).formatted(.number.precision(.fractionLength(1)))
    }

    static func list(_ items: [String]) -> String { items.formatted(.list(type: .and)) }

    private func reasonText(_ r: ReviewReason, pending: Int) -> String? {
        switch r {
        case .phoneUnavailable: String(localized: "Apple's on-device model isn't available, so Airlock used strict rules. Please check everything.")
        case .llmFailed: String(localized: "The on-device model couldn't read part of this. Rules were used there. Please check it.")
        case .refused: String(localized: "The on-device model declined to read part of this. Rules were used there. Please check it.")
        case .modelUnclear: String(localized: "The on-device model mentioned something we couldn't find in your text. Please read it through.")
        case .lowConfidence: String(localized: "Some details might be private (amber dot). Decide whether to protect them.")
        case .ambiguous: String(localized: "Some words could be a name or an ordinary word. Please check.")
        case .secretsFound: String(localized: "This contains a code or password. It has been removed. Never share these.")
        case .risks:
            pending == 0
                ? nil
                : pending == 1
                    ? String(localized: "One thing in this message could still point to you. See the suggestions below.")
                    : String(localized: "\(pending) things in this message could still point to you. See the suggestions below.")
        case .redTeamUnavailable: String(localized: "Airlock couldn't check what someone could still guess. Read the sealed text carefully.")
        }
    }
}

extension ReviewReason {
    var isSevere: Bool {
        switch self {
        case .secretsFound, .phoneUnavailable: true
        default: false
        }
    }
}

private struct CardLabel: View {
    let glyph: Glyph
    let title: String

    var body: some View {
        HStack(spacing: 6) {
            Icon(glyph, size: 14)
            Text(title)
        }
        .font(.footnote.weight(.semibold)).foregroundStyle(Palette.text2)
    }
}

private struct CountLabel: View {
    let value: Int
    let label: String

    var body: some View {
        HStack(spacing: 4) {
            Text(verbatim: "\(value)").bold().foregroundStyle(Palette.text).contentTransition(.numericText(value: Double(value)))
            Text(label).foregroundStyle(Palette.text2)
        }
        .font(.subheadline)
        .animation(.snappy, value: value)
        .accessibilityElement(children: .combine)
    }
}

/// One detail with its switch: protected ↔ sent as written.
struct EntityRow: View {
    let entity: Entity
    /// True while the on-device model is still reading: the rules-only draft can't be edited yet.
    var disabled = false
    let toggle: () -> Void

    var body: some View {
        let isProtected = entity.action != .keep
        let locked = entity.category == .secret || disabled
        HStack(spacing: 10) {
            ChipView(label: "", style: Pieces.style(entity), iconOnly: true)
            VStack(alignment: .leading, spacing: 2) {
                Text(verbatim: entity.canonical).font(.body.weight(.semibold)).foregroundStyle(Palette.text)
                Text(verbatim: detail).font(.footnote).foregroundStyle(Palette.text2)
            }
            Spacer(minLength: 8)
            Toggle(isOn: Binding(get: { isProtected }, set: { _ in toggle() })) {
                Text("Protect \(Pieces.chipLabel(entity))")
            }
            .labelsHidden()
            .tint(Palette.seal)
            .disabled(locked)
            .accessibilityLabel(Text("Protect \(Pieces.chipLabel(entity))"))
            .accessibilityValue(Text(isProtected ? "Protected" : "Sent as written"))
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 10)
        .overlay(RoundedRectangle(cornerRadius: Metrics.controlRadius).strokeBorder(Palette.stroke))
    }

    private var detail: String {
        var parts = [Pieces.chipLabel(entity)]
        switch entity.action {
        case .keep: parts.append(String(localized: "sent as written"))
        case .generalise: parts.append(String(localized: "sent as “\(entity.generalisedText ?? String(localized: "a general description"))”"))
        case .block: parts.append(String(localized: "removed"))
        case .placeholder: parts.append(String(localized: "replaced"))
        }
        if entity.vaultEntryID != nil { parts.append(String(localized: "from your Vault")) }
        if entity.confidence < .high { parts.append(String(localized: "possibly private")) }
        return parts.joined(separator: " · ")
    }
}

/// "I've read this and it's safe to send": a tick box with its sentence, as one accessible switch.
private struct AcknowledgeStyle: ToggleStyle {
    func makeBody(configuration: Configuration) -> some View {
        Button {
            configuration.isOn.toggle()
        } label: {
            HStack(alignment: .top, spacing: 10) {
                ZStack {
                    RoundedRectangle(cornerRadius: 6).fill(configuration.isOn ? Palette.seal : Palette.raised)
                    RoundedRectangle(cornerRadius: 6).strokeBorder(configuration.isOn ? Palette.seal : Palette.text2, lineWidth: 1.5)
                    if configuration.isOn { Icon(.check, size: 14).foregroundStyle(Palette.onSeal) }
                }
                .frame(width: 22, height: 22)
                configuration.label.font(.subheadline).foregroundStyle(Palette.text).multilineTextAlignment(.leading)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 10)
            .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
            .background(Palette.riskTint, in: RoundedRectangle(cornerRadius: Metrics.controlRadius, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: Metrics.controlRadius, style: .continuous).strokeBorder(Palette.risk))
            .contentShape(RoundedRectangle(cornerRadius: Metrics.controlRadius))
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(.isToggle)
        .accessibilityValue(Text(configuration.isOn ? "Ticked" : "Not ticked"))
    }
}

/// "Airlock made N changes to hide more": each rewrite applied by default, with the old wording and Undo (FX-07).
struct AppliedChanges: View {
    let risks: [Risk]
    let entities: EntityMap
    let undo: (Risk) -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(risks.count == 1 ? String(localized: "Airlock made one change to hide more") : String(localized: "Airlock made \(risks.count) changes to hide more"))
                .font(.headline).foregroundStyle(Palette.text).accessibilityAddTraits(.isHeader)
            Text("Each of these could have pointed to you. Undo any you'd rather send as written.")
                .font(.footnote).foregroundStyle(Palette.text2).fixedSize(horizontal: false, vertical: true)
            ForEach(risks) { r in
                Divider().overlay(Palette.stroke)
                HStack(alignment: .center, spacing: 12) {
                    VStack(alignment: .leading, spacing: 4) {
                        InlineText(pieces: Pieces.withChips(r.evidence, entities: entities), font: .subheadline)
                            .strikethrough()
                            .opacity(0.7)
                            .accessibilityLabel(Text("Was: \(Pieces.plainWithLabels(r.evidence, entities: entities))"))
                        InlineText(pieces: Pieces.withChips(r.suggestion ?? "", entities: entities), font: .body.weight(.semibold))
                            .accessibilityLabel(Text("Changed to: \(Pieces.plainWithLabels(r.suggestion ?? "", entities: entities))"))
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    Button("Undo") { undo(r) }
                        .buttonStyle(AirlockButtonStyle(kind: .secondary, compact: true))
                        .accessibilityLabel(Text("Undo this change"))
                        .accessibilityHint(Text("Puts your original wording back"))
                }
            }
        }
        .card()
        .enter(1)
    }
}

/// "Protect something Airlock missed": type a word or phrase and say what it is; every place it appears is
/// replaced. No model call (web `ProtectBar`).
struct ProtectBar: View {
    /// Returns false when the phrase isn't in the text.
    let protect: (String, PrivacyCategory) async -> Bool
    @State private var phrase = ""
    @State private var note: String?

    private static let kinds: [(PrivacyCategory, String)] = [
        (.person, String(localized: "Person")), (.org, String(localized: "Organisation")), (.location, String(localized: "Place")),
        (.contact, String(localized: "Contact")), (.id, String(localized: "Number / ID")),
    ]

    private var trimmed: String { phrase.trimmingCharacters(in: .whitespacesAndNewlines) }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            VStack(alignment: .leading, spacing: 4) {
                Text("Protect something Airlock missed").font(.headline).foregroundStyle(Palette.text).accessibilityAddTraits(.isHeader)
                Text("Type a word or phrase from your message. Every place it appears is replaced before sending, and the real words come back in the answer.")
                    .font(.footnote).foregroundStyle(Palette.text2).fixedSize(horizontal: false, vertical: true)
            }
            TextField(String(localized: "e.g. Mercy General Hospital"), text: $phrase)
                .textFieldStyle(AirlockFieldStyle())
                .autocorrectionDisabled()
                #if os(iOS)
                    .textInputAutocapitalization(.never)
                #endif
                .accessibilityLabel(Text("Word or phrase to protect"))
                .onChange(of: phrase) { _, new in
                    if new.count > 120 { phrase = String(new.prefix(120)) }
                    if !new.isEmpty { note = nil }
                }
            FlowLayout {
                ForEach(Self.kinds, id: \.0) { kind, label in
                    PillButton(title: label, selected: false) { mark(kind) }
                        .disabled(trimmed.isEmpty)
                        .opacity(trimmed.isEmpty ? 0.5 : 1)
                        .accessibilityLabel(Text("Protect it as \(label)"))
                }
            }
            .accessibilityElement(children: .contain)
            .accessibilityLabel(Text("Protect it as"))
            if let note {
                Text(verbatim: note).font(.footnote).foregroundStyle(Palette.text2)
                    .accessibilityAddTraits(.updatesFrequently)
            }
        }
        .card()
        .enter(2)
    }

    private func mark(_ kind: PrivacyCategory) {
        let asked = trimmed
        guard !asked.isEmpty else { return }
        Task {
            let ok = await protect(asked, kind)
            let message = ok ? String(localized: "Protected every “\(asked)”.") : String(localized: "“\(asked)” isn't in your text.")
            if ok { phrase = "" }
            note = message
            AccessibilityNotification.Announcement(message).post()
        }
    }
}

/// "A reader could guess …, because of …" with the on-device suggestion.
struct RiskCard: View {
    let risk: Risk
    let entities: EntityMap
    let index: Int
    let use: () -> Void
    let keep: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(alignment: .top, spacing: 10) {
                Icon(.eye, size: 16).foregroundStyle(Palette.review)
                    .frame(width: 30, height: 30).background(Palette.review.opacity(0.22), in: RoundedRectangle(cornerRadius: 10))
                VStack(alignment: .leading, spacing: 4) {
                    InlineText(pieces: [.text(String(localized: "A reader could guess: "))] + Pieces.withChips(risk.guess, entities: entities), font: .body.weight(.semibold))
                    InlineText(pieces: [.text(String(localized: "because of “"))] + Pieces.withChips(risk.evidence, entities: entities) + [.text("”")], font: .footnote)
                    if let s = risk.suggestion {
                        InlineText(pieces: [.text(String(localized: "Suggestion: “"))] + Pieces.withChips(s, entities: entities) + [.text("”")], font: .footnote)
                    }
                }
            }
            HStack(spacing: 10) {
                if risk.suggestion != nil { Button("Use suggestion", action: use).buttonStyle(.primary) }
                Button("Keep as is", action: keep).buttonStyle(.secondary)
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Palette.reviewTint, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: 16, style: .continuous).strokeBorder(Palette.review))
        .enter(index + 3)
    }
}

/// FX-02: shown above the rules-only draft while the on-device model is still reading. Local only; nothing has been sent.
struct ModelReadingCard: View {
    let progress: SealProgress?
    let startedAt: Date

    private var title: String {
        if case .detecting(let section, let of)? = progress, of > 1 {
            return String(localized: "The on-device model is still reading (part \(section) of \(of))…")
        }
        return String(localized: "The on-device model is still reading…")
    }

    var body: some View {
        HStack(alignment: .top, spacing: 12) {
            ProgressView()
            VStack(alignment: .leading, spacing: 2) {
                Text(title).font(.subheadline.weight(.semibold)).foregroundStyle(Palette.text)
                Text(
                    "This is what your Vault and the rules caught so far. More names and places may be protected when it finishes. You can read now; sending unlocks when it's done. Nothing has left this device."
                )
                .font(.footnote).foregroundStyle(Palette.text2).fixedSize(horizontal: false, vertical: true)
            }
            Spacer(minLength: 8)
            TimelineView(.periodic(from: startedAt, by: 1)) { tl in
                Text("\(Int(max(0, tl.date.timeIntervalSince(startedAt)))) s")
                    .font(.footnote).monospacedDigit().foregroundStyle(Palette.text2)
            }
            .accessibilityHidden(true)
        }
        .card()
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.updatesFrequently)
    }
}

/// The wait, made legible: the user's own text (local), a scanning beam and the steps ticking off.
struct SealingView: View {
    let review: ReviewState
    var demo = false
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private var current: Int {
        switch review.progress {
        case nil, .detecting?, .rulesReady?, .rulesDraft?: 0
        case .generalising?: 1
        case .checkingRisks?: 2
        case .done?: 3
        }
    }

    var body: some View {
        ScreenScroll {
            ScreenHeader(
                title: String(localized: "Sealing on your device"),
                subtitle: String(localized: "Nothing has left this device. You'll see exactly what will be sent before it goes."))
            VStack(alignment: .leading, spacing: 10) {
                HStack(spacing: 8) {
                    Icon(.device, size: 16)
                    Text("On this device · nothing sent yet")
                }
                .font(.subheadline.weight(.semibold)).foregroundStyle(Palette.seal)
                if let found = review.found {
                    Text(Self.highlighted(found))
                        .font(.body).foregroundStyle(Palette.text2).lineSpacing(5)
                    Text(
                        found.count == 0
                            ? String(localized: "Nothing found by the rules · the on-device model is still reading")
                            : String(localized: "\(found.count) details found so far · the on-device model is still reading")
                    )
                    .font(.footnote).foregroundStyle(Palette.seal)
                    .accessibilityAddTraits(.updatesFrequently)
                } else {
                    Text(verbatim: review.raw.count > 900 ? String(review.raw.prefix(900)) + "…" : review.raw)
                        .font(.body).foregroundStyle(Palette.text2).lineSpacing(5)
                }
            }
            .card()
            .overlay { if !reduceMotion { ScanSweep().clipShape(RoundedRectangle(cornerRadius: Metrics.radius)) } }
            .enter()
            VStack(alignment: .leading, spacing: 12) {
                StepRow(title: detectingTitle, state: state(0))
                StepRow(title: String(localized: "Making details less specific"), state: state(1))
                StepRow(title: String(localized: "Checking what someone could still guess"), state: state(2))
                TimelineView(.periodic(from: review.startedAt, by: 0.1)) { tl in
                    let s = max(0, tl.date.timeIntervalSince(review.startedAt))
                    Text(
                        demo
                            ? "\(s.formatted(.number.precision(.fractionLength(1)))) s · Demo mode: scripted on-device steps"
                            : "\(s.formatted(.number.precision(.fractionLength(1)))) s · Apple's on-device model is doing this work locally"
                    )
                    .font(.footnote).monospacedDigit().foregroundStyle(Palette.text2)
                }
                .padding(.top, 4)
            }
            .card()
            .enter(1)
            .accessibilityElement(children: .contain)
        }
    }

    private var detectingTitle: String {
        if case .detecting(let section, let of)? = review.progress, of > 1 {
            return String(localized: "Reading on your device · part \(section) of \(of)")
        }
        return String(localized: "Reading on your device")
    }

    private func state(_ i: Int) -> StepRow.State { i < current ? .done : i == current ? .active : .waiting }

    /// The user's text (first 900 UTF-16 units) with rule hits tinted in their category colour.
    static func highlighted(_ found: RulesPreview, limit: Int = 900) -> AttributedString {
        let ns = found.text as NSString
        let end = min(ns.length, limit)
        var out = AttributedString()
        var at = 0
        func piece(_ from: Int, _ to: Int) -> String { ns.substring(with: NSRange(location: from, length: to - from)) }
        for s in found.spans where s.span.start < end && s.span.start >= at {
            if s.span.start > at { out += AttributedString(piece(at, s.span.start)) }
            var mark = AttributedString(piece(s.span.start, min(s.span.end, end)))
            mark.backgroundColor = s.category.tint.opacity(0.22)
            mark.foregroundColor = Palette.text
            out += mark
            at = min(s.span.end, end)
        }
        if at < end { out += AttributedString(piece(at, end)) }
        if end < ns.length { out += AttributedString("…") }
        return out
    }
}

private struct StepRow: View {
    enum State { case waiting, active, done }
    let title: String
    let state: State
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        HStack(spacing: 10) {
            ZStack {
                Circle().strokeBorder(state == .waiting ? Palette.stroke : Palette.seal, lineWidth: 1.8)
                if state == .done {
                    Circle().fill(Palette.seal)
                    Icon(.check, size: 13).foregroundStyle(Palette.onSeal).transition(.scale.combined(with: .opacity))
                }
                if state == .active && !reduceMotion { PingRing() }
            }
            .frame(width: 22, height: 22)
            .animation(Motion.animation(Motion.pop(0.36), reduce: reduceMotion), value: state)
            Text(title)
                .font(.subheadline.weight(state == .active ? .semibold : .regular))
                .foregroundStyle(state == .waiting ? Palette.text2 : Palette.text)
        }
        .accessibilityElement(children: .combine)
        .accessibilityValue(Text(state == .done ? "Done" : state == .active ? "In progress" : "Waiting"))
    }
}

/// An expanding ring around the active step.
private struct PingRing: View {
    var body: some View {
        TimelineView(.animation) { tl in
            let p = tl.date.timeIntervalSinceReferenceDate.truncatingRemainder(dividingBy: 1.4) / 1.4
            Circle().stroke(Palette.seal.opacity(0.45 * (1 - p)), lineWidth: 4)
                .frame(width: 22 + 20 * p, height: 22 + 20 * p)
        }
        .allowsHitTesting(false)
    }
}

/// A soft beam sweeping across the card (sealing in progress).
private struct ScanSweep: View {
    var body: some View {
        GeometryReader { geo in
            TimelineView(.animation) { tl in
                let p = Motion.easeOutCubic(tl.date.timeIntervalSinceReferenceDate.truncatingRemainder(dividingBy: 1.8) / 1.8)
                let w = geo.size.width * 0.3
                LinearGradient(colors: [.clear, Palette.seal.opacity(0.22), .clear], startPoint: .leading, endPoint: .trailing)
                    .frame(width: w)
                    .offset(x: -w + (geo.size.width + w) * p)
            }
        }
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }
}

#Preview("Review") {
    NavigationStack { ReviewView(session: PreviewSession.make(scenario: .review)) }
}

#Preview("Review · dark") {
    NavigationStack { ReviewView(session: PreviewSession.make(scenario: .review)) }.preferredColorScheme(.dark)
}

#Preview("Review · model still reading") {
    NavigationStack { ReviewView(session: PreviewSession.make(scenario: .modelReading)) }
}

#Preview("Review · rules only") {
    NavigationStack { ReviewView(session: PreviewSession.make(scenario: .rulesOnly)) }
}

#Preview("Applied changes · Protect this") {
    let risk = Risk(id: 100, attribute: .location, guess: "lives near a landmark", evidence: "near the old mill", confidence: .medium, suggestion: "in the area")
    return ScreenScroll {
        AppliedChanges(risks: [risk], entities: EntityMap()) { _ in }
        ProtectBar { phrase, _ in phrase.lowercased().contains("mercy") }
    }
}

#Preview("Sealing") {
    SealingView(review: ReviewState(raw: AirlockSession.sample, task: .reply, threadID: nil, progress: .generalising, startedAt: Date()), demo: true)
}

#Preview("Sealing · rule hits") {
    let text = AirlockSession.sample
    let candidates = ((try? PatternDetector.bundled())?.detect(in: text)) ?? []
    var state = ReviewState(raw: text, task: .reply, threadID: nil, progress: .detecting(section: 1, of: 1), startedAt: Date())
    state.found = RulesPreview(text: text, candidates: candidates)
    return SealingView(review: state, demo: true)
}
