import AirlockCore
import AirlockProof
import Foundation

/// The Proof screen's state. Kept in memory only (never stored or synced).
struct ProofState: Sendable {
    let id = UUID()
    /// The message as pasted — shown on this device only.
    let raw: String
    var stage: ProofStage
    let startedAt: Date
    var result: ProofResult?
    /// The check couldn't run at all (nothing was sent).
    var failed = false
}

/// Proof mode ("Is this a scam?") — the native port of `startProof` / `confirmProof` in `web/src/app/session.ts`.
///
/// Guarantees: the message goes only to `Proof.run`, which holds it as `RawText` for the phone-only engine.
/// Nothing reaches the cloud until `confirmProof(send: true)` — and then only the sealed claims the user left ticked.
extension AirlockSession {
    var proofEnabled: Bool { services.config.bool("feature_proof") }

    private func proofDeps() -> ProofDeps {
        ProofDeps(
            phone: services.engines.phone, search: services.engines.search, patterns: services.patterns, vault: vault, prompts: services.prompts,
            config: services.config, online: services.online(), ledger: ledger, threadId: proofThread, autoConfirm: false)
    }

    /// Scans and seals on this device, then stops at the confirm step (FX-06).
    func startProof(_ raw: String) async {
        let text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return }
        let state = ProofState(raw: text, stage: .scanning, startedAt: Date())
        let runID = state.id
        proofThread = "proof-\(UUID().uuidString)"
        proof = state
        section = .proof
        let result = await Proof.run(RawText(text, source: .paste), deps: proofDeps()) { [weak self] stage in
            Task { @MainActor in
                guard let self, self.proof?.id == runID, self.proof?.result == nil, stage != .done else { return }
                self.proof?.stage = stage
            }
        }
        guard proof?.id == runID else { return }
        proof?.result = result
        proof?.stage = .done
        Self.log.notice("Proof scan done: \(result.mode.rawValue, privacy: .public), \(result.flags.count, privacy: .public) flags")
    }

    /// The confirm step's two buttons. `keep` is the set of claims (original wording) left ticked.
    func confirmProof(send: Bool, keep: Set<String>? = nil) async {
        guard let p = proof, let prior = p.result, prior.mode == .awaitingConfirm else { return }
        let runID = p.id
        if send {
            proof?.stage = .checking
            proof?.result = nil
        }
        let result = await Proof.resume(prior, deps: proofDeps(), send: send, keep: keep)
        guard proof?.id == runID else { return }
        proof?.result = result
        proof?.stage = .done
        if send { await syncReceipts() }
        Self.log.notice("Proof finished: \(result.mode.rawValue, privacy: .public)")
    }

    /// Back to the empty Proof screen (the previous check is discarded, not stored).
    func resetProof() {
        proof = nil
    }

    /// Opens Proof, optionally starting a check of text pasted on Ask.
    func openProof(_ text: String? = nil) {
        section = .proof
        if let text, !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { Task { await startProof(text) } }
    }

    /// The family warning, built from fixed phrases only.
    var proofShareText: String? {
        guard let r = proof?.result else { return nil }
        return Proof.shareWarning(verdict: r.verdict, flags: r.flags, senderType: r.senderType)
    }
}
