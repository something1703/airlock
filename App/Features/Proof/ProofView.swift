import AirlockCore
import AirlockProof
import SwiftUI

/// Proof — "Is this a scam?". Red flags are found on this device; only sealed claims are checked with Gemini
/// and Google Search, and only after the user has seen them and said yes (FX-06).
struct ProofView: View {
    let session: AirlockSession

    var body: some View {
        Group {
            if let proof = session.proof {
                if proof.stage != .done {
                    ProofChecking(proof: proof)
                } else if let result = proof.result {
                    ProofDone(session: session, result: result).id(proof.id)
                } else {
                    ProofFailed(session: session)
                }
            } else {
                ProofInput(session: session)
            }
        }
        .navigationTitle(Text("Proof"))
        .hidesNavigationBarOnPhone()
    }
}

// MARK: Input

private struct ProofInput: View {
    let session: AirlockSession
    @State private var text = ""
    @FocusState private var focused: Bool

    var body: some View {
        ScreenScroll {
            ScreenHeader(
                title: String(localized: "Proof"),
                subtitle: String(
                    localized: "Got a message you’re not sure about? Your device looks for red flags first. Only sealed claims are checked with Gemini and Google Search."))
            OnDeviceStatus(session: session)
            ComposeBox(
                text: $text, placeholder: String(localized: "Paste the message here: a text, an email, a DM…"),
                accessibilityTitle: String(localized: "The message you want to check"), minHeight: 160
            )
            .focused($focused)
            .enter(1)
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 12) { checkButton; caution }
                VStack(alignment: .leading, spacing: 8) { checkButton; caution }
            }
            VStack(alignment: .leading, spacing: 8) {
                HStack(spacing: 6) {
                    ScaledIcon(.sparkle, size: 14, relativeTo: .footnote)
                    Text("Try a sample (fictional):")
                }
                .font(.footnote).foregroundStyle(Palette.text2)
                FlowLayout {
                    ForEach(ProofSamples.all) { sample in
                        PillButton(title: sample.label, selected: text == sample.message) { text = sample.message }
                    }
                }
            }
            .accessibilityElement(children: .contain)
            .accessibilityLabel(Text("Try a fictional sample"))
            how.enter(2)
        }
    }

    private var checkButton: some View {
        Button {
            focused = false
            let t = text
            Task { await session.startProof(t) }
        } label: {
            IconLabel(title: "Check it", glyph: .proof)
        }
        .buttonStyle(.primary)
        .disabled(text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
        .touchKeyboardShortcut(.return, modifiers: .command)
        .accessibilityHint(Text("Looks for red flags on this device. Nothing is sent yet."))
    }

    private var caution: some View {
        Text("Airlock helps you check; it can’t be sure.").font(.footnote).foregroundStyle(Palette.text2)
    }

    private var how: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("How Proof works").font(.headline).foregroundStyle(Palette.text).accessibilityAddTraits(.isHeader)
            step(.device, Palette.seal, String(localized: "On your device: Airlock looks for pressure tactics and picks out what the message wants you to believe."))
            step(.shield, Palette.seal, String(localized: "Sealed: names, links, numbers and codes are taken out of those claims. You see them before anything leaves."))
            step(.search, Palette.cloud, String(localized: "Checked, if you agree: Gemini looks the sealed claims up with Google Search. You see its sources."))
        }
        .card()
    }

    private func step(_ glyph: Glyph, _ tint: Color, _ text: String) -> some View {
        HStack(alignment: .top, spacing: 10) {
            ScaledIcon(glyph, size: 16).foregroundStyle(tint).padding(.top, 2)
            Text(text).font(.callout).foregroundStyle(Palette.text).fixedSize(horizontal: false, vertical: true)
        }
        .accessibilityElement(children: .combine)
    }
}

// MARK: Checking

private struct ProofChecking: View {
    let proof: ProofState

    private static let steps: [(stage: ProofStage, cloud: Bool)] = [(.scanning, false), (.sealing, false), (.checking, true)]

    private static func label(_ stage: ProofStage) -> String {
        switch stage {
        case .scanning: String(localized: "Looking for red flags on your device")
        case .sealing: String(localized: "Sealing the claims to check")
        case .checking, .done: String(localized: "Checking with Gemini and Google Search")
        }
    }

    var body: some View {
        ScreenScroll {
            ScreenHeader(
                title: String(localized: "Checking the message"),
                subtitle: String(localized: "Your message stays on this device. Only sealed claims go to Gemini."))
            VStack(alignment: .leading, spacing: 8) {
                HStack(spacing: 6) {
                    ScaledIcon(.device, size: 14, relativeTo: .footnote)
                    Text("On this device · never sent")
                }
                .font(.footnote.weight(.semibold)).foregroundStyle(Palette.seal)
                Text(verbatim: proof.raw.count > 700 ? String(proof.raw.prefix(700)) + "…" : proof.raw)
                    .font(.callout).foregroundStyle(Palette.text).fixedSize(horizontal: false, vertical: true)
            }
            .card(tint: Palette.sealTint.opacity(0.4))
            VStack(alignment: .leading, spacing: 12) {
                let at = Self.steps.firstIndex { $0.stage == proof.stage } ?? 0
                ForEach(Array(Self.steps.enumerated()), id: \.offset) { i, step in
                    HStack(spacing: 10) {
                        if i < at {
                            Icon(.check, size: 16).foregroundStyle(Palette.seal)
                        } else if i == at {
                            PulseDot(color: step.cloud ? Palette.cloud : Palette.seal, size: 9).frame(width: 16, height: 16)
                        } else {
                            Circle().strokeBorder(Palette.stroke, lineWidth: 1.5).frame(width: 12, height: 12).frame(width: 16, height: 16)
                        }
                        Text(Self.label(step.stage)).font(.callout).foregroundStyle(i <= at ? Palette.text : Palette.text2)
                    }
                    .accessibilityElement(children: .combine)
                    .accessibilityValue(Text(i < at ? String(localized: "Done") : i == at ? String(localized: "In progress") : String(localized: "Waiting")))
                }
                TimelineView(.periodic(from: proof.startedAt, by: 0.1)) { timeline in
                    let s = max(0, timeline.date.timeIntervalSince(proof.startedAt))
                    Text("\(s.formatted(.number.precision(.fractionLength(1)))) s").font(.airlockMono).foregroundStyle(Palette.text2)
                        .accessibilityHidden(true)
                }
            }
            .card()
        }
    }
}

private struct ProofFailed: View {
    let session: AirlockSession

    var body: some View {
        ScreenScroll {
            ScreenHeader(title: String(localized: "Proof"))
            Banner(tone: .risk, title: String(localized: "Airlock couldn't check this message. Nothing private was sent."))
            Button("Check another message") { session.resetProof() }.buttonStyle(.secondary)
        }
    }
}

// MARK: Verdict card

private enum ProofTone {
    case scam, unsure, legit, muted

    var fg: Color {
        switch self {
        case .scam: Palette.risk
        case .unsure: Palette.review
        case .legit: Palette.seal
        case .muted: Palette.text2
        }
    }

    var bg: Color {
        switch self {
        case .scam: Palette.riskTint
        case .unsure: Palette.reviewTint
        case .legit: Palette.sealTint
        case .muted: Palette.stroke.opacity(0.5)
        }
    }
}

private struct ProofDone: View {
    let session: AirlockSession
    let result: ProofResult
    @State private var sharing = false

    private var tone: ProofTone {
        switch result.verdict {
        case .likelyScam: .scam
        case .unsure: .unsure
        case .looksLegit: .legit
        }
    }

    var body: some View {
        ScreenScroll {
            ViewThatFits(in: .horizontal) {
                HStack {
                    ScreenHeader(title: String(localized: "Proof"))
                    again
                }
                VStack(alignment: .leading, spacing: 8) {
                    ScreenHeader(title: String(localized: "Proof"))
                    again
                }
            }
            VStack(alignment: .leading, spacing: 18) {
                header
                flags
                if result.mode == .awaitingConfirm {
                    ProofConfirm(session: session, result: result)
                } else if !result.claims.isEmpty {
                    web
                }
                footer
                if sharing, let text = session.proofShareText {
                    ProofShareSheet(text: text) { sharing = false }
                }
            }
            .card(border: tone.fg.opacity(0.45))
            .enter()
        }
    }

    private var again: some View {
        Button("Check another message") { session.resetProof() }.buttonStyle(.ghost)
    }

    private var header: some View {
        HStack(alignment: .top, spacing: 14) {
            Icon(result.verdict.glyph, size: 30).foregroundStyle(tone.fg)
                .frame(width: 52, height: 52).background(tone.bg, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
            VStack(alignment: .leading, spacing: 4) {
                Text(result.verdict.title).font(.title2.bold()).foregroundStyle(Palette.text).accessibilityAddTraits(.isHeader)
                Text(ProofCopy.summary(result, online: session.services.online())).font(.callout).foregroundStyle(Palette.text2)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .accessibilityElement(children: .combine)
    }

    private var flags: some View {
        VStack(alignment: .leading, spacing: 10) {
            SectionLabel(glyph: .device, title: String(localized: "Red flags · found on this device"), tint: Palette.seal)
            if result.flags.isEmpty {
                Text("No red flags found on your device.").font(.footnote).foregroundStyle(Palette.text2)
            } else {
                ForEach(Array(result.flags.enumerated()), id: \.offset) { i, flag in
                    FlagRow(flag: flag).enter(i)
                }
            }
        }
    }

    private var web: some View {
        VStack(alignment: .leading, spacing: 12) {
            SectionLabel(glyph: .cloud, title: String(localized: "What the web says · Gemini with Google Search"), tint: Palette.cloud)
            ForEach(Array(result.claims.enumerated()), id: \.offset) { i, outcome in
                ClaimBlock(session: session, outcome: outcome, index: i, entities: result.entities).enter(i + 1)
            }
        }
    }

    private var footer: some View {
        ViewThatFits(in: .horizontal) {
            HStack(alignment: .center, spacing: 12) { shareButton; disclaimer }
            VStack(alignment: .leading, spacing: 10) { shareButton; disclaimer }
        }
    }

    @ViewBuilder private var shareButton: some View {
        if session.proofShareText != nil {
            Button {
                sharing.toggle()
            } label: {
                IconLabel(title: "Share a warning", glyph: .share)
            }
            .buttonStyle(.secondary)
            .accessibilityValue(Text(sharing ? String(localized: "Expanded") : String(localized: "Collapsed")))
        }
    }

    private var disclaimer: some View {
        Text("Airlock helps you check; it can’t be sure. This isn’t legal or financial advice.")
            .font(.footnote).foregroundStyle(Palette.text2).fixedSize(horizontal: false, vertical: true)
    }
}

private struct SectionLabel: View {
    let glyph: Glyph
    let title: String
    let tint: Color

    var body: some View {
        HStack(spacing: 6) {
            ScaledIcon(glyph, size: 15, relativeTo: .footnote)
            Text(title)
        }
        .font(.footnote.weight(.semibold)).foregroundStyle(tint)
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isHeader)
    }
}

private struct FlagRow: View {
    let flag: TacticFlag

    var body: some View {
        HStack(alignment: .top, spacing: 10) {
            ScaledIcon(.flag, size: 15).foregroundStyle(Palette.risk).padding(.top, 2)
            VStack(alignment: .leading, spacing: 3) {
                HStack(spacing: 4) {
                    Text(flag.tactic.label).font(.subheadline.weight(.semibold)).foregroundStyle(Palette.text)
                    if flag.source == .pattern { Text("· rule").font(.footnote).foregroundStyle(Palette.text2) }
                }
                Text(flag.detail?.text ?? flag.tactic.why).font(.footnote).foregroundStyle(Palette.text2).fixedSize(horizontal: false, vertical: true)
                if let evidence = flag.evidence {
                    Text(verbatim: "“\(evidence)”").font(.footnote.italic()).foregroundStyle(Palette.text)
                        .padding(.horizontal, 8).padding(.vertical, 3)
                        .background(Palette.riskTint.opacity(0.6), in: RoundedRectangle(cornerRadius: 6, style: .continuous))
                        .accessibilityLabel(Text("From your message, shown on this device only: \(evidence)"))
                }
            }
        }
        .accessibilityElement(children: .combine)
    }
}

// MARK: Confirm (FX-06)

/// The sealed claims, exactly as they would leave. Nothing is sent until the user chooses.
private struct ProofConfirm: View {
    let session: AirlockSession
    let result: ProofResult
    @State private var unticked: Set<String> = []
    @State private var busy = false

    private var claims: [SealedClaim] { result.pending?.claims ?? [] }
    private var keep: Set<String> { Set(claims.filter { $0.sealed != nil }.map(\.claim)).subtracting(unticked) }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            SectionLabel(glyph: .cloud, title: String(localized: "Check on the web? · nothing sent yet"), tint: Palette.cloud)
            Text("This is exactly what Gemini and Google Search would see. Untick anything you'd rather keep here.")
                .font(.footnote).foregroundStyle(Palette.text2).fixedSize(horizontal: false, vertical: true)
            ForEach(Array(claims.enumerated()), id: \.offset) { _, claim in
                if let sealed = claim.sealed {
                    let on = !unticked.contains(claim.claim)
                    Button {
                        if on { unticked.insert(claim.claim) } else { unticked.remove(claim.claim) }
                    } label: {
                        HStack(alignment: .top, spacing: 10) {
                            CheckBox(on: on).padding(.top, 2)
                            InlineText(pieces: Pieces.sealed(sealed.value, entities: result.entities), font: .callout)
                                .frame(maxWidth: .infinity, alignment: .leading)
                        }
                        .padding(12)
                        .background(Palette.cloudTint.opacity(on ? 0.55 : 0.2), in: RoundedRectangle(cornerRadius: Metrics.controlRadius, style: .continuous))
                        .contentShape(RoundedRectangle(cornerRadius: Metrics.controlRadius, style: .continuous))
                    }
                    .buttonStyle(.plain)
                    .accessibilityElement(children: .ignore)
                    .accessibilityLabel(Text(Pieces.plainWithLabels(sealed.value, entities: result.entities)))
                    .accessibilityValue(Text(on ? String(localized: "Will be checked on the web") : String(localized: "Stays on this device")))
                    .accessibilityAddTraits(.isToggle)
                    .accessibilityHint(Text("Double tap to change"))
                } else {
                    HStack(alignment: .top, spacing: 8) {
                        ScaledIcon(.device, size: 13, relativeTo: .footnote).padding(.top, 2)
                        Text("One claim still looked private after sealing, so it stays on this device.")
                    }
                    .font(.footnote).foregroundStyle(Palette.text2)
                    .accessibilityElement(children: .combine)
                }
            }
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 10) { sendButton; keepButton }
                VStack(alignment: .leading, spacing: 10) { sendButton; keepButton }
            }
        }
    }

    private var sendButton: some View {
        Button {
            busy = true
            let chosen = keep
            Task { await session.confirmProof(send: true, keep: chosen) }
        } label: {
            IconLabel(title: "Check on the web", glyph: .search)
        }
        .buttonStyle(.primary)
        .disabled(keep.isEmpty || busy)
        .accessibilityHint(Text("Sends only the ticked sealed claims to Gemini with Google Search"))
    }

    private var keepButton: some View {
        Button("Keep it on this device") {
            busy = true
            Task { await session.confirmProof(send: false) }
        }
        .buttonStyle(.secondary)
        .disabled(busy)
        .accessibilityHint(Text("Sends nothing"))
    }
}

private struct CheckBox: View {
    let on: Bool

    var body: some View {
        RoundedRectangle(cornerRadius: 5, style: .continuous)
            .fill(on ? Palette.cloud : Color.clear)
            .overlay(RoundedRectangle(cornerRadius: 5, style: .continuous).strokeBorder(on ? Palette.cloud : Palette.text2, lineWidth: 1.5))
            .overlay { if on { Icon(.check, size: 13).foregroundStyle(Palette.raised) } }
            .frame(width: 20, height: 20)
            .accessibilityHidden(true)
    }
}

// MARK: Claims

private struct ClaimBlock: View {
    let session: AirlockSession
    let outcome: ClaimOutcome
    let index: Int
    let entities: EntityMap
    @State private var showSealed = false

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            VStack(alignment: .leading, spacing: 4) {
                Text(showSealed && outcome.sealed != nil ? String(localized: "What Gemini saw (sealed on this device)") : String(localized: "The message claims"))
                    .font(.footnote).foregroundStyle(Palette.text2)
                if showSealed, let sealed = outcome.sealed {
                    InlineText(pieces: Pieces.sealed(sealed.value, entities: entities), font: .callout)
                } else {
                    Text(verbatim: outcome.claim).font(.callout.weight(.medium)).foregroundStyle(Palette.text).fixedSize(horizontal: false, vertical: true)
                }
                tag
            }
            if outcome.sealed != nil {
                Button {
                    showSealed.toggle()
                } label: {
                    IconLabel(title: showSealed ? "Show the claim" : "What Gemini saw", glyph: showSealed ? .eye : .shield)
                }
                .buttonStyle(AirlockButtonStyle(kind: .ghost, compact: true))
            }
            switch outcome {
            case .kept:
                Text("This claim still looked private after sealing, so Airlock didn’t send it.").font(.footnote).foregroundStyle(Palette.text2)
            case .failed(_, _, let error):
                Text(ProofCopy.checkError(error)).font(.footnote).foregroundStyle(Palette.text2)
            case .checked(_, _, let finding, let receiptID):
                FindingView(session: session, finding: finding, receiptID: receiptID)
            case .notSent: EmptyView()
            }
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Palette.bg, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous).strokeBorder(Palette.stroke))
        .accessibilityElement(children: .contain)
        .accessibilityLabel(Text("Claim \(index + 1)"))
    }

    @ViewBuilder private var tag: some View {
        switch outcome {
        case .checked(_, _, let finding, _): ProofTag(text: finding.verdict.label, tone: finding.verdict.tone)
        case .kept: ProofTag(text: String(localized: "Kept on your device"), tone: .muted, glyph: .device)
        case .notSent: ProofTag(text: String(localized: "Not checked"), tone: .muted)
        case .failed: ProofTag(text: String(localized: "Couldn’t check"), tone: .muted)
        }
    }
}

private struct ProofTag: View {
    let text: String
    let tone: ProofTone
    var glyph: Glyph?

    var body: some View {
        HStack(spacing: 4) {
            if let glyph { ScaledIcon(glyph, size: 13, relativeTo: .footnote) }
            Text(text)
        }
        .font(.footnote.weight(.semibold)).foregroundStyle(tone.fg)
        .padding(.horizontal, 10).padding(.vertical, 3)
        .background(tone.bg, in: Capsule())
    }
}

private struct FindingView: View {
    let session: AirlockSession
    let finding: ClaimFinding
    let receiptID: String?

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            ForEach(Array(finding.why.enumerated()), id: \.offset) { _, item in CitedLine(item: item, sources: finding.sources) }
            if !finding.dos.isEmpty { list(String(localized: "Do"), .check, Palette.seal, finding.dos) }
            if !finding.donts.isEmpty { list(String(localized: "Don’t"), .stop, Palette.risk, finding.donts) }
            if !finding.sources.isEmpty {
                VStack(alignment: .leading, spacing: 6) {
                    Text("Sources").font(.footnote).foregroundStyle(Palette.text2).accessibilityAddTraits(.isHeader)
                    ForEach(finding.sources) { source in
                        Link(destination: source.url) {
                            HStack(alignment: .top, spacing: 8) {
                                SourceNumber(n: source.n)
                                Text(verbatim: source.title).font(.footnote).underline().multilineTextAlignment(.leading)
                            }
                            .frame(minHeight: 32, alignment: .leading)
                            .contentShape(Rectangle())
                        }
                        .foregroundStyle(Palette.cloud)
                        .accessibilityLabel(Text("Source \(source.n): \(source.title)"))
                        .accessibilityHint(Text("Opens the web page"))
                    }
                }
            }
            // Google's Search Suggestions: shown whenever the grounded answer is, as wide as the answer, unmodified.
            if let html = finding.searchEntryPointHTML { SearchSuggestionsView(html: html) }
            receiptLine
        }
    }

    private func list(_ title: String, _ glyph: Glyph, _ tint: Color, _ items: [CitedItem]) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 5) {
                ScaledIcon(glyph, size: 14, relativeTo: .footnote)
                Text(title)
            }
            .font(.footnote.weight(.bold)).foregroundStyle(tint)
            .accessibilityElement(children: .combine)
            .accessibilityAddTraits(.isHeader)
            ForEach(Array(items.enumerated()), id: \.offset) { _, item in
                HStack(alignment: .top, spacing: 8) {
                    Circle().fill(tint).frame(width: 5, height: 5).padding(.top, 8).accessibilityHidden(true)
                    CitedLine(item: item, sources: finding.sources)
                }
            }
        }
    }

    private var receiptLine: some View {
        let secs = (Double(finding.latency.components.seconds) + Double(finding.latency.components.attoseconds) / 1e18)
            .formatted(.number.precision(.fractionLength(1)))
        return VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 5) {
                ScaledIcon(.cloud, size: 14, relativeTo: .footnote)
                Text("Gemini · \(Pieces.prettyModel(finding.modelVersion)) · \(secs) s")
            }
            if let receiptID {
                Button {
                    session.openReceipt(receiptID)
                } label: {
                    HStack(spacing: 5) {
                        ScaledIcon(.ledger, size: 14, relativeTo: .footnote)
                        Text("Receipt \(receiptID)").underline()
                    }
                    .frame(minHeight: 32)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityHint(Text("Opens the receipt in the Ledger"))
            }
            Text("Only the sealed claim was sent.")
        }
        .font(.footnote).foregroundStyle(Palette.text2)
    }
}

/// An answer line with its inline source numbers (grounding support shown inline; the list above is the aggregate).
private struct CitedLine: View {
    let item: CitedItem
    let sources: [NumberedSource]

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            InlineText(pieces: Pieces.restored(item.restored.segments), font: .callout).frame(maxWidth: .infinity, alignment: .leading)
            if !item.cites.isEmpty {
                HStack(spacing: 6) {
                    ForEach(item.cites, id: \.self) { n in
                        if let source = sources.first(where: { $0.n == n }) {
                            Link(destination: source.url) { SourceNumber(n: n).frame(minWidth: 28, minHeight: 28).contentShape(Rectangle()) }
                                .accessibilityLabel(Text("Source \(n): \(source.title)"))
                        }
                    }
                }
            }
        }
    }
}

private struct SourceNumber: View {
    let n: Int

    var body: some View {
        Text(verbatim: "\(n)").font(.caption.weight(.bold).monospacedDigit()).foregroundStyle(Palette.cloud)
            .frame(minWidth: 20, minHeight: 20)
            .background(Palette.cloudTint, in: RoundedRectangle(cornerRadius: 6, style: .continuous))
    }
}

// MARK: Share

/// "Check before you share": the warning is built from fixed phrases only, and the user reads it first.
private struct ProofShareSheet: View {
    let text: String
    let close: () -> Void
    @State private var copied = false

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 8) {
                ScaledIcon(.share, size: 16)
                Text("Check before you share").font(.subheadline.weight(.bold))
            }
            .foregroundStyle(Palette.text)
            .accessibilityElement(children: .combine)
            .accessibilityAddTraits(.isHeader)
            Text("This warning has no names, links, numbers or quotes from the message. It says “looks like” because Airlock can’t be sure. Read it before you send it.")
                .font(.footnote).foregroundStyle(Palette.text2).fixedSize(horizontal: false, vertical: true)
            Text(verbatim: text).font(.callout).foregroundStyle(Palette.text).textSelection(.enabled)
                .padding(12).frame(maxWidth: .infinity, alignment: .leading)
                .background(Palette.raised, in: RoundedRectangle(cornerRadius: Metrics.controlRadius, style: .continuous))
                .overlay(RoundedRectangle(cornerRadius: Metrics.controlRadius, style: .continuous).strokeBorder(Palette.stroke))
            FlowLayout {
                ShareLink(item: text) { IconLabel(title: "Share…", glyph: .share) }.buttonStyle(.primary)
                Button {
                    Clipboard.copy(text)
                    copied = true
                } label: {
                    IconLabel(title: copied ? "Copied" : "Copy", glyph: copied ? .check : .copy)
                }
                .buttonStyle(.secondary)
                Button("Cancel", action: close).buttonStyle(.ghost)
            }
        }
        .padding(14)
        .background(Palette.bg, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
        .accessibilityElement(children: .contain)
        .accessibilityLabel(Text("Share a warning"))
        .enter()
    }
}

/// Ask's entry point into Proof.
struct CheckScamButton: View {
    let session: AirlockSession
    let text: String

    var body: some View {
        if session.proofEnabled {
            Button {
                session.openProof(text)
            } label: {
                IconLabel(title: "Check if this is a scam", glyph: .proof)
            }
            .buttonStyle(.ghost)
            .disabled(text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            .accessibilityHint(Text("Opens Proof and looks for red flags on this device"))
        }
    }
}

// MARK: Copy

extension ProofVerdict {
    var title: String {
        switch self {
        case .likelyScam: String(localized: "Likely a scam")
        case .unsure: String(localized: "Not sure: be careful")
        case .looksLegit: String(localized: "Looks legitimate")
        }
    }

    var glyph: Glyph {
        switch self {
        case .likelyScam: .stop
        case .unsure: .alert
        case .looksLegit: .shield
        }
    }
}

extension ClaimVerdict {
    var label: String {
        switch self {
        case .likelyScam: String(localized: "Matches known scams")
        case .unclear: String(localized: "Couldn't confirm")
        case .likelyLegit: String(localized: "Matches normal messages")
        }
    }

    fileprivate var tone: ProofTone {
        switch self {
        case .likelyScam: .scam
        case .unclear: .unsure
        case .likelyLegit: .legit
        }
    }
}

extension TacticID {
    /// Short label for the flag row.
    var label: String {
        switch self {
        case .urgency: String(localized: "Rushes you")
        case .secrecy: String(localized: "Asks for secrecy")
        case .authority: String(localized: "Claims authority")
        case .fear: String(localized: "Uses threats")
        case .unusualPayment: String(localized: "Odd way to pay")
        case .credentialRequest: String(localized: "Asks for a code or password")
        case .link: String(localized: "Pushes a link")
        case .tooGood: String(localized: "Too good to be true")
        case .emotional: String(localized: "Plays on feelings")
        }
    }

    /// Why the tactic matters (shown under model-found flags, which have no rule detail).
    var why: String {
        switch self {
        case .urgency: String(localized: "Scammers rush you so you don't stop to check")
        case .secrecy: String(localized: "Being told to keep quiet is a common warning sign")
        case .authority: String(localized: "Says it's from someone official. Check that yourself")
        case .fear: String(localized: "Threats are used to make you act without thinking")
        case .unusualPayment: String(localized: "Gift cards, crypto and transfers are hard to get back")
        case .credentialRequest: String(localized: "Real organisations don't ask you to send codes or passwords")
        case .link: String(localized: "Links in unexpected messages can lead to fake pages")
        case .tooGood: String(localized: "Unexpected prizes and refunds are a common hook")
        case .emotional: String(localized: "Pressure through feelings makes it harder to check")
        }
    }
}

extension TacticDetail {
    var text: String {
        switch self {
        case .giftCards: String(localized: "Asks for gift cards. Real organisations don't take payment this way")
        case .crypto: String(localized: "Asks for cryptocurrency: payments that can't be reversed")
        case .hardToReverse: String(localized: "Asks for a payment that's hard to get back")
        case .codeRequest: String(localized: "Real organisations don't ask you to send codes or passwords")
        case .remoteAccess: String(localized: "Asks you to install something or give remote access")
        case .deadline: String(localized: "A deadline that leaves no time to check")
        case .threat: String(localized: "Threats of a loss, a fine or the police")
        case .keepQuiet: String(localized: "Being told to keep quiet is a common warning sign")
        case .prize: String(localized: "A prize, refund or easy money you didn't expect")
        case .emergency: String(localized: "A sudden personal emergency or new number")
        case .official: String(localized: "Says it's from an official body. Check that yourself")
        case .shortenedLink: String(localized: "Shortened link: you can't see where it really goes")
        case .oddEnding: String(localized: "Unusual web address ending")
        case .bareNumberAddress: String(localized: "Link to a bare number address, not a named website")
        case .loginCopy: String(localized: "Link looks like a copy of a login page")
        case .senderMismatch: String(localized: "The link doesn't match who the message claims to be from")
        case .notGovernment: String(localized: "Claims to be official, but the link isn't a government website")
        }
    }
}

enum ProofCopy {
    /// Why a claim couldn't be checked, in plain words with one next step (never the raw error; INV-8).
    static func checkError(_ error: EngineError?) -> String {
        switch error {
        case .offline?: String(localized: "You're offline. Connect to check this claim against the web.")
        case .quota?: String(localized: "Gemini's web check has reached its limit for now. Try again later.")
        case .serviceUnavailable?, .busy?: String(localized: "Gemini is busy right now. Try again in a moment.")
        case .armorBlocked?: String(localized: "Google's safety check stopped this request, so nothing was answered.")
        case .cloudBlocked?, .refused?: String(localized: "Gemini declined to check this claim.")
        case .appCheck?: String(localized: "This app couldn't prove it's genuine to Firebase (App Check). Please try again later.")
        default: String(localized: "Gemini couldn't check this claim. Try again in a moment.")
        }
    }

    /// One plain sentence under the verdict, honest about what was (and wasn't) checked.
    static func summary(_ r: ProofResult, online: Bool) -> String {
        let flags =
            r.flags.isEmpty
            ? String(localized: "No red flags found on your device.") : String(localized: "We found \(r.flags.count) red flags on your device.")
        let rest: String
        switch r.mode {
        case .checked:
            switch r.verdict {
            case .likelyScam: return String(localized: "This looks like a scam. Here's why.")
            case .looksLegit: return String(localized: "Nothing here matches a known scam. Airlock can't be sure, so stay alert.")
            case .unsure: return String(localized: "Airlock couldn't tell for sure. Treat this message with care.")
            }
        case .offline: rest = String(localized: "Connect to check against the web.")
        case .onDeviceUnavailable:
            rest = String(localized: "Airlock used rules only. Turn on on-device AI so it can pick out the claims to check on the web.")
        case .noClaims: rest = String(localized: "There were no claims to check on the web.")
        case .allKept: rest = String(localized: "The claims still looked private after sealing, so they stayed here.")
        case .cloudFailed: rest = online ? checkError(r.cloudError) : String(localized: "Connect to check against the web.")
        case .noCloud: rest = String(localized: "Checking against the web needs Gemini, which isn't set up here.")
        case .awaitingConfirm:
            rest = String(localized: "Nothing has left this device. You can also check what the message claims against the web.")
        case .keptOnDevice: rest = String(localized: "You kept this on your device, so nothing was sent.")
        }
        return flags + " " + rest
    }
}

#Preview("Proof · input") {
    NavigationStack { ProofView(session: PreviewSession.make(scenario: .seeded)) }
}

#Preview("Proof · confirm") {
    NavigationStack { ProofView(session: PreviewSession.make(scenario: .proofConfirm)) }
}

#Preview("Proof · verdict") {
    NavigationStack { ProofView(session: PreviewSession.make(scenario: .proofVerdict)) }
}
