import AirlockCore
import AirlockRoute
import SwiftUI

/// A conversation: what Gemini saw, the restored answer, receipts, follow-ups.
struct ThreadView: View {
    let session: AirlockSession
    let threadID: String
    @State private var followUp = ""
    @State private var confirmDelete = false
    @State private var copiedAgain = false
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        Group {
            if let thread = session.thread(threadID) {
                content(thread)
            } else {
                ScreenScroll {
                    EmptyState(glyph: .ask, title: String(localized: "This conversation was deleted."))
                    Button("Back to Ask") { session.go(.ask) }.buttonStyle(.secondary)
                }
            }
        }
        .navigationTitle(Text(verbatim: session.thread(threadID)?.title ?? ""))
        .toolbar {
            if session.thread(threadID) != nil {
                ToolbarItem(placement: .primaryAction) {
                    Button {
                        confirmDelete = true
                    } label: {
                        Icon(.trash, size: 18).foregroundStyle(Palette.risk)
                    }
                    .accessibilityLabel(Text("Delete this conversation"))
                }
            }
        }
        #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            // The floating tab bar would sit on top of the follow-up box and its button (UX-14).
            .toolbarVisibility(.hidden, for: .tabBar)
        #endif
    }

    private func content(_ thread: ChatThread) -> some View {
        ScrollViewReader { proxy in
            ScreenScroll {
                if thread.mode == .scrub { scrubBanner(thread) }
                ForEach(thread.turns) { turn in
                    switch turn {
                    case .user(let u): UserBubble(turn: u, entities: thread.entities, copiedOnly: thread.mode == .scrub)
                    case .assistant(let a):
                        AssistantBubble(
                            turn: a, retry: { onDevice in Task { await session.retry(thread.id, onDeviceOnly: onDevice) } },
                            waitingForYou: a.status == .streaming && session.consents.contains { $0.threadID == thread.id })
                    }
                }
                // F-23: Gemini asked for something on this device; nothing is shared until the user answers.
                ForEach(session.consents.filter { $0.threadID == thread.id }) { consent in
                    ConsentCard(session: session, consent: consent).id(consent.id)
                }
                if thread.mode == .scrub {
                    PasteBackCard(session: session, threadID: thread.id).id("followUp")
                } else {
                    if session.guessableSealed(in: thread) != nil { GuessCard(session: session, thread: thread).id("guess") }
                    followUpBox(thread).id("followUp")
                }
            }
            .confirmationDialog(Text("Delete this conversation from this device?"), isPresented: $confirmDelete, titleVisibility: .visible) {
                Button("Delete", role: .destructive) { Task { await session.deleteThread(thread.id) } }
                Button("Cancel", role: .cancel) {}
            } message: {
                Text(
                    "Your words, the answers and the real names for this conversation are removed. Its receipts stay in the Ledger so the chain can still be verified. They only ever held the sealed text."
                )
            }
            .onChange(of: session.consents.last?.id) { _, id in
                guard let id, session.consents.last?.threadID == thread.id else { return }
                withAnimation(Motion.animation(.default, reduce: reduceMotion)) { proxy.scrollTo(id, anchor: .center) }
            }
            .onChange(of: thread.turns.count) { _, _ in
                withAnimation(Motion.animation(.default, reduce: reduceMotion)) { proxy.scrollTo("followUp", anchor: .bottom) }
            }
            .onChange(of: guessReceipt(thread), initial: true) { _, new in
                // Show Gemini's guesses as soon as they arrive.
                guard new != nil else { return }
                withAnimation(Motion.animation(Motion.easeOut(Motion.med), reduce: reduceMotion)) { proxy.scrollTo("guess", anchor: .top) }
            }
        }
    }

    /// F-27: nothing was sent; the copy is the user's.
    private func scrubBanner(_ thread: ChatThread) -> some View {
        Banner(
            tone: .ok, title: String(localized: "Sealed version copied"),
            message: String(localized: "Airlock didn't send anything. The text you copied has your private details replaced, and the real ones stay here.")
        ) {
            if let sealed = firstSealed(thread) {
                Button {
                    Clipboard.copy(ScrubCopy.clipboardText(sealed))
                    copiedAgain = true
                } label: {
                    HStack(spacing: 4) {
                        Icon(.copy, size: 14)
                        Text(copiedAgain ? "Copied" : "Copy again")
                    }
                }
                .buttonStyle(AirlockButtonStyle(kind: .secondary, compact: true))
                .padding(.top, 6)
                .accessibilityHint(Text("Copies the sealed version again. Airlock sends nothing."))
            }
        }
    }

    private func guessReceipt(_ thread: ChatThread) -> String? {
        if case .done(_, _, let id)? = session.guess(for: thread)?.phase { return id }
        return nil
    }

    private func firstSealed(_ thread: ChatThread) -> SealedText? {
        for t in thread.turns { if case .user(let u) = t, let s = u.sealed { return s } }
        return nil
    }

    private func followUpBox(_ thread: ChatThread) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            ComposeBox(
                text: $followUp, placeholder: String(localized: "Ask a follow-up. It gets sealed too."),
                accessibilityTitle: String(localized: "Follow-up question"), minHeight: 90)
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 10) { followUpButtons(thread) }
                VStack(alignment: .leading, spacing: 10) { followUpButtons(thread) }
            }
        }
        .card(padding: 16)
    }

    @ViewBuilder private func followUpButtons(_ thread: ChatThread) -> some View {
        Button("Continue") {
            let text = followUp
            followUp = ""
            Task { await session.submit(text, task: .help, threadID: thread.id) }
        }
        .buttonStyle(.primary)
        .disabled(followUp.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || thread.isStreaming)
        Text("Real names show underlined: Gemini wrote placeholders and your device filled them in.")
            .font(.footnote).foregroundStyle(Palette.text2)
    }
}

/// What the user sent: the sealed version by default, "Show what I wrote" locally.
struct UserBubble: View {
    let turn: UserTurn
    let entities: EntityMap
    /// F-27: the sealed text was copied by the user, not sent.
    var copiedOnly = false
    @State private var showRaw = false

    var body: some View {
        if turn.local { localBody } else { sealedBody }
    }

    /// FX-02: answered on the device. There is no sealed version, and nothing was sent.
    private var localBody: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 6) {
                Icon(.eye, size: 14)
                Text("You wrote · stayed on this device").lineLimit(1).minimumScaleFactor(0.85)
                Spacer(minLength: 8)
            }
            .font(.footnote).foregroundStyle(Palette.text2)
            Text(verbatim: turn.raw).font(.body).foregroundStyle(Palette.text).lineSpacing(5).textSelection(.enabled)
        }
        .card(padding: 16)
        .padding(.leading, 40)
        .enter()
    }

    private var sealedBody: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 6) {
                Icon(showRaw ? .eye : .shield, size: 14)
                Group {
                    if showRaw {
                        Text("You wrote · never sent")
                    } else if copiedOnly {
                        Text("What you copied")
                    } else {
                        Text("What Gemini saw")
                    }
                }
                .lineLimit(1).minimumScaleFactor(0.85)
                Spacer(minLength: 8)
                Button(showRaw ? "Show sealed" : "Show what I wrote") { showRaw.toggle() }
                    .buttonStyle(AirlockButtonStyle(kind: .ghost, compact: true))
                    .fixedSize()
                    .accessibilityAddTraits(showRaw ? .isSelected : [])
            }
            .font(.footnote).foregroundStyle(Palette.text2)
            if showRaw {
                Text(verbatim: turn.raw).font(.body).foregroundStyle(Palette.text).lineSpacing(5).textSelection(.enabled)
            } else {
                InlineText(pieces: Pieces.sealed(turn.display, entities: entities))
            }
            if turn.sealed == nil {
                Text("This message no longer passes Airlock's check (your Vault changed), so it isn't sent again with follow-ups.")
                    .font(.footnote).foregroundStyle(Palette.review)
            }
        }
        .card(padding: 16)
        .padding(.leading, 40)
        .enter()
    }
}

/// The answer: route badge, restored text (names unseal as they arrive), receipt line.
struct AssistantBubble: View {
    let turn: AssistantTurn
    let retry: (_ onDeviceOnly: Bool) -> Void
    /// A consent card for this answer is open below.
    var waitingForYou = false
    @State private var copied = false

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            RouteBadge(summary: turn.summary, status: turn.status, pasted: turn.pasted != nil)
            ToolLog(tools: turn.tools)
            if turn.status == .error {
                Banner(tone: .risk, title: (turn.failure ?? .other).message) {
                    HStack {
                        Button("Try again") { retry(false) }.buttonStyle(AirlockButtonStyle(kind: .secondary, compact: true))
                        if turn.failure == .busy || turn.failure == .offline {
                            Button("Answer on this device") { retry(true) }.buttonStyle(AirlockButtonStyle(kind: .secondary, compact: true))
                        }
                    }
                    .padding(.top, 6)
                }
            } else if turn.segments.isEmpty, waitingForYou {
                Text("Gemini is waiting for your answer below.").font(.footnote).foregroundStyle(Palette.text2)
            } else if turn.segments.isEmpty {
                TypingIndicator()
            } else {
                InlineText(pieces: Pieces.restored(turn.segments), unsealNew: turn.animate)
                    .textSelection(.enabled)
            }
            if turn.summary?.receipt != nil, turn.pasted == nil, turn.status == .done {
                // Every cloud answer ends with this quiet line (docs/06-UI-UX.md §9).
                Text("Airlock helps you understand and prepare. This isn't legal, medical or financial advice.")
                    .font(.footnote).foregroundStyle(Palette.text2).fixedSize(horizontal: false, vertical: true)
            }
            if let s = turn.summary {
                receiptLine(s)
            } else if turn.pasted != nil {
                pastedLine
            }
        }
        .card(padding: 16)
        .padding(.trailing, 20)
        .enter()
        .accessibilityElement(children: .contain)
    }

    private func receiptLine(_ s: AnswerSummary) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Divider().overlay(Palette.stroke)
            FlowLayout(spacing: 10, lineSpacing: 4) {
                if let r = s.receipt {
                    HStack(spacing: 4) { Icon(.ledger, size: 14); Text("Receipt \(r.id)") }
                    Text(verbatim: String(r.outboundSha256.prefix(12)) + "…").font(.airlockMono)
                    Text("\(r.outboundChars) characters sent")
                } else {
                    Text("Nothing left this device, so no receipt was needed.")
                }
                if !s.fidelity.guessedEntities.isEmpty { Text("Gemini wrote a real detail it guessed. Check the answer.").foregroundStyle(Palette.review) }
                if !s.fidelity.unknownIDs.isEmpty { Text("The answer mentioned a placeholder Airlock doesn't know.").foregroundStyle(Palette.review) }
                copyButton
            }
            .font(.footnote).foregroundStyle(Palette.text2)
        }
    }

    /// F-27: a pasted answer — restored here; Airlock sent nothing, so there is no receipt.
    private var pastedLine: some View {
        VStack(alignment: .leading, spacing: 8) {
            Divider().overlay(Palette.stroke)
            Text("Airlock sent nothing for this answer, so no receipt was needed.")
                .font(.footnote).foregroundStyle(Palette.text2)
                .fixedSize(horizontal: false, vertical: true)
            copyButton.font(.footnote).foregroundStyle(Palette.text2)
        }
    }

    private var copyButton: some View {
        Button {
            Clipboard.copy(Pieces.plain(turn.segments))
            copied = true
        } label: {
            HStack(spacing: 4) { Icon(.copy, size: 14); Text(copied ? "Copied" : "Copy answer") }
        }
        .buttonStyle(AirlockButtonStyle(kind: .ghost, compact: true))
        .accessibilityHint(Text("Copies the answer with the real names, on this device"))
    }
}

#Preview("Thread") {
    PreviewThreadHost(session: PreviewSession.make(scenario: .thread))
}

#Preview("Scrub & copy") {
    PreviewThreadHost(session: PreviewSession.make(scenario: .scrub))
}

/// Shows the preview session's first conversation once the scripted send has run.
private struct PreviewThreadHost: View {
    let session: AirlockSession

    var body: some View {
        NavigationStack {
            if let id = session.threads.first?.id {
                ThreadView(session: session, threadID: id)
            } else {
                TypingIndicator()
            }
        }
    }
}
