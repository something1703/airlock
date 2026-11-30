import AirlockCore
import AirlockDetect
import AirlockLedger
import AirlockPrompts
import AirlockSeal
import Foundation

// Proof mode, part 3 — "Is this a scam?" (the native port of `runProof` / `continueProof` in web/src/engine/proof.ts).
//
//   raw message ─► TacticScanner (pattern rules + `tactics.v1`, phone only) ─► red flags + raw claims
//               ─► SealPipeline (Strict) ─► EgressGate.seal ─► SealedText ─► STOP: the user sees the sealed claims
//               ─► (only if the user agrees) SearchGroundedEngine ─► restore ─► verdict card

/// A claim after sealing. `sealed` is nil when the gate blocked it: that claim stays on the device.
public struct SealedClaim: Sendable, Hashable {
    public let claim: String
    public let sealed: SealedText?
}

/// What happened to one claim.
public enum ClaimOutcome: Sendable, Hashable {
    case checked(claim: String, sealed: SealedText, finding: ClaimFinding, receiptID: String?)
    /// The gate blocked it: the claim still looked private, so it stayed on this device.
    case kept(claim: String)
    case failed(claim: String, sealed: SealedText, error: EngineError)
    /// Sealed, but not sent (offline, no cloud, not confirmed, or the user unticked it).
    case notSent(claim: String, sealed: SealedText)

    public var claim: String {
        switch self {
        case .checked(let c, _, _, _), .kept(let c), .failed(let c, _, _), .notSent(let c, _): c
        }
    }

    public var sealed: SealedText? {
        switch self {
        case .checked(_, let s, _, _), .failed(_, let s, _), .notSent(_, let s): s
        case .kept: nil
        }
    }

    public var finding: ClaimFinding? { if case .checked(_, _, let f, _) = self { f } else { nil } }
}

public enum ProofVerdict: String, Sendable, Hashable { case likelyScam, unsure, looksLegit }

public enum ProofMode: String, Sendable, Hashable {
    /// At least one claim was checked against the web.
    case checked
    case offline
    /// The on-device model is unavailable or failed — rules only, nothing sent (INV-9).
    case onDeviceUnavailable
    case noClaims
    /// Every claim still looked private after sealing — nothing sent.
    case allKept
    case cloudFailed
    /// No cloud engine (no Firebase config) or Proof switched off in Remote Config.
    case noCloud
    /// Sealed claims are ready; nothing is sent until the user confirms (FX-06). Continue with `Proof.resume`.
    case awaitingConfirm
    /// The user chose not to check on the web.
    case keptOnDevice
}

public enum ProofStage: String, Sendable, Hashable { case scanning, sealing, checking, done }

/// Everything the verdict card needs. Lives in memory only: never stored, never synced.
public struct ProofResult: Sendable {
    /// The sealed claims and context `Proof.resume` needs while `awaitingConfirm`. Local only.
    public struct Pending: Sendable, Hashable {
        public let claims: [SealedClaim]
        public let tactics: [TacticID]
        public let sealLatency: Duration
    }

    public let mode: ProofMode
    public let verdict: ProofVerdict
    public let score: Int
    public let flags: [TacticFlag]
    public let senderType: SenderType
    public let claims: [ClaimOutcome]
    /// Placeholder → real value for the claims (local only, used to restore answers).
    public let entities: EntityMap
    /// The cloud error behind `cloudFailed` (a code, never content).
    public let cloudError: EngineError?
    public let elapsed: Duration
    public let pending: Pending?
}

/// What a Proof run may use.
public struct ProofDeps: Sendable {
    public var phone: any PhoneOnlyEngine
    /// nil when there is no cloud (no Firebase config).
    public var search: (any SearchGroundedEngine)?
    public var patterns: PatternDetector
    public var vault: [VaultEntry]
    public var prompts: PromptLibrary
    public var config: AppConfig
    public var online: Bool
    /// Each claim that reaches Gemini gets a receipt in the local chain.
    public var ledger: ReceiptLedger?
    public var threadId: String
    /// FX-06: only when true does `Proof.run` go on to the web check by itself (tests). The app leaves it false:
    /// the run stops at `awaitingConfirm` and the claims are sent with `Proof.resume` once the user agrees.
    public var autoConfirm: Bool

    public init(
        phone: any PhoneOnlyEngine, search: (any SearchGroundedEngine)?, patterns: PatternDetector, vault: [VaultEntry], prompts: PromptLibrary,
        config: AppConfig, online: Bool = true, ledger: ReceiptLedger? = nil, threadId: String = "proof", autoConfirm: Bool = false
    ) {
        self.phone = phone
        self.search = search
        self.patterns = patterns
        self.vault = vault
        self.prompts = prompts
        self.config = config
        self.online = online
        self.ledger = ledger
        self.threadId = threadId
        self.autoConfirm = autoConfirm
    }
}

/// The whole Proof flow.
///
/// Guarantees:
/// - The raw message only ever reaches the `PhoneOnlyEngine` (INV-1, INV-3).
/// - A claim reaches the cloud only as `SealedText` that passed `EgressGate.seal` on its own (INV-2), with
///   fixed-vocabulary context (tactic names, a sender type) — never user text.
/// - **Nothing is sent before the user confirms** (FX-06): `run` stops at `.awaitingConfirm` unless `autoConfirm`;
///   `resume(send: false)` sends nothing; unticked claims are never sent.
/// - Without the on-device model, the card is built from the pattern rules only and nothing is sent (INV-9).
/// - Every claim sent gets a receipt; a Model Armor block gets one too.
public enum Proof {
    /// At or above this, the red flags alone make a message look like a scam.
    public static let strongScore = 5

    /// Sum of the strongest flag per tactic.
    public static func score(_ flags: [TacticFlag]) -> Int {
        var best: [TacticID: Int] = [:]
        for f in flags { best[f.tactic] = max(best[f.tactic] ?? 0, f.weight) }
        return best.values.reduce(0, +)
    }

    /// Combines on-device red flags with the web check. Never "Looks legitimate" without a web check, and never
    /// over strong red flags. Copy built on this must still say Airlock can't be sure.
    public static func verdict(flags: [TacticFlag], findings: [ClaimVerdict]) -> ProofVerdict {
        let s = score(flags)
        if findings.isEmpty { return s >= strongScore ? .likelyScam : .unsure }
        if findings.contains(.likelyScam) { return .likelyScam }
        let allLegit = findings.allSatisfy { $0 == .likelyLegit }
        if s >= strongScore { return allLegit ? .unsure : .likelyScam }
        if allLegit { return .looksLegit }
        if s == 0 && findings.contains(.likelyLegit) { return .looksLegit }
        return .unsure
    }

    private static let placeholder = Rx(#"\[\[([A-Z]+_(?:\d+|ME))\]\]"#, caseInsensitive: false)
    private static let newlines = Rx(#"\n+"#)

    /// Seals the claims on the device: the full pipeline (Strict) over all claims at once, plus every Vault name
    /// and rule-detected detail from the *whole message* protected wherever it reappears; then each claim line goes
    /// through `EgressGate.seal` on its own. A claim the gate blocks stays on the device (`sealed == nil`).
    /// Returns nil if the on-device model couldn't read the claims (INV-9: nothing is sent).
    public static func sealClaims(
        message: RawText, claims: [String], phone: any PhoneOnlyEngine, patterns: PatternDetector, vault: [VaultEntry], prompts: PromptLibrary,
        config: AppConfig
    ) async -> (claims: [SealedClaim], entities: EntityMap)? {
        let settings = SealSettings(config: config, dial: .strict, taskSummary: "checking whether a message they received is a scam")
        let pipeline = SealPipeline(phone: phone, patterns: patterns, vault: vault, prompts: prompts, settings: settings)
        var result = await pipeline.run(RawText(claims.joined(separator: "\n"), source: .paste))
        let unread = result.reasons.contains {
            switch $0 {
            case .phoneUnavailable, .llmFailed, .refused: true
            default: false
            }
        }
        if unread { return nil }
        // Details found anywhere in the message (Vault names, contacts, IDs, codes, addresses) stay sealed in the claims too.
        let raw = message.value
        let fromMessage = (VaultMatcher(entries: vault).detect(in: raw) + patterns.detect(in: raw)).filter { $0.category != .date && $0.category != .quasi }
        var overrides: [PlaceholderID: UserOverride] = [:]
        for c in fromMessage where FoldedSearch.contains(c.text, in: result.normalised.text) {
            if let out = await pipeline.protect(result, phrase: c.text, as: c.category, overrides: overrides, acceptedRisks: result.acceptedRisks) {
                result = out.result
                overrides = out.overrides
            }
        }
        let gate = EgressGate(patterns: patterns, vault: vault)
        let draft = result.draft
        let lines = draft.text.components(separatedBy: "\n")
        let units: [(claim: String, text: String)] =
            lines.count == claims.count
            ? zip(claims, lines).map { ($0, JSText.trim($1)) }
            : [(claims.joined(separator: " "), JSText.trim(newlines.replacing(in: draft.text, with: " ")))]
        let sealed = units.map { unit -> SealedClaim in
            let ns = unit.text as NSString
            let used = Set(placeholder.matches(in: unit.text).map { ns.substring(with: $0.range(at: 1)) })
            let line = SealDraft(
                storedText: unit.text, legend: draft.legend.filter { used.contains($0.placeholder.description) }, entities: draft.entities,
                revealedVaultIDs: draft.revealedVaultIDs, keptValues: draft.keptValues)
            return SealedClaim(claim: unit.claim, sealed: try? gate.seal(line))
        }
        return (sealed, draft.entities)
    }

    /// Scans and seals on the device, then stops for the user's decision (or goes on, with `autoConfirm`).
    public static func run(_ raw: RawText, deps: ProofDeps, onStage: @escaping @Sendable (ProofStage) -> Void = { _ in }) async -> ProofResult {
        let clock = ContinuousClock()
        let start = clock.now
        let message = RawText(JSText.trim(Normaliser.normalise(raw.value).text), source: raw.source)
        onStage(.scanning)
        let scan = await TacticScanner(phone: deps.phone, prompts: deps.prompts).scan(message)
        var seenTactics: Set<TacticID> = []
        let tactics = scan.flags.map(\.tactic).filter { seenTactics.insert($0).inserted }
        func done(
            _ mode: ProofMode, _ claims: [ClaimOutcome], entities: EntityMap = EntityMap(), cloudError: EngineError? = nil,
            pending: ProofResult.Pending? = nil
        ) -> ProofResult {
            onStage(.done)
            return ProofResult(
                mode: mode, verdict: verdict(flags: scan.flags, findings: claims.compactMap { $0.finding?.verdict }), score: score(scan.flags),
                flags: scan.flags, senderType: scan.senderType, claims: claims, entities: entities, cloudError: cloudError,
                elapsed: clock.now - start, pending: pending)
        }
        guard scan.modelStatus == .ok else { return done(.onDeviceUnavailable, []) }
        guard !scan.claims.isEmpty else { return done(.noClaims, []) }

        onStage(.sealing)
        guard
            let sealed = await sealClaims(
                message: message, claims: scan.claims, phone: deps.phone, patterns: deps.patterns, vault: deps.vault, prompts: deps.prompts,
                config: deps.config)
        else { return done(.onDeviceUnavailable, []) }
        let entities = sealed.entities
        let unsent = notSent(sealed.claims)
        guard sealed.claims.contains(where: { $0.sealed != nil }) else { return done(.allKept, unsent, entities: entities) }
        guard deps.search != nil, deps.config.bool("feature_proof") else { return done(.noCloud, unsent, entities: entities) }
        guard deps.online else { return done(.offline, unsent, entities: entities) }

        let pending = ProofResult.Pending(claims: sealed.claims, tactics: tactics, sealLatency: clock.now - start)
        guard deps.autoConfirm else { return done(.awaitingConfirm, unsent, entities: entities, pending: pending) }
        onStage(.checking)
        let checked = await check(pending.claims, tactics: tactics, senderType: scan.senderType, entities: entities, sealLatency: pending.sealLatency, deps: deps)
        return done(checked.mode, checked.outcomes, entities: entities, cloudError: checked.cloudError)
    }

    /// FX-06 — the second half, run only after the user has seen the sealed claims and decided. `keep` lists the
    /// claims (by their original text) the user wants checked; the rest stay on the device. With `send: false`
    /// nothing is sent at all.
    public static func resume(
        _ prior: ProofResult, deps: ProofDeps, send: Bool, keep: Set<String>? = nil, onStage: @escaping @Sendable (ProofStage) -> Void = { _ in }
    ) async -> ProofResult {
        guard prior.mode == .awaitingConfirm, let pending = prior.pending else { return prior }
        let clock = ContinuousClock()
        let start = clock.now
        func finish(_ mode: ProofMode, _ claims: [ClaimOutcome], cloudError: EngineError? = nil) -> ProofResult {
            onStage(.done)
            return ProofResult(
                mode: mode, verdict: verdict(flags: prior.flags, findings: claims.compactMap { $0.finding?.verdict }), score: prior.score,
                flags: prior.flags, senderType: prior.senderType, claims: claims, entities: prior.entities, cloudError: cloudError,
                elapsed: prior.elapsed + (clock.now - start), pending: nil)
        }
        let unsent = notSent(pending.claims)
        let chosen = pending.claims.map { c in keep.map { $0.contains(c.claim) } ?? true ? c : SealedClaim(claim: c.claim, sealed: nil) }
        guard send, chosen.contains(where: { $0.sealed != nil }) else { return finish(.keptOnDevice, unsent) }
        guard deps.search != nil else { return finish(.noCloud, unsent) }
        guard deps.online else { return finish(.offline, unsent) }
        onStage(.checking)
        let checked = await check(
            chosen, tactics: pending.tactics, senderType: prior.senderType, entities: prior.entities, sealLatency: pending.sealLatency, deps: deps)
        // A claim the user unticked was sealed and is still here: show it as "not checked", not as blocked by the gate.
        let outcomes = zip(checked.outcomes, pending.claims).map { outcome, original -> ClaimOutcome in
            if case .kept = outcome, let s = original.sealed { return .notSent(claim: original.claim, sealed: s) }
            return outcome
        }
        return finish(checked.mode, outcomes, cloudError: checked.cloudError)
    }

    private static func notSent(_ claims: [SealedClaim]) -> [ClaimOutcome] {
        claims.map { c in c.sealed.map { .notSent(claim: c.claim, sealed: $0) } ?? .kept(claim: c.claim) }
    }

    private static func check(
        _ claims: [SealedClaim], tactics: [TacticID], senderType: SenderType, entities: EntityMap, sealLatency: Duration, deps: ProofDeps
    ) async -> (mode: ProofMode, outcomes: [ClaimOutcome], cloudError: EngineError?) {
        guard let engine = deps.search, let task = try? ClaimCheck.task(prompts: deps.prompts, tactics: tactics, senderType: senderType) else {
            return (.cloudFailed, notSent(claims), .other(code: "prompt"))
        }
        let clock = ContinuousClock()
        // One grounded call per sealed claim, side by side; receipts are appended afterwards in claim order.
        let answers = await withTaskGroup(of: (Int, Result<GroundedResult, EngineError>, Duration).self) { group in
            for (i, c) in claims.enumerated() {
                guard let sealed = c.sealed else { continue }
                group.addTask {
                    let start = clock.now
                    do throws(EngineError) {
                        return (i, .success(try await engine.respond(sealed, task: task)), clock.now - start)
                    } catch {
                        return (i, .failure(error), clock.now - start)
                    }
                }
            }
            var byIndex: [Int: (Result<GroundedResult, EngineError>, Duration)] = [:]
            for await (i, r, d) in group { byIndex[i] = (r, d) }
            return byIndex
        }
        let armor: Receipt.ArmorStatus = deps.config.bool("armor_expected") ? .pass : .notConfigured
        var outcomes: [ClaimOutcome] = []
        for (i, c) in claims.enumerated() {
            guard let sealed = c.sealed, let (answer, took) = answers[i] else {
                outcomes.append(.kept(claim: c.claim))
                continue
            }
            switch answer {
            case .success(let g):
                let receipt = await deps.ledger?.append(
                    sealed: sealed, threadId: deps.threadId, route: .cloudOnly, modelVersion: g.result.modelVersion, armor: armor,
                    sealLatency: sealLatency, networkLatency: g.result.latency)
                outcomes.append(.checked(claim: c.claim, sealed: sealed, finding: ClaimCheck.finding(g, entities: entities), receiptID: receipt?.id))
            case .failure(let error):
                if error == .armorBlocked {
                    await deps.ledger?.append(
                        sealed: sealed, threadId: deps.threadId, route: .cloudOnly, modelVersion: "blocked", armor: .blocked, sealLatency: sealLatency,
                        networkLatency: took)
                }
                outcomes.append(.failed(claim: c.claim, sealed: sealed, error: error))
            }
        }
        if outcomes.contains(where: { $0.finding != nil }) { return (.checked, outcomes, nil) }
        let errors = outcomes.compactMap { o -> EngineError? in if case .failed(_, _, let e) = o { e } else { nil } }
        if errors.contains(.offline) { return (.offline, outcomes, nil) }
        return (.cloudFailed, outcomes, errors.first ?? .other(code: "none"))
    }

    /// A friendly heads-up for family, built only from fixed phrases (tactics and sender type) — no names, links,
    /// numbers or quotes from the message, and none of Gemini's grounded text. nil for "Looks legitimate".
    public static func shareWarning(verdict: ProofVerdict, flags: [TacticFlag], senderType: SenderType) -> String? {
        guard verdict != .looksLegit else { return nil }
        let kind = verdict == .likelyScam ? "a message that looks like a scam" : "a suspicious message"
        let from = senderType == .unknown ? "" : " It claimed to be from \(senderType.rawValue)."
        var seen: Set<TacticID> = []
        let phrases = flags.map(\.tactic).filter { seen.insert($0).inserted }.map(\.sharePhrase)
        let list: String
        switch phrases.count {
        case 0: list = ""
        case 1: list = " It \(phrases[0])."
        default: list = " It \(phrases.dropLast().joined(separator: ", ")) and \(phrases[phrases.count - 1])."
        }
        return
            "Heads up: I got \(kind).\(from)\(list) If you get one like it, don't reply, click links or share codes. Contact the organisation using a number from their official website, not the message."
    }
}
