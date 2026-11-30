import AirlockCore
import AirlockDetect
import AirlockEngineMocks
import AirlockLedger
import AirlockPrompts
import AirlockRestore
import AirlockRoute
import AirlockSeal
import Foundation
import Testing

@testable import AirlockSync

// The native port of web/tests/sync.test.ts: the backup is exactly what already left (INV-7).

struct SeededRNG: RandomNumberGenerator {
    private var state: UInt64
    init(seed: UInt64) { state = seed }
    mutating func next() -> UInt64 {
        state &+= 0x9E37_79B9_7F4A_7C15
        var z = state
        z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
        z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
        return z ^ (z >> 31)
    }
}

enum S {
    static let names = ["Raj Patel", "Maya Chen", "Priya Natarajan", "Daniel Okafor"]
    static let places = ["14 Elm St, Apt 3B", "22 Baker Street", "9 Rue Cler"]
    static let phones = ["312-555-0147", "415-555-0199"]
    static let prompts = try! PromptLibrary()
    static let patterns = try! PatternDetector.bundled()
    static let vault = names.enumerated().map { i, n in
        VaultEntry(id: "v\(i)", canonical: n, aliases: [String(n.split(separator: " ")[0])], category: .person, roleHint: nil, isUser: i == 1)
    }

    /// The rules for which document keys may exist, copied from `firebase/firestore.rules`.
    static let threadKeys: Set<String> = ["createdAt", "updatedAt", "title", "lastRoute", "turnCount"]
    static let turnKeys: Set<String> = ["createdAt", "role", "sealedText", "legend", "route", "modelVersion", "receiptId"]
    static let receiptKeys: Set<String> = [
        "id", "seq", "createdAt", "threadId", "route", "modelVersion", "outboundSha256", "outboundChars", "counts", "gate", "armor", "latencyMs", "prevHash",
        "hash",
    ]
    static let forbidden: Set<String> = [
        "raw", "rawText", "original", "restored", "restoredText", "entityMap", "entities", "plaintext", "surfaceForms", "canonical", "outboundText", "vault",
    ]

    /// Every string anywhere in a batch.
    static func strings(_ field: SyncField) -> [String] {
        switch field {
        case .string(let s): [s]
        case .strings(let a): a
        case .map(let m): m.keys + m.values.flatMap(strings)
        default: []
        }
    }

    static func blob(_ b: SyncBatch) -> String {
        var all = [b.threadId] + b.thread.document.values.flatMap(strings) + b.profile.values.flatMap(strings)
        for t in b.turns { all += [t.id] + t.dto.document.keys + t.dto.document.values.flatMap(strings) }
        if let r = b.receipt { all += r.document.keys + r.document.values.flatMap(strings) }
        return all.joined(separator: "\n")
    }

    /// Seals `text` with the real pipeline and gate, answers it with a mock cloud engine and returns the exchange as the app would back it up.
    static func exchange(_ text: String, ledger: ReceiptLedger, answer: String = "Here's a reply for [[PERSON_1]].", preference: AnswerPreference = .best)
        async throws -> (exchange: SyncExchange?, entities: EntityMap, outcome: AnswerOutcome)
    {
        let phone = MockPhoneEngine { id, _ in id == "attack.v1" ? #"{"guesses":[]}"# : #"{"items":[]}"# }
        let pipeline = SealPipeline(phone: phone, patterns: patterns, vault: vault, prompts: prompts, settings: SealSettings(dial: .balanced, nlTaggerEnabled: false))
        let result = await pipeline.run(RawText(text, source: .paste))
        let sealed = try EgressGate(patterns: patterns, vault: vault).seal(result.draft)
        var engines: [Route: any SealedEngine] = [:]
        for route in Route.allCases {
            engines[route] = MockSealedEngine(route: route, modelVersion: route == .phoneOnly ? EngineResult.appleOnDeviceModelVersion : "mock-gemini") { _, _ in answer }
        }
        let service = AnswerService(engines: MockEngines(phone: phone, sealed: engines), prompts: prompts, ledger: ledger)
        var outcome: AnswerOutcome?
        for try await event in service.answer(
            sealed, task: .help, restore: RestoreContext(entities: result.draft.entities, userFirstName: "Maya"), preference: preference, threadId: "t1")
        {
            if case .finished(let o) = event { outcome = o }
        }
        let o = try #require(outcome)
        let x = o.receipt.map {
            SyncExchange(
                index: 0, sealed: sealed, modelText: o.modelText, route: o.route, modelVersion: o.modelVersion, receipt: $0,
                guessedRealDetail: !o.fidelity.guessedEntities.isEmpty)
        }
        return (x, result.draft.entities, o)
    }
}

@Suite struct SealedBackupTests {
    @Test func theBackupIsExactlyWhatAlreadyLeft() async throws {
        // Property: no Vault name or protected detail in any DTO, ever; and the user turn equals the receipt's outbound text.
        var rng = SeededRNG(seed: 20_261_117)
        for _ in 0..<15 {
            let name = S.names.randomElement(using: &rng) ?? S.names[0]
            let place = S.places.randomElement(using: &rng) ?? S.places[0]
            let phone = S.phones.randomElement(using: &rng) ?? S.phones[0]
            let thanks = String(repeating: "Thanks ", count: Int.random(in: 0...3, using: &rng))
            let text = "Hi \(name.split(separator: " ")[0]), about \(place): call \(phone). \(thanks)\(S.names.randomElement(using: &rng) ?? "")"
            let ledger = ReceiptLedger()
            let (exchange, entities, _) = try await S.exchange(text, ledger: ledger)
            let x = try #require(exchange)
            let batch = try #require(
                SyncBuilder.batch(threadId: "t1", title: "Heater repair", createdAt: Date(), exchanges: [x], dial: .balanced, appVersion: "ios-0.1.0"))
            let blob = S.blob(batch)
            // 1. Vault names and pattern-protected details never appear.
            for raw in S.names.flatMap({ $0.split(separator: " ").map(String.init) }) + [phone] { #expect(!blob.contains(raw), "\(raw)") }
            #expect(!blob.contains("outboundText"))
            // 2. The backup is exactly what already left: user turn text + legend == the receipt's outbound text.
            let receipts = await ledger.receipts
            for t in batch.turns where t.dto.role == .user {
                let sent = try #require(receipts.first { $0.id == t.dto.receiptId }?.outboundText)
                #expect((t.dto.legend.map { "\(t.dto.sealedText)\n\n\($0)" } ?? t.dto.sealedText) == sent)
            }
            // 3. Every protected entity's real value is absent.
            for e in entities.sorted where e.action != .keep { #expect(!blob.contains(e.canonical), "\(e.id)") }
            // 4. Only the keys the Firestore rules allow; none of the forbidden ones.
            #expect(Set(batch.thread.document.keys).isSubset(of: S.threadKeys))
            for t in batch.turns {
                #expect(Set(t.dto.document.keys).isSubset(of: S.turnKeys))
                #expect(Set(t.dto.document.keys).isDisjoint(with: S.forbidden))
            }
            let receipt = try #require(batch.receipt)
            #expect(Set(receipt.document.keys) == S.receiptKeys)
            #expect(Set(batch.profile.keys) == ["dial", "appVersion"])
        }
    }

    @Test func onlyTurnsThatWentToGeminiAreBackedUp() async throws {
        // An answer written on the device has no receipt, so there is nothing to offer the backup.
        let ledger = ReceiptLedger()
        let (exchange, _, outcome) = try await S.exchange("Summarise: Raj fixed the heater at 14 Elm St.", ledger: ledger, preference: .phoneOnly)
        #expect(outcome.receipt == nil)
        #expect(exchange == nil)
        #expect(await ledger.receipts.isEmpty)
        #expect(SyncBuilder.batch(threadId: "t1", title: "x", createdAt: Date(), exchanges: [], dial: .balanced, appVersion: "ios-0.1.0") == nil)
    }

    @Test func aReplyWithAGuessedRealDetailIsNotBackedUp() async throws {
        // PR-14: Gemini wrote a real name it guessed; that reply and its question stay on the device.
        let ledger = ReceiptLedger()
        let (exchange, _, outcome) = try await S.exchange("Hi Raj, the heater is broken.", ledger: ledger, answer: "Dear Raj Patel, please fix the heater.")
        #expect(!outcome.fidelity.guessedEntities.isEmpty)
        let x = try #require(exchange)
        #expect(x.guessedRealDetail)
        #expect(SyncBuilder.batch(threadId: "t1", title: "x", createdAt: Date(), exchanges: [x], dial: .balanced, appVersion: "ios-0.1.0") == nil)
    }

    @Test func turnIdsAreDeterministicAndTheReceiptIsTheLatest() async throws {
        let ledger = ReceiptLedger()
        let first = try #require(try await S.exchange("Hi Raj, the heater at 14 Elm St is broken.", ledger: ledger).exchange)
        let again = try #require(try await S.exchange("Raj says Tuesday. Is that reasonable?", ledger: ledger).exchange)
        let second = SyncExchange(
            index: 2, sealed: again.sealed, modelText: again.modelText, route: again.route, modelVersion: again.modelVersion, receipt: again.receipt,
            guessedRealDetail: false)
        let batch = try #require(
            SyncBuilder.batch(
                threadId: "t1", title: String(repeating: "t", count: 200), createdAt: Date(), exchanges: [first, second], dial: .strict, appVersion: "mac-0.1.0"))
        #expect(batch.turns.map(\.id) == ["000-user", "001-assistant", "002-user", "003-assistant"])
        #expect(batch.receipt?.id == second.receipt.id)
        #expect(batch.thread.title.count == 80)
        #expect(batch.thread.turnCount == 4)
        #expect(batch.profile["dial"] == .string("strict"))
        #expect(batch.turns[1].dto.sealedText == first.modelText)
        #expect(batch.turns[1].dto.legend == nil)
    }
}
