import AirlockCore
import AirlockRoute
import SwiftUI

/// Dial, where answers come from, honest limits, delete everything.
struct SettingsView: View {
    let session: AirlockSession
    @State private var confirm = false
    @State private var showDiagram = false
    @State private var showEvidence = false
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        ScrollViewReader { proxy in
            screen
                .onAppear {
                    if session.showEvidence {
                        session.showEvidence = false
                        // After the tab has settled: pushing during its first appearance loses the push.
                        Task {
                            try? await Task.sleep(for: .milliseconds(300))
                            showEvidence = true
                        }
                    }
                    guard session.showAbout else { return }
                    showDiagram = true
                    Task {
                        try? await Task.sleep(for: .milliseconds(200))
                        proxy.scrollTo("about", anchor: .top)
                    }
                }
        }
    }

    private var screen: some View {
        ScreenScroll {
            ScreenHeader(title: String(localized: "Settings"))
            OnDeviceStatus(session: session)
            VStack(alignment: .leading, spacing: 16) {
                VStack(alignment: .leading, spacing: 8) {
                    Text("Privacy dial").font(.headline).foregroundStyle(Palette.text)
                    Segmented(
                        options: DialPreset.ordered.map { .init(value: $0, title: $0.title) },
                        selection: Binding(get: { session.prefs.dial }, set: { d in session.setPrefs { $0.dial = d } }),
                        accessibilityTitle: String(localized: "Privacy dial"))
                    Text(session.prefs.dial.line).font(.footnote).foregroundStyle(Palette.text2)
                }
                VStack(alignment: .leading, spacing: 8) {
                    Text("Where answers come from").font(.headline).foregroundStyle(Palette.text)
                    Segmented(
                        options: [AnswerPreference.auto, .phoneOnly, .best].map { .init(value: $0, title: $0.title) },
                        selection: Binding(get: { session.prefs.preference }, set: { p in session.setPrefs { $0.preference = p } }),
                        accessibilityTitle: String(localized: "Answer preference"))
                    Text(preferenceLine).font(.footnote).foregroundStyle(Palette.text2)
                }
            }
            .card()
            .enter()
            PrivateToolsCard(session: session).enter(1)
            if session.backupAvailable { backupCard.enter(1) }
            about.id("about").enter(1)
            evidenceLink.enter(2)
            VStack(alignment: .leading, spacing: 8) {
                Text("What Airlock does and doesn't do").font(.headline).foregroundStyle(Palette.text)
                Text(
                    "Airlock hides who you are, not what happened. It finds names, places, contact details and IDs on your device and replaces them before anything is sent. Detection isn't perfect, so you always see exactly what leaves. Airlock helps you understand and prepare; it doesn't give legal, medical or financial advice."
                )
                .font(.footnote).foregroundStyle(Palette.text2)
                Text("Raw text you paste is kept encrypted on this device for \(session.services.config.int("raw_purge_days")) days, then deleted.")
                    .font(.footnote).foregroundStyle(Palette.text2)
                Text(verbatim: modeLine).font(.footnote).foregroundStyle(Palette.text2)
            }
            .card()
            .enter(3)
            VStack(alignment: .leading, spacing: 10) {
                Text("Delete everything").font(.headline).foregroundStyle(Palette.text)
                Text("Removes your Vault, conversations, receipts and the encryption key from this device, and the backed-up sealed history.").font(.footnote).foregroundStyle(Palette.text2)
                if confirm {
                    HStack {
                        Button("Yes, delete everything") { Task { await session.deleteEverything() } }.buttonStyle(.danger)
                        Button("Cancel") { confirm = false }.buttonStyle(.ghost)
                    }
                } else {
                    Button("Delete everything…") { confirm = true }.buttonStyle(.danger)
                }
            }
            .card()
            .enter(4)
        }
        .navigationTitle(Text("Settings"))
        .hidesNavigationBarOnPhone()
        .navigationDestination(isPresented: $showEvidence) { EvidenceView(evidence: session.evidence) }
    }

    /// F-52: sealed-history backup. On by default; only what Gemini already saw is copied.
    private var backupCard: some View {
        Toggle(isOn: Binding(get: { session.prefs.backup }, set: { session.setBackup($0) })) {
            VStack(alignment: .leading, spacing: 4) {
                Text("Back up sealed history").font(.headline).foregroundStyle(Palette.text)
                Text(
                    "Only the sealed version of requests that already went to Gemini is backed up: placeholders and receipts, exactly what Gemini saw. Real names, your original words and on-device answers never leave this device."
                )
                .font(.footnote).foregroundStyle(Palette.text2).fixedSize(horizontal: false, vertical: true)
                if session.services.mode.isDemo {
                    Text("Demo mode: nothing is uploaded.").font(.footnote).foregroundStyle(Palette.text2)
                }
            }
        }
        .tint(Palette.seal)
        .card()
        .accessibilityHint(Text("Turning this off stops new backups. Delete everything also removes the backed-up copy."))
    }

    /// "How Airlock is tested": opens the AirlockBench results (web Settings `.ev-link`).
    private var evidenceLink: some View {
        Button {
            showEvidence = true
        } label: {
            HStack(spacing: 10) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("How Airlock is tested").font(.headline).foregroundStyle(Palette.text)
                    Text("AirlockBench: leak rate, names caught, answer quality — and what we still miss.")
                        .font(.footnote).foregroundStyle(Palette.text2).fixedSize(horizontal: false, vertical: true)
                }
                Spacer(minLength: 8)
                Icon(.arrow, size: 14).foregroundStyle(Palette.text2)
            }
            .frame(minHeight: 44)
            .card()
            .contentShape(RoundedRectangle(cornerRadius: Metrics.radius, style: .continuous))
        }
        .buttonStyle(.plain)
        .accessibilityLabel(Text("How Airlock is tested"))
        .accessibilityHint(Text("Shows AirlockBench results: leak rate, names caught, answer quality and what Airlock still misses"))
    }

    /// "How Airlock works": a one-line summary that opens the 7-step diagram.
    private var about: some View {
        VStack(alignment: .leading, spacing: 12) {
            Button {
                withAnimation(Motion.animation(Motion.easeOut(Motion.med), reduce: reduceMotion)) { showDiagram.toggle() }
            } label: {
                HStack(spacing: 10) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text("How Airlock works").font(.headline).foregroundStyle(Palette.text)
                        Text("Seven steps, from your words to a receipt.").font(.footnote).foregroundStyle(Palette.text2)
                    }
                    Spacer(minLength: 8)
                    Icon(.chevron, size: 14).foregroundStyle(Palette.text2).rotationEffect(.degrees(showDiagram ? 90 : 0))
                }
                .frame(minHeight: 44)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel(Text("How Airlock works"))
            .accessibilityValue(Text(showDiagram ? "Expanded" : "Collapsed"))
            .accessibilityHint(Text("Shows the 7 steps from your words to a receipt"))
            .accessibilityAddTraits(.isHeader)
            if showDiagram {
                HowItWorksDiagram().transition(.opacity.combined(with: .move(edge: .top)))
            }
        }
        .card()
    }

    private var preferenceLine: String {
        switch session.prefs.preference {
        case .auto: String(localized: "Quick tasks are answered on this device; harder ones go to Gemini, sealed.")
        case .phoneOnly: String(localized: "Nothing is ever sent. Answers may be shorter.")
        case .best: String(localized: "Harder tasks use Gemini's most capable model, sealed.")
        }
    }

    private var modeLine: String {
        switch session.services.mode {
        case .live: String(localized: "Mode: live (Firebase AI Logic: Apple's on-device model and Gemini).")
        case .demo(let noFirebase):
            noFirebase ? String(localized: "Mode: demo (no Firebase config on this build).") : String(localized: "Mode: demo (scripted answers).")
        }
    }
}

#Preview("Settings") {
    NavigationStack { SettingsView(session: PreviewSession.make()) }
}

#Preview("Settings · How Airlock is tested") {
    let session = PreviewSession.make()
    session.showEvidence = true
    return NavigationStack { SettingsView(session: session) }
}

#Preview("Settings · How Airlock works") {
    let session = PreviewSession.make()
    session.showAbout = true
    return NavigationStack { SettingsView(session: session) }
}
