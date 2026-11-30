import AirlockCore
import AirlockDetect
import AirlockSeal
import Foundation

/// Preview fixtures: an in-memory session on demo engines with fictional data only.
@MainActor
enum PreviewSession {
    enum Scenario { case empty, seeded, review, modelReading, rulesOnly, thread, ledger, guess, scrub, proofConfirm, proofVerdict }

    static let vault = [
        VaultEntry(id: "v-me", canonical: "Maya Chen", aliases: ["Maya"], category: .person, roleHint: "me", isUser: true),
        VaultEntry(id: "v-raj", canonical: "Raj Patel", aliases: ["Raj"], category: .person, roleHint: "my landlord"),
    ]

    static func make(scenario: Scenario = .empty) -> AirlockSession {
        let defaults = UserDefaults(suiteName: "airlock.preview.\(UUID().uuidString)") ?? .standard
        // Rules only: the on-device model isn't available, so Review asks the user to confirm they read the text.
        let session = AirlockSession(services: .preview(phone: scenario == .rulesOnly ? .appleIntelligenceNotEnabled : .available), defaults: defaults)
        session.setPrefs { $0.onboarded = scenario != .empty }
        Task {
            await session.load()
            guard scenario != .empty else { return }
            await session.saveVault(vault)
            switch scenario {
            case .review, .rulesOnly: await session.startReview(AirlockSession.sample, task: .reply)
            case .modelReading:
                // The rules-only draft Review shows while the on-device model is still reading (FX-02).
                let pipeline = SealPipeline(
                    phone: session.services.engines.phone, patterns: session.services.patterns, vault: vault,
                    prompts: session.services.prompts, settings: SealSettings(config: session.services.config))
                let box = DraftBox()
                _ = await pipeline.runStaged(RawText(AirlockSession.sample, source: .paste)) { p in
                    if case .rulesDraft(let draft) = p { box.set(draft) }
                }
                var state = ReviewState(raw: AirlockSession.sample, task: .reply, threadID: nil, progress: .detecting(section: 1, of: 2), startedAt: Date().addingTimeInterval(-7))
                state.result = box.value
                session.showReviewForPreview(state)
            case .thread, .ledger:
                await session.startReview(AirlockSession.sample, task: .reply)
                await session.send()
                await session.startReview("Raj says he can only come next Tuesday. Is that reasonable?", task: .help, threadID: session.threads.first?.id)
                await session.send()
                if scenario == .ledger { await session.verifyChain() }
            case .guess:
                await session.startReview(AirlockSession.sample, task: .reply)
                await session.send()
                if let id = session.threads.first?.id { await session.inferGuesses(id) }
            case .scrub:
                await session.startReview(AirlockSession.sample, task: .reply)
                await session.copySealedVersion()
                if let id = session.threads.first?.id { await session.restorePasted(id, text: AirlockSession.samplePasted) }
            case .proofConfirm: await session.startProof(ProofSamples.all[0].message)
            case .proofVerdict:
                await session.startProof(ProofSamples.all[0].message)
                await session.confirmProof(send: true)
            default: break
            }
        }
        return session
    }
}

/// Holds the rules-only draft captured from the progress callback (previews only).
private final class DraftBox: @unchecked Sendable {
    private let lock = NSLock()
    private var draft: SealResult?
    func set(_ r: SealResult) { lock.withLock { draft = r } }
    var value: SealResult? { lock.withLock { draft } }
}
