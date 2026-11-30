import AirlockCore
import AirlockDetect
import AirlockEngineMocks
import AirlockLedger
import AirlockPrompts
import AirlockSeal
import Foundation
import Testing

@testable import AirlockProof

// The native port of web/tests/proof.test.ts, on the same fixtures (web/tests/fixtures/proof/messages.json).

struct ProofFixture: Decodable, Sendable {
    struct Model: Decodable, Sendable {
        struct Tactic: Decodable, Sendable {
            let tactic: String
            let evidence: String
        }
        let tactics: [Tactic]
        let claims: [String]
    }
    struct Found: Decodable, Sendable {
        let text: String
        let type: String
    }
    let id: String
    let kind: String
    let message: String
    let model: Model
    let entities: [Found]
    let cloud: String
    let sensitive: [String]
    let expect: [String]
}

private struct FixtureFile: Decodable { let messages: [ProofFixture] }

let repoRoot: URL = URL(fileURLWithPath: #filePath)
    .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
    .deletingLastPathComponent().deletingLastPathComponent()

let proofFixtures: [ProofFixture] = {
    let url = repoRoot.appendingPathComponent("web/tests/fixtures/proof/messages.json")
    guard let data = try? Data(contentsOf: url), let file = try? JSONDecoder().decode(FixtureFile.self, from: data) else { return [] }
    return file.messages
}()

enum Kit {
    static let prompts = try! PromptLibrary()
    static let patterns = try! PatternDetector.bundled()
    static let config = AppConfig()
    static let vault = [VaultEntry(id: "me", canonical: "Maya Chen", aliases: ["Maya"], category: .person, roleHint: "me", isUser: true)]

    static func json(_ value: Any) -> String {
        String(decoding: try! JSONSerialization.data(withJSONObject: value), as: UTF8.self)
    }

    /// The message inside a rendered prompt (between <<< and >>>).
    static func inner(_ prompt: String) -> String {
        prompt.components(separatedBy: "<<<\n").dropFirst().first?.components(separatedBy: "\n>>>").first ?? ""
    }

    /// A scripted on-device model: tactics.v1 → the fixture's answer; detect.v1 → the fixture's entities found in the chunk.
    static func phone(tactics: [(String, String)], claims: [String], entities: [(String, String)], availability: PhoneAvailability = .available)
        -> MockPhoneEngine
    {
        let tacticsJSON = json(["tactics": tactics.map { ["tactic": $0.0, "evidence": $0.1] }, "claims": claims])
        return MockPhoneEngine(availability: availability) { id, text in
            switch id {
            case "tactics.v1": return tacticsJSON
            case "detect.v1":
                let chunk = inner(text)
                return json(["items": entities.filter { chunk.contains($0.0) }.map { ["text": $0.0, "type": $0.1] }])
            case "gen.v1": return text.lowercased().contains("bank") ? #"{"rewrite":"a bank"}"# : #"{"rewrite":"an organisation"}"#
            case "attack.v1": return #"{"guesses":[]}"#
            default: return "{}"
            }
        }
    }

    static func phone(_ f: ProofFixture, availability: PhoneAvailability = .available) -> MockPhoneEngine {
        phone(
            tactics: f.model.tactics.map { ($0.tactic, $0.evidence) }, claims: f.model.claims, entities: f.entities.map { ($0.text, $0.type) },
            availability: availability)
    }

    static let sources = [
        GroundingSource(title: "consumer-advice.example", uri: "https://consumer-advice.example/scams", chunkIndex: 0),
        GroundingSource(title: "bad", uri: "javascript:alert(1)", chunkIndex: 1),
        GroundingSource(title: "regulator.example", uri: "https://regulator.example/warnings", chunkIndex: 2),
    ]
    static let entryPoint = #"<style>.c{color:red}</style><div class="c"><a href="https://www.google.com/search?q=scam">scam</a></div>"#

    static func cloud(_ answer: String) -> MockSearchEngine {
        let firstWhy = answer.components(separatedBy: "\n").dropFirst().first?.replacingOccurrences(of: "WHY: ", with: "")
            .components(separatedBy: ". ").first ?? ""
        return MockSearchEngine(
            answer: answer, sources: sources, supports: [GroundingSupport(text: firstWhy, chunkIndices: [0, 2])], searchEntryPointHTML: entryPoint)
    }

    static func deps(
        _ f: ProofFixture, phone: MockPhoneEngine? = nil, search: (any SearchGroundedEngine)?? = nil, online: Bool = true, config: AppConfig = config,
        ledger: ReceiptLedger? = nil, autoConfirm: Bool = true
    ) -> ProofDeps {
        ProofDeps(
            phone: phone ?? self.phone(f), search: search ?? cloud(f.cloud), patterns: patterns, vault: vault, prompts: prompts, config: config,
            online: online, ledger: ledger, threadId: "proof-test", autoConfirm: autoConfirm)
    }

    /// Everything that reached the cloud engine, exactly as it would be sent (the rendered cloud user turns).
    static func outbound(_ engine: MockSearchEngine) -> [String] {
        engine.received.map { try! prompts.cloudUserTurn($0.sealed, task: $0.task, history: nil) }
    }

    static func run(_ f: ProofFixture, _ deps: ProofDeps) async -> ProofResult {
        await Proof.run(RawText(f.message, source: .paste), deps: deps)
    }
}

@Suite struct ProofFixtureTests {
    @Test func hasTenScamAndFiveLegitimateMessages() {
        #expect(proofFixtures.filter { $0.kind == "scam" }.count == 10)
        #expect(proofFixtures.filter { $0.kind == "legit" }.count == 5)
        #expect(TacticRules.allCompiled)
    }

    @Test(arguments: proofFixtures.indices) func sensibleVerdictWithTheWebCheck(_ i: Int) async {
        let f = proofFixtures[i]
        let r = await Kit.run(f, Kit.deps(f))
        #expect(r.mode == .checked, "\(f.id)")
        #expect(f.expect.contains(r.verdict.rawValue), "\(f.id): \(r.verdict)")
        if f.kind == "legit" { #expect(r.verdict != .likelyScam) }
        if f.kind == "scam" { #expect(r.verdict != .looksLegit) }
        let findings = r.claims.compactMap(\.finding)
        #expect(findings.count == f.model.claims.count, "\(f.id)")
        for finding in findings {
            #expect(!finding.why.isEmpty)
            // javascript: sources are never shown; the rest are numbered 1…n.
            #expect(finding.sources.map(\.url.absoluteString) == ["https://consumer-advice.example/scams", "https://regulator.example/warnings"])
            #expect(finding.why.first?.cites == [1, 2])
            #expect(finding.searchEntryPointHTML?.contains("google.com/search") == true)
        }
    }

    @Test(arguments: proofFixtures.indices) func onlySealedGateCheckedClaimsReachTheCloud(_ i: Int) async {
        let f = proofFixtures[i]
        let phone = Kit.phone(f)
        let cloud = Kit.cloud(f.cloud)
        _ = await Kit.run(f, Kit.deps(f, phone: phone, search: cloud))
        // The raw message went only to the phone-only engine (tactics.v1).
        #expect(zip(phone.calledPromptIDs, phone.calledPromptTexts).contains { $0 == "tactics.v1" && $1.contains(f.message) })
        #expect(!cloud.received.isEmpty)
        for (sealed, task) in cloud.received {
            #expect(!sealed.gateReport.bypassed)
            #expect(Set(sealed.gateReport.checksPassed) == Set(GateCheck.allCases))
            #expect(task.id == "claimcheck.v1")
        }
        for text in Kit.outbound(cloud) {
            #expect(!text.contains(f.message))
            for s in f.sensitive { #expect(!text.contains(s), "\(f.id): \(s)") }
            for e in f.entities { #expect(!text.contains(e.text), "\(f.id): \(e.text)") }
            #expect(!text.contains("{{"))
        }
    }

    @Test(arguments: proofFixtures.indices) func stopsForTheUserBeforeAnythingIsSent(_ i: Int) async {
        // FX-06: the app's default. Sealed claims are ready, nothing has reached the cloud.
        let f = proofFixtures[i]
        let cloud = Kit.cloud(f.cloud)
        let deps = Kit.deps(f, search: cloud, autoConfirm: false)
        let waiting = await Kit.run(f, deps)
        #expect(waiting.mode == .awaitingConfirm)
        #expect(cloud.received.isEmpty)
        #expect(waiting.verdict != .looksLegit)
        #expect(waiting.pending?.claims.count == f.model.claims.count)

        // "Keep it on this device" sends nothing.
        let kept = await Proof.resume(waiting, deps: deps, send: false)
        #expect(kept.mode == .keptOnDevice)
        #expect(kept.pending == nil)
        #expect(cloud.received.isEmpty)

        // "Check on the web" with only the first claim ticked sends exactly that one.
        let first = waiting.pending?.claims.first?.claim ?? ""
        let partial = await Proof.resume(waiting, deps: deps, send: true, keep: [first])
        #expect(partial.mode == .checked)
        #expect(cloud.received.count == 1)
        #expect(partial.claims.filter { $0.finding != nil }.map(\.claim) == [first])
        for c in partial.claims.dropFirst() {
            if case .notSent = c {} else { Issue.record("an unticked claim must be 'not sent': \(f.id)") }
        }

        // Nothing ticked is the same as keeping it here.
        let none = await Proof.resume(waiting, deps: deps, send: true, keep: [])
        #expect(none.mode == .keptOnDevice)
        #expect(cloud.received.count == 1)
    }

    @Test(arguments: proofFixtures.indices) func sensibleVerdictFromRedFlagsAloneOffline(_ i: Int) async {
        let f = proofFixtures[i]
        let cloud = Kit.cloud(f.cloud)
        let r = await Kit.run(f, Kit.deps(f, search: cloud, online: false))
        #expect(r.mode == .offline)
        #expect(cloud.received.isEmpty)
        #expect(r.verdict != .looksLegit)  // never without a web check
        if f.kind == "legit" { #expect(r.verdict == .unsure) }
        if f.kind == "scam" { #expect(r.flags.count >= 2, "\(f.id)") }
    }

    @Test func mostScamsAreLikelyFromRedFlagsAloneAndNoLegitimateMessageIs() async {
        var strong = 0
        for f in proofFixtures {
            let r = await Kit.run(f, Kit.deps(f, online: false))
            if f.kind == "scam" && r.verdict == .likelyScam { strong += 1 }
            if f.kind == "legit" { #expect(r.score < 2, "\(f.id)") }
        }
        #expect(strong >= 7)
    }

    @Test func patternRulesAloneNeverCallTheCloud() async {
        // INV-9: without the on-device model there are no claims, so nothing can be sent.
        for f in proofFixtures {
            let cloud = Kit.cloud(f.cloud)
            let r = await Kit.run(f, Kit.deps(f, phone: Kit.phone(f, availability: .modelNotReady), search: cloud))
            #expect(r.mode == .onDeviceUnavailable)
            #expect(cloud.received.isEmpty)
            #expect(r.claims.isEmpty)
            if f.kind == "legit" { #expect(r.verdict != .likelyScam) }
        }
    }

    @Test func restoresPlaceholdersInTheAnswerOnTheDevice() async throws {
        let f = try #require(proofFixtures.first { $0.id == "scam-boss-gift-cards" })
        let r = await Kit.run(f, Kit.deps(f))
        guard case .checked(let claim, let sealed, let finding, _)? = r.claims.first(where: { $0.finding != nil }) else {
            Issue.record("expected a checked claim")
            return
        }
        #expect(claim.contains("Dana Whitfield"))
        #expect(sealed.value.contains("[[PERSON_1]]"))
        #expect(finding.dos.first?.restored.text.contains("Dana Whitfield") == true)
        #expect(finding.dos.first?.modelText.contains("[[PERSON_1]]") == true)
    }

    @Test func writesAReceiptForEveryClaimSent() async throws {
        let f = try #require(proofFixtures.first)
        let ledger = ReceiptLedger()
        let r = await Kit.run(f, Kit.deps(f, ledger: ledger))
        let receipts = await ledger.receipts
        let sent = r.claims.filter { $0.finding != nil }
        #expect(receipts.count == sent.count)
        for c in sent {
            guard case .checked(_, let sealed, _, let id) = c else { continue }
            #expect(receipts.first { $0.id == id }?.outboundSha256 == sealed.gateReport.outboundSha256)
        }
        #expect(await ledger.verify() == .valid(count: receipts.count))
        for rc in receipts { for s in f.sensitive { #expect(!(rc.outboundText ?? "").contains(s)) } }
    }
}

@Suite struct ProofSealingTests {
    @Test func aClaimRepeatingTheUsersVaultNameIsSealed() async throws {
        let claims = ["Maya Chen owes a parcel fee"]
        let out = await Proof.sealClaims(
            message: RawText("Dear Maya Chen, pay the fee.", source: .paste), claims: claims, phone: Kit.phone(tactics: [], claims: claims, entities: []),
            patterns: Kit.patterns, vault: Kit.vault, prompts: Kit.prompts, config: Kit.config)
        let sealed = try #require(out?.claims.first?.sealed)
        #expect(!sealed.value.contains("Maya") && !sealed.value.contains("Chen"))
        #expect(!sealed.renderedLegend.contains("Maya") && !sealed.renderedLegend.contains("Chen"))
    }

    @Test func detailsFoundAnywhereInTheMessageStaySealedWhenAClaimRepeatsThem() async throws {
        let claims = ["The bank wants a call to 312-555-0147"]
        let out = await Proof.sealClaims(
            message: RawText("Call 312-555-0147 now or your account will be closed.", source: .paste), claims: claims,
            phone: Kit.phone(tactics: [], claims: claims, entities: []), patterns: Kit.patterns, vault: [], prompts: Kit.prompts, config: Kit.config)
        #expect(try #require(out?.claims.first?.sealed).value.contains("312-555") == false)
    }

    @Test func aClaimTheGateBlocksStaysOnTheDevice() async {
        // Cyrillic "а" inside a Latin name: a mixed-script word the detectors don't read as a name; the gate (G6) blocks it.
        let claim = "M\u{0430}ya must pay the fee today"
        let cloud = MockSearchEngine(answer: "VERDICT: UNCLEAR")
        let deps = ProofDeps(
            phone: Kit.phone(tactics: [], claims: [claim], entities: []), search: cloud, patterns: Kit.patterns, vault: Kit.vault, prompts: Kit.prompts,
            config: Kit.config, autoConfirm: true)
        let r = await Proof.run(RawText("Hi \(claim)", source: .paste), deps: deps)
        #expect(r.mode == .allKept)
        if case .kept? = r.claims.first {} else { Issue.record("expected the claim to be kept") }
        #expect(cloud.received.isEmpty)
    }

    @Test func noCloudEngineOrProofSwitchedOffSendsNothing() async throws {
        let f = try #require(proofFixtures.first)
        let none: (any SearchGroundedEngine)? = nil
        #expect(await Kit.run(f, Kit.deps(f, search: .some(none))).mode == .noCloud)
        let cloud = Kit.cloud(f.cloud)
        let off = await Kit.run(f, Kit.deps(f, search: cloud, config: AppConfig(remote: ["feature_proof": "false"])))
        #expect(off.mode == .noCloud)
        #expect(cloud.received.isEmpty)
    }

    @Test func aCloudFailureKeepsTheRedFlagsAndSaysWhy() async throws {
        let f = try #require(proofFixtures.first)
        let failing = MockSearchEngine { _, _ throws(EngineError) in throw .serviceUnavailable }
        let r = await Kit.run(f, Kit.deps(f, search: failing))
        #expect(r.mode == .cloudFailed)
        #expect(r.cloudError == .serviceUnavailable)
        #expect(!r.flags.isEmpty)
        let offline = MockSearchEngine { _, _ throws(EngineError) in throw .offline }
        #expect(await Kit.run(f, Kit.deps(f, search: offline)).mode == .offline)
    }

    @Test func aModelArmorBlockStillWritesAReceipt() async throws {
        let f = try #require(proofFixtures.first)
        let ledger = ReceiptLedger()
        let blocked = MockSearchEngine { _, _ throws(EngineError) in throw .armorBlocked }
        let r = await Kit.run(f, Kit.deps(f, search: blocked, ledger: ledger))
        #expect(r.mode == .cloudFailed)
        let receipts = await ledger.receipts
        #expect(receipts.count == f.model.claims.count)
        #expect(receipts.allSatisfy { $0.armor == .blocked })
    }

    @Test func theCloudContextIsFixedVocabularyOnly() async throws {
        let f = try #require(proofFixtures.first { $0.id == "scam-boss-gift-cards" })
        let cloud = Kit.cloud(f.cloud)
        _ = await Kit.run(f, Kit.deps(f, search: cloud))
        let instruction = try #require(cloud.received.first).task.instruction
        #expect(instruction.contains("Claimed sender type: an employer or boss"))
        for word in ["Dana", "Google Play", "between us"] { #expect(!instruction.contains(word)) }
        // Whatever the flags were, the instruction is the prompt plus names from the fixed lists.
        let allNames = TacticID.allCases.map(\.promptName)
        let line = instruction.components(separatedBy: "\n").first { $0.hasPrefix("Pressure tactics found in the message: ") } ?? ""
        for name in line.replacingOccurrences(of: "Pressure tactics found in the message: ", with: "").components(separatedBy: ", ") {
            #expect(allNames.contains(name), "\(name)")
        }
    }
}

@Suite struct TacticRuleTests {
    @Test func flagsShortenedOddLookAlikeAndMismatchedLinks() {
        #expect(TacticRules.linkFindings(in: "Pay at bit.ly/3Fk9xQz", senderType: .unknown).first?.detail == .shortenedLink)
        #expect(TacticRules.linkFindings(in: "see https://paypal.com-secure.xyz/login", senderType: .unknown).first?.weight == 3)
        #expect(TacticRules.linkFindings(in: "Claim at hmrc-refund-claim.top", senderType: .government).first?.weight == 3)
        let lookAlike = TacticRules.linkFindings(in: "Open your Lakeview card app at lakeview.secure-login.example", senderType: .unknown).first?.detail
        #expect(lookAlike == .senderMismatch || lookAlike == .loginCopy)
        let plain = TacticRules.linkFindings(in: "Track it at swiftpost.co.uk/track in the Swiftpost app", senderType: .delivery)
        #expect(plain.count == 1 && plain.first?.detail == nil)
        #expect(TacticRules.linkFindings(in: "Mr.Smith and St.Louis are not links", senderType: .unknown).isEmpty)
        #expect(TacticRules.linkHost("HTTPS://www.Example.org:8080/a?b") == "example.org")
        #expect(TacticRules.registrableDomain("a.b.example.co.uk") == "example.co.uk")
    }

    @Test func findsGiftCardsCryptoAndCodeRequestsButNotWarnings() {
        func ids(_ s: String) -> [TacticID] { TacticRules.patternTactics(in: s).map(\.tactic) }
        #expect(ids("Please buy two Apple gift cards").contains(.unusualPayment))
        #expect(ids("Send BTC to this wallet").contains(.unusualPayment))
        #expect(ids("Please send me the code we texted you").contains(.credentialRequest))
        #expect(!ids("Never share this code with anyone").contains(.credentialRequest))
        #expect(ids("Don't tell anyone about this").contains(.secrecy))
    }

    @Test func dropsModelTacticsWhoseEvidenceIsNotInTheMessage() throws {
        let raw = "Your parcel is waiting. Pay the fee today."
        let out = try #require(
            TacticScanner.parse(
                "```json\n{\"tactics\":[{\"tactic\":\"urgency\",\"evidence\":\"Pay the fee today\"},{\"tactic\":\"fear\",\"evidence\":\"you will be arrested\"},{\"tactic\":\"magic\",\"evidence\":\"parcel\"}],\"claims\":[\"A parcel is waiting\"]}\n```",
                raw: raw))
        #expect(out.flags.map(\.tactic) == [.urgency])
        #expect(out.claims == ["A parcel is waiting"])
        #expect(TacticScanner.parse("I can't help with that.", raw: raw) == nil)
    }

    @Test func cleansClaims() {
        #expect(
            TacticScanner.cleanClaims([
                "- The bank froze\nthe account", "the bank froze the account", "x", "Claim two is here", "Claim three is here", "Claim four is here",
            ]) == ["The bank froze the account", "Claim two is here", "Claim three is here"])
    }

    @Test func guessesTheClaimedSenderTypeFromFixedKeywordLists() {
        #expect(TacticRules.senderType(of: "Your parcel delivery failed") == .delivery)
        #expect(TacticRules.senderType(of: "Your bank card was used") == .bank)
        #expect(TacticRules.senderType(of: "Hello there") == .unknown)
    }
}

@Suite struct ClaimCheckTests {
    @Test func parsesMarkdownBulletsAndInlineLists() {
        let p = ClaimCheck.parse("**VERDICT:** LIKELY SCAM\n**WHY:** One. Two.\n**DO:**\n1. Call the bank.\n2. Check the app.\n**DON'T:** Don't click; Don't reply")
        #expect(p.verdict == .likelyScam)
        #expect(p.why.map(\.text) == ["One. Two."])
        #expect(p.dos.map(\.text) == ["Call the bank.", "Check the app."])
        #expect(p.donts.map(\.text) == ["Don't click", "Don't reply"])
        #expect(ClaimCheck.parse("no format at all").verdict == .unclear)
        #expect(ClaimCheck.parse("VERDICT: LIKELY_LEGIT\nWHY: fine").verdict == .likelyLegit)
    }

    @Test func mapsGroundingSupportsOntoAnswerLinesAndNumbersSources() {
        let text = "VERDICT: LIKELY_SCAM\nWHY: Banks never ask for codes.\nDO:\n- Call the bank."
        let p = ClaimCheck.parse(text)
        let out = ClaimCheck.cite(
            modelText: text, items: p.why + p.dos, sources: Kit.sources,
            supports: [
                GroundingSupport(text: "Banks never ask for codes.", chunkIndices: [2]), GroundingSupport(text: "Call the bank.", chunkIndices: [0, 1]),
            ])
        #expect(out.sources.map(\.n) == [1, 2])
        #expect(out.cites == [[2], [1]])
    }

    @Test func onlyHTTPSourceLinksAreAllowed() {
        #expect(ClaimCheck.safeHTTPURL("javascript:alert(1)") == nil)
        #expect(ClaimCheck.safeHTTPURL("data:text/html,hi") == nil)
        #expect(ClaimCheck.safeHTTPURL("https://example.org/a")?.absoluteString == "https://example.org/a")
    }

    @Test func theCloudTurnCarriesTheSealedClaimAndLegendExactlyAsGateHashed() async throws {
        let f = try #require(proofFixtures.first)
        let cloud = Kit.cloud(f.cloud)
        _ = await Kit.run(f, Kit.deps(f, search: cloud))
        let (sealed, task) = try #require(cloud.received.first)
        let text = try Kit.prompts.cloudUserTurn(sealed, task: task, history: nil)
        #expect(text.contains(sealed.value))
        if !sealed.legend.isEmpty { #expect(text.contains(sealed.renderedLegend)) }
        #expect(text.contains("Pressure tactics found in the message: "))
        #expect(text.contains("urgency"))
        #expect(!text.contains("{{"))
    }
}

@Suite struct ProofVerdictTests {
    @Test func neverLooksLegitimateWithoutAWebCheckOrOverStrongRedFlags() {
        let strong = TacticRules.patternTactics(in: "Reply with the code within 2 hours or your account will be locked. Buy gift cards.")
        #expect(Proof.score(strong) >= 5)
        #expect(Proof.verdict(flags: strong, findings: []) == .likelyScam)
        #expect(Proof.verdict(flags: [], findings: []) == .unsure)
        #expect(Proof.verdict(flags: strong, findings: [.likelyLegit]) == .unsure)
        #expect(Proof.verdict(flags: [], findings: [.likelyLegit, .unclear]) == .looksLegit)
        #expect(Proof.verdict(flags: [], findings: [.unclear]) == .unsure)
        #expect(Proof.verdict(flags: [], findings: [.unclear, .likelyScam]) == .likelyScam)
    }

    @Test func theShareWarningIsBuiltFromFixedPhrasesOnly() async {
        for f in proofFixtures {
            let r = await Kit.run(f, Kit.deps(f))
            let text = Proof.shareWarning(verdict: r.verdict, flags: r.flags, senderType: r.senderType)
            if r.verdict == .looksLegit {
                #expect(text == nil)
                continue
            }
            guard let text else {
                Issue.record("expected a warning for \(f.id)")
                continue
            }
            #expect(text.hasPrefix("Heads up: I got "))
            for s in f.sensitive + f.entities.map(\.text) { #expect(!text.contains(s), "\(f.id): \(s)") }
            for flag in r.flags { if let e = flag.evidence, e.count > 12 { #expect(!text.contains(e)) } }
            #expect(text.range(of: #"https?:|\d{3}"#, options: .regularExpression) == nil)
        }
    }

    @Test func categoriesUsedByTheClaimLegendAreRealCategories() async throws {
        let f = try #require(proofFixtures.first)
        let cloud = Kit.cloud(f.cloud)
        _ = await Kit.run(f, Kit.deps(f, search: cloud))
        let known = Set(PrivacyCategory.allCases.map(\.rawValue) + ["generalised", "bucketed", "redteamApplied"])
        for (sealed, _) in cloud.received { for k in sealed.gateReport.counts.keys { #expect(known.contains(k)) } }
    }
}
