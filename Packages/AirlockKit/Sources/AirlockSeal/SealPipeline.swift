import AirlockCore
import AirlockDetect
import AirlockPrompts
import Foundation
import OSLog

/// Settings for one seal run (from `AppConfig` + Settings).
public struct SealSettings: Sendable, Hashable {
    public var dial: DialPreset
    public var policy: PolicySettings
    public var nlTaggerEnabled: Bool
    public var chunkTokens: Int
    /// Max on-device `gen.v1` rewrites per run (latency budget).
    public var maxRewrites: Int
    /// What the user wants help with, for `gen.v1` ("keep what matters for this task").
    public var taskSummary: String
    public var today: Date
    /// Remote Config `redteam_enabled` / `redteam_rounds`.
    public var redTeamEnabled: Bool
    public var redTeamRounds: Int
    /// `detect.v1` (JSON) or `detect.v2` (one line per detail, model-written "general" phrases, rule hits masked).
    public var detectPromptID: String

    public init(
        dial: DialPreset = .balanced, policy: PolicySettings = PolicySettings(), nlTaggerEnabled: Bool = true,
        chunkTokens: Int = 1_400, maxRewrites: Int = 6, taskSummary: String = "getting help with this message", today: Date = Date(),
        redTeamEnabled: Bool = true, redTeamRounds: Int = 2, detectPromptID: String = LLMDetector.detectV1
    ) {
        self.detectPromptID = detectPromptID
        self.redTeamEnabled = redTeamEnabled
        self.redTeamRounds = redTeamRounds
        self.dial = dial
        self.policy = policy
        self.nlTaggerEnabled = nlTaggerEnabled
        self.chunkTokens = chunkTokens
        self.maxRewrites = maxRewrites
        self.taskSummary = taskSummary
        self.today = today
    }

    public init(
        config: AppConfig, dial: DialPreset? = nil, policy: PolicySettings = PolicySettings(),
        taskSummary: String = "getting help with this message"
    ) {
        self.init(
            dial: dial ?? config.dialDefault, policy: policy, nlTaggerEnabled: config.nlTaggerEnabled,
            chunkTokens: config.detectChunkTokens,
            taskSummary: taskSummary, redTeamEnabled: config.redTeamEnabled, redTeamRounds: config.redTeamRounds,
            detectPromptID: config.detectPromptID)
    }
}

/// Why the user must (or should) look at the Review screen.
public enum ReviewReason: Sendable, Hashable {
    /// Apple's model is unavailable — rules only (INV-9). Always forces review.
    case phoneUnavailable(PhoneAvailability)
    /// Sections the model couldn't read (UI highlights them).
    case llmFailed(chunks: [Int])
    /// Sections Apple's guardrails declined (UI: "please review that section yourself").
    case refused(chunks: [Int])
    /// The model named a person, organisation or place that isn't in the text, or gave a name an unusable
    /// label (FX-05). Always forces review: something it noticed may not be protected.
    case modelUnclear(count: Int)
    case lowConfidence
    case ambiguous
    case secretsFound
    /// Red-team found things a reader could still guess, not yet resolved (Risk cards).
    case risks(count: Int)
    /// The on-device red-team check couldn't run — review everything ("red-team unavailable").
    case redTeamUnavailable
}

/// Progress for the inline "Reading on your iPhone · section 2 of 3" line.
///
/// Equality and hashing of `rulesDraft` look at its draft text only (a `SealResult` is not `Hashable`).
public enum SealProgress: Sendable, Hashable {
    /// FX-02: Vault and rule hits, before any model call (local only).
    case rulesReady(RulesPreview)
    /// FX-02, staged runs only (`runStaged`): a full draft from the Vault and the rules alone, so Review can open while
    /// the on-device model reads. Its `modelPending` is true: it is never sendable and is replaced by the real result.
    /// Callers that ignore this case are unaffected.
    case rulesDraft(SealResult)
    case detecting(section: Int, of: Int)
    case generalising
    /// "Checking what someone could still guess…"
    case checkingRisks
    case done

    public static func == (a: SealProgress, b: SealProgress) -> Bool {
        switch (a, b) {
        case (.rulesReady(let x), .rulesReady(let y)): x == y
        case (.rulesDraft(let x), .rulesDraft(let y)): x.draft.text == y.draft.text && x.modelPending == y.modelPending
        case (.detecting(let x, let n), .detecting(let y, let m)): x == y && n == m
        case (.generalising, .generalising), (.checkingRisks, .checkingRisks), (.done, .done): true
        default: false
        }
    }

    public func hash(into h: inout Hasher) {
        switch self {
        case .rulesReady(let x): h.combine(0); h.combine(x)
        case .rulesDraft(let x): h.combine(1); h.combine(x.draft.text)
        case .detecting(let x, let n): h.combine(2); h.combine(x); h.combine(n)
        case .generalising: h.combine(3)
        case .checkingRisks: h.combine(4)
        case .done: h.combine(5)
        }
    }
}

/// Everything Review needs.
public struct SealResult: Sendable {
    public let normalised: NormalisedText
    public let merge: MergeResult
    public let draft: SealDraft
    public let reasons: [ReviewReason]
    /// True when the Review screen must be shown before anything can be sent.
    public let requiresReview: Bool
    public let detection: LLMDetectionReport
    public let rewrites: [PlaceholderID: String]
    public let sealDuration: Duration
    /// Where the seal's time went (FX-02); numbers only.
    public let timings: SealTimings
    /// Every risk the red-team raised (Risk cards).
    public let risks: [Risk]
    /// Risks whose suggestion is in the draft (applied by default in Balanced and Strict, or accepted in Review).
    public let acceptedRisks: [Risk]
    public let redTeamUnavailable: Bool
    /// Every detection that went into `merge` (what "Protect this" re-merges with the user's mark added).
    public let candidates: [Candidate]
    /// Staged mode: the red-team check is still running; sending must wait (FX-02).
    public var redTeamPending = false
    /// FX-02: a draft from the Vault and rules alone, shown while the on-device model is still reading. Never sendable
    /// (the session refuses send, copy, toggles and "Protect this"); replaced by the full result when it arrives.
    public var modelPending = false

    /// Risks still shown as pending cards.
    public var pendingRisks: [Risk] {
        let accepted = Set(acceptedRisks.map(\.id))
        return risks.filter { !accepted.contains($0.id) }
    }
}

/// Stages 1–6: raw text → sealed draft, entirely on device (`docs/03-PRIVACY-ENGINE.md` §1).
///
/// Guarantees:
/// - Holds **only a `PhoneOnlyEngine`** — there is no cloud engine to call, by construction (INV-1, INV-3).
/// - INV-9: if Apple's model is unavailable or fails, detection falls back to Vault + patterns
///   (+ NL tagger) and `requiresReview` is true. It never falls back to the cloud.
/// - The draft still has to pass `EgressGate.seal` before anything can leave.
public actor SealPipeline {
    private let phone: any PhoneOnlyEngine
    private let patterns: PatternDetector
    private let vault: [VaultEntry]
    private let prompts: PromptLibrary
    private let settings: SealSettings

    public init(phone: any PhoneOnlyEngine, patterns: PatternDetector, vault: [VaultEntry], prompts: PromptLibrary, settings: SealSettings)
    {
        self.phone = phone
        self.patterns = patterns
        self.vault = vault
        self.prompts = prompts
        self.settings = settings
    }

    public func run(
        _ raw: RawText, existing: EntityMap = EntityMap(), overrides: [PlaceholderID: UserOverride] = [:],
        progress: @escaping @Sendable (SealProgress) -> Void = { _ in }
    ) async -> SealResult {
        await prepare(raw, existing: existing, overrides: overrides, staged: false, progress: progress).result
    }

    /// Like `run`, but returns the draft as soon as it is sealed (`redTeamPending == true`) and the full result via
    /// `later`: the draft with the red-team's rewrites applied (`acceptedRisks`), plus cards for risks it had no rewrite for.
    /// Nothing may be sent while `redTeamPending` is true. `later` is nil when there is no red-team check to wait for.
    public func runStaged(
        _ raw: RawText, existing: EntityMap = EntityMap(), overrides: [PlaceholderID: UserOverride] = [:],
        progress: @escaping @Sendable (SealProgress) -> Void = { _ in }
    ) async -> (result: SealResult, later: Task<SealResult, Never>?) {
        await prepare(raw, existing: existing, overrides: overrides, staged: true, progress: progress)
    }

    private func prepare(
        _ raw: RawText, existing: EntityMap, overrides: [PlaceholderID: UserOverride], staged: Bool,
        progress: @escaping @Sendable (SealProgress) -> Void
    ) async -> (result: SealResult, later: Task<SealResult, Never>?) {
        let clock = ContinuousClock()
        let start = clock.now
        let meter = CallMeter(phone, start: start)
        var timings = SealTimings()
        let normalised = Normaliser.normalise(String(raw.value.prefix(Normaliser.maxInputUTF16)))
        let text = normalised.text

        // D1–D3 (deterministic), then D4 on device.
        var candidates = VaultMatcher(entries: vault).detect(in: text) + patterns.detect(in: text)
        // A contact, ID or secret the rules found, written again in another spelling, is the same detail (FX-09).
        candidates += Mentions.expandValues(in: text, candidates: candidates)
        if settings.nlTaggerEnabled { candidates += NLDetector.detect(in: text) }
        let rulesDone = clock.now
        timings.rules = rulesDone - start
        progress(.rulesReady(RulesPreview(text: text, candidates: candidates)))
        if staged {
            // Open Review now with what the Vault and the rules found. The person can read it while the model works; nothing
            // can be sent or edited until the full result replaces it (`modelPending`). Rules only, so no model call here.
            let ruleCandidates = candidates + Mentions.expandNames(in: text, candidates: candidates, existing: existing)
            let ruleMerge = Merger.merge(ruleCandidates, in: text, existing: existing, vault: vault)
            let rulePolicy = PolicyEngine(dial: settings.dial, settings: settings.policy)
            let ruleDraft = Sealer(policy: rulePolicy, patterns: patterns, today: settings.today).draft(
                normalised, merge: ruleMerge, overrides: overrides, rewrites: [:])
            var early = timings
            early.total = rulesDone - start
            progress(
                .rulesDraft(
                    SealResult(
                        normalised: normalised, merge: ruleMerge, draft: ruleDraft, reasons: [], requiresReview: true,
                        detection: LLMDetectionReport(), rewrites: [:], sealDuration: early.total, timings: early, risks: [],
                        acceptedRisks: [], redTeamUnavailable: false, candidates: ruleCandidates, modelPending: true)))
        }
        let detector = LLMDetector(
            engine: meter, prompts: prompts, budgetTokens: settings.chunkTokens, promptID: settings.detectPromptID, masks: candidates)
        let report = await detector.detect(in: text) { section, total in progress(.detecting(section: section, of: total)) }
        timings.detect = clock.now - rulesDone
        timings.detectCalls = await meter.calls("detect")
        timings.repairCalls = await meter.calls("detect-repair")
        candidates += report.candidates
        // A detected name's words on their own, in any letter case, are the same entity (FX-03).
        candidates += Mentions.expandNames(in: text, candidates: candidates, existing: existing)

        let merge = Merger.merge(candidates, in: text, existing: existing, vault: vault)
        let policy = PolicyEngine(dial: settings.dial, settings: settings.policy)

        // On-device rewrites for generalised entities (validated by the Sealer; ladder default otherwise).
        var rewrites: [PlaceholderID: String] = [:]
        if report.unavailable == nil {
            let targets = Set(merge.mentions.map(\.entityID)).compactMap { merge.entities[$0] }
                .filter { if case .generalise = policy.action(for: $0, override: overrides[$0.id]) { true } else { false } }
                .sorted { $0.id < $1.id }
                .prefix(settings.maxRewrites)
            if !targets.isEmpty { progress(.generalising) }
            let genStart = clock.now
            let callsBefore = await meter.calls()
            for e in targets {
                guard case .generalise(let level) = policy.action(for: e, override: overrides[e.id]),
                    let mention = merge.mentions.first(where: { $0.entityID == e.id })
                else { continue }
                // detect.v2 already asked the model for a short phrase: use it if it fits the sentence, else the Sealer falls
                // back to the fixed phrase. gen.v1 is only for details the model gave none for (Vault and rule hits, or v1).
                if let given = Self.modelGeneral(report, e) {
                    if Generaliser.plausibleGeneral(given, replacing: mention.text) {
                        rewrites[e.id] = given.trimmingCharacters(in: .whitespacesAndNewlines)
                    }
                    continue
                }
                if let r = await rewrite(e, mention: mention, level: level, in: text, using: meter) { rewrites[e.id] = r }
            }
            timings.generalise = clock.now - genStart
            timings.generaliseCalls = await meter.calls() - callsBefore
        }

        var draft = Sealer(policy: policy, patterns: patterns, today: settings.today).draft(
            normalised, merge: merge, overrides: overrides, rewrites: rewrites)

        // Stage 7 — red-team (phone-only). Balanced and Strict apply its rewrites; Review lists each with Undo (FX-07).
        var risks: [Risk] = []
        var accepted: [Risk] = []
        var redTeamUnavailable = false
        if settings.redTeamEnabled, policy.redTeamMode != .off {
            if report.unavailable == nil {
                progress(.checkingRisks)
                let redStart = clock.now
                let callsBefore = await meter.calls()
                if staged {
                    // The user can start reading now; the red-team's rewrites and cards arrive later.
                    var early = timings
                    early.total = clock.now - start
                    early.firstModelOutput = await meter.firstModelOutput
                    Self.log(early)
                    let first = Self.finalised(
                        SealResult(
                            normalised: normalised, merge: merge, draft: draft, reasons: [], requiresReview: false, detection: report,
                            rewrites: rewrites, sealDuration: early.total, timings: early, risks: [], acceptedRisks: [],
                            redTeamUnavailable: false, candidates: candidates, redTeamPending: true),
                        mode: policy.reviewMode)
                    let (sealed, mode, rounds, summary, reviewMode) = (draft, policy.redTeamMode, settings.redTeamRounds, settings.taskSummary, policy.reviewMode)
                    let (prompts, patterns, detected) = (self.prompts, self.patterns, candidates)
                    let later = Task {
                        let rt = await RedTeam(phone: meter, prompts: prompts, patterns: patterns)
                            .run(sealed, mode: mode, maxRounds: rounds, taskSummary: summary)
                        var t = early
                        t.redTeam = clock.now - redStart
                        t.redTeamCalls = await meter.calls() - callsBefore
                        return Self.finalised(
                            SealResult(
                                normalised: normalised, merge: merge, draft: rt.draft, reasons: [], requiresReview: false, detection: report,
                                rewrites: rewrites, sealDuration: early.total, timings: t, risks: rt.risks, acceptedRisks: rt.applied,
                                redTeamUnavailable: rt.unavailable, candidates: detected, redTeamPending: false),
                            mode: reviewMode)
                    }
                    return (first, later)
                }
                let rt = await RedTeam(phone: meter, prompts: prompts, patterns: patterns)
                    .run(draft, mode: policy.redTeamMode, maxRounds: settings.redTeamRounds, taskSummary: settings.taskSummary)
                timings.redTeam = clock.now - redStart
                timings.redTeamCalls = await meter.calls() - callsBefore
                risks = rt.risks
                accepted = rt.applied
                draft = rt.draft
                redTeamUnavailable = rt.unavailable
            } else {
                redTeamUnavailable = true
            }
        }

        let sealDuration = clock.now - start
        timings.total = sealDuration
        timings.firstModelOutput = await meter.firstModelOutput
        Self.log(timings)
        var result = SealResult(
            normalised: normalised, merge: merge, draft: draft, reasons: [], requiresReview: false, detection: report, rewrites: rewrites,
            sealDuration: sealDuration, timings: timings, risks: risks, acceptedRisks: accepted, redTeamUnavailable: redTeamUnavailable,
            candidates: candidates)
        result = Self.finalised(result, mode: policy.reviewMode)
        progress(.done)
        return (result, nil)
    }

    /// The model's own general phrase for this entity (any of its surface forms), or nil if it gave none.
    static func modelGeneral(_ report: LLMDetectionReport, _ e: Entity) -> String? {
        for form in [e.canonical] + e.surfaceForms.sorted() {
            if let g = report.generals[LLMDetector.generalKey(e.category, form)] { return g }
        }
        return nil
    }

    static func finalised(_ r: SealResult, mode: ReviewMode) -> SealResult {
        var reasons = reasons(report: r.detection, merge: r.merge, draft: r.draft)
        if !r.pendingRisks.isEmpty { reasons.append(.risks(count: r.pendingRisks.count)) }
        if r.redTeamUnavailable && r.detection.unavailable == nil { reasons.append(.redTeamUnavailable) }
        return SealResult(
            normalised: r.normalised, merge: r.merge, draft: r.draft, reasons: reasons, requiresReview: requiresReview(reasons, mode: mode),
            detection: r.detection, rewrites: r.rewrites, sealDuration: r.sealDuration, timings: r.timings, risks: r.risks,
            acceptedRisks: r.acceptedRisks,
            redTeamUnavailable: r.redTeamUnavailable, candidates: r.candidates, redTeamPending: r.redTeamPending,
            modelPending: r.modelPending)
    }

    /// "Protect this": the user marks a phrase the detectors missed (essential when the on-device model is
    /// unavailable — INV-9). Every word-bounded occurrence becomes a `user` detection (highest merge priority),
    /// then the text is re-merged with the current entities as `existing`, so every placeholder keeps its number
    /// and the user's earlier toggles still point at the same details. No model call.
    ///
    /// Returns nil — nothing changed — when the phrase is blank or not in the text, or the category is `.quasi`
    /// (not markable). Otherwise the resealed result and the overrides to keep using: what the user marked
    /// becomes a placeholder (restorable in the answer), not a generalisation.
    public func protect(
        _ result: SealResult, phrase: String, as category: PrivacyCategory, overrides: [PlaceholderID: UserOverride],
        acceptedRisks: [Risk]? = nil
    ) -> (result: SealResult, overrides: [PlaceholderID: UserOverride])? {
        guard category != .quasi else { return nil }
        let text = result.normalised.text
        let needle = JSText.trim(phrase)
        let spans = needle.isEmpty ? [] : FoldedSearch.ranges(of: needle, in: text)
        guard !spans.isEmpty else { return nil }
        let added = spans.compactMap { span in
            text.substring(utf16: span).map { Candidate(span: span, text: $0, category: category, detector: .user, confidence: .high) }
        }
        let candidates = result.candidates + added
        let merge = Merger.merge(candidates, in: text, existing: result.merge.entities, vault: vault)
        var next = overrides
        for mention in merge.mentions where added.contains(where: { $0.span == mention.span }) && next[mention.entityID] == nil {
            next[mention.entityID] = UserOverride(action: .placeholder, revealThisTime: false)
        }
        let remerged = SealResult(
            normalised: result.normalised, merge: merge, draft: result.draft, reasons: result.reasons, requiresReview: result.requiresReview,
            detection: result.detection, rewrites: result.rewrites, sealDuration: result.sealDuration, timings: result.timings,
            risks: result.risks, acceptedRisks: result.acceptedRisks, redTeamUnavailable: result.redTeamUnavailable, candidates: candidates,
            redTeamPending: result.redTeamPending, modelPending: result.modelPending)
        return (reseal(remerged, overrides: next, acceptedRisks: acceptedRisks), next)
    }

    /// The red-team's outcome (`full`, from `runStaged`'s `later`) joined with what the user changed while it ran:
    /// "Protect this" re-merges, so the merge and detections come from `current`; chip edits and accepted or undone
    /// rewrites are re-applied on top. No model call.
    public func join(
        _ full: SealResult, onto current: SealResult, overrides: [PlaceholderID: UserOverride], acceptedRisks: [Risk]
    ) -> SealResult {
        let merged = SealResult(
            normalised: full.normalised, merge: current.merge, draft: full.draft, reasons: full.reasons, requiresReview: full.requiresReview,
            detection: full.detection, rewrites: full.rewrites, sealDuration: full.sealDuration, timings: full.timings, risks: full.risks,
            acceptedRisks: full.acceptedRisks, redTeamUnavailable: full.redTeamUnavailable, candidates: current.candidates,
            redTeamPending: full.redTeamPending, modelPending: full.modelPending)
        return reseal(merged, overrides: overrides, acceptedRisks: acceptedRisks)
    }

    /// Re-applies Review edits without calling the model again (chip toggles and "Use suggestion"
    /// are instant). Accepted red-team suggestions are re-applied on top of the new draft.
    public func reseal(_ result: SealResult, overrides: [PlaceholderID: UserOverride], acceptedRisks: [Risk]? = nil) -> SealResult {
        let policy = PolicyEngine(dial: settings.dial, settings: settings.policy)
        let accepted = acceptedRisks ?? result.acceptedRisks
        let base = Sealer(policy: policy, patterns: patterns, today: settings.today)
            .draft(result.normalised, merge: result.merge, overrides: overrides, rewrites: result.rewrites)
        let draft = RedTeam.apply(accepted, to: base)
        return Self.finalised(
            SealResult(
                normalised: result.normalised, merge: result.merge, draft: draft, reasons: [], requiresReview: false,
                detection: result.detection, rewrites: result.rewrites, sealDuration: result.sealDuration, timings: result.timings,
                risks: result.risks,
                acceptedRisks: accepted, redTeamUnavailable: result.redTeamUnavailable, candidates: result.candidates,
                redTeamPending: result.redTeamPending, modelPending: result.modelPending),
            mode: policy.reviewMode)
    }

    // MARK: - Internals

    private func rewrite(_ e: Entity, mention: Mention, level: Int, in text: String, using phone: any PhoneOnlyEngine) async -> String? {
        let ns = text as NSString
        let from = max(0, mention.span.start - 120)
        let to = min(ns.length, mention.span.end + 120)
        let sentence = ns.substring(with: NSRange(location: from, length: to - from))
        let hint =
            switch level {
            case 1: "slightly less specific"
            case 2: "a general kind, no name (e.g. \"a large hospital\")"
            default: "very general (e.g. \"a healthcare employer\")"
            }
        guard
            let promptText = try? prompts.render(
                "gen.v1",
                [
                    "task_summary": settings.taskSummary, "sentence": sentence, "phrase": mention.text, "type": e.category.rawValue,
                    "level_hint": hint,
                ])
        else { return nil }
        guard let output = try? await phone.respond(PhonePrompt(promptID: "gen.v1", text: promptText), options: .analysis).text,
            let json = LLMDetector.firstJSONObject(in: output), let data = json.data(using: .utf8),
            let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any], let r = obj["rewrite"] as? String
        else { return nil }
        return r.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private static let logger = Logger(subsystem: "app.airlock", category: "seal")

    /// Numbers only (INV-8): milliseconds and call counts, never content.
    private static func log(_ t: SealTimings) {
        func ms(_ d: Duration) -> Int { Int(d / .milliseconds(1)) }
        logger.info(
            """
            seal ms total=\(ms(t.total), privacy: .public) rules=\(ms(t.rules), privacy: .public) \
            detect=\(ms(t.detect), privacy: .public)/\(t.detectCalls, privacy: .public)+\(t.repairCalls, privacy: .public) \
            generalise=\(ms(t.generalise), privacy: .public)/\(t.generaliseCalls, privacy: .public) \
            redTeam=\(ms(t.redTeam), privacy: .public)/\(t.redTeamCalls, privacy: .public)
            """)
    }

    static func reasons(report: LLMDetectionReport, merge: MergeResult, draft: SealDraft) -> [ReviewReason] {
        var reasons: [ReviewReason] = []
        if let a = report.unavailable { reasons.append(.phoneUnavailable(a)) }
        if !report.failedChunks.isEmpty { reasons.append(.llmFailed(chunks: report.failedChunks)) }
        if !report.refusedChunks.isEmpty { reasons.append(.refused(chunks: report.refusedChunks)) }
        if report.unclear > 0 { reasons.append(.modelUnclear(count: report.unclear)) }
        let present = Set(merge.mentions.map(\.entityID))
        let lowConfidenceSealed = present.contains { id in
            guard let e = draft.entities[id] else { return false }
            return e.action != .keep && e.confidence < .high
        }
        if lowConfidenceSealed { reasons.append(.lowConfidence) }
        if !merge.ambiguous.isEmpty { reasons.append(.ambiguous) }
        if !draft.secretWarnings.isEmpty { reasons.append(.secretsFound) }
        return reasons
    }

    static func requiresReview(_ reasons: [ReviewReason], mode: ReviewMode) -> Bool {
        let forced = reasons.contains {
            switch $0 {
            case .phoneUnavailable, .llmFailed, .refused, .modelUnclear, .secretsFound, .ambiguous, .risks, .redTeamUnavailable: true
            case .lowConfidence: false
            }
        }
        switch mode {
        case .always: return true
        case .ifLowConfidenceOrRisk: return forced || reasons.contains(.lowConfidence)
        case .onlyIfRisk: return forced
        }
    }
}
