import AirlockCore
import AirlockDetect
import Foundation

/// Preview fixtures: an in-memory session on demo engines with fictional data only.
@MainActor
enum PreviewSession {
    enum Scenario { case empty, seeded, review, rulesOnly, thread, ledger, guess, scrub, proofConfirm, proofVerdict }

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
