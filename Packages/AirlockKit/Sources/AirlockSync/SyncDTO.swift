import AirlockCore
import Foundation

// Sealed-history backup (F-52, docs/05-FIREBASE-AND-GCP.md §6) — the native port of web/src/app/syncDto.ts.
// Pure: no Firebase here. The app's Firestore service writes exactly these documents; `firebase/firestore.rules`
// accepts exactly these keys.

/// A value in a synced document.
public indirect enum SyncField: Sendable, Hashable {
    case string(String)
    case int(Int)
    case bool(Bool)
    case date(Date)
    case null
    case strings([String])
    case map([String: SyncField])
}

/// `users/{uid}/threads/{threadId}`.
public struct ThreadDTO: Sendable, Hashable {
    public let createdAt: Date
    public let updatedAt: Date
    /// Generated from sealed text on device (`title.v1` reads the sealed message), at most 80 characters.
    public let title: String
    public let lastRoute: Route
    public let turnCount: Int

    public init(title: String, createdAt: Date, updatedAt: Date, lastRoute: Route, turnCount: Int) {
        self.createdAt = createdAt
        self.updatedAt = updatedAt
        self.title = String(title.prefix(80))
        self.lastRoute = lastRoute
        self.turnCount = turnCount
    }

    public var document: [String: SyncField] {
        [
            "createdAt": .date(createdAt), "updatedAt": .date(updatedAt), "title": .string(title), "lastRoute": .string(lastRoute.rawValue),
            "turnCount": .int(turnCount),
        ]
    }
}

/// `users/{uid}/threads/{threadId}/turns/{turnId}`.
///
/// Guarantees (INV-7): there are exactly two ways to make one. A user turn is built from `SealedText` — text
/// that passed the egress gate and already left. An assistant turn is built from the model's own placeholder
/// text. There is no initialiser taking raw text, restored text or an entity map.
public struct TurnDTO: Sendable, Hashable {
    public enum Role: String, Sendable, Hashable { case user, assistant }
    public let createdAt: Date
    public let role: Role
    /// Placeholders only.
    public let sealedText: String
    /// The rendered legend exactly as sent (user turns only).
    public let legend: String?
    public let route: Route
    public let modelVersion: String
    public let receiptId: String?

    /// The user's turn: the sealed text and legend exactly as they left.
    public init(user sealed: SealedText, route: Route, modelVersion: String, receiptId: String?, at: Date) {
        createdAt = at
        role = .user
        sealedText = sealed.value
        legend = sealed.legend.isEmpty ? nil : sealed.renderedLegend
        self.route = route
        self.modelVersion = modelVersion
        self.receiptId = receiptId
    }

    /// The model's own output — placeholders, before restore (`AnswerOutcome.modelText`).
    public init(assistantModelText modelText: String, route: Route, modelVersion: String, receiptId: String?, at: Date) {
        createdAt = at
        role = .assistant
        sealedText = modelText
        legend = nil
        self.route = route
        self.modelVersion = modelVersion
        self.receiptId = receiptId
    }

    public var document: [String: SyncField] {
        var d: [String: SyncField] = [
            "createdAt": .date(createdAt), "role": .string(role.rawValue), "sealedText": .string(sealedText), "route": .string(route.rawValue),
            "modelVersion": .string(modelVersion), "receiptId": receiptId.map { .string($0) } ?? .null,
        ]
        if let legend { d["legend"] = .string(legend) }
        return d
    }
}

/// `users/{uid}/receipts/{receiptId}`: the receipt as hashed on device, **without** `outboundText` (the exact
/// sealed text stays local; the hash proves it).
public struct ReceiptDTO: Sendable, Hashable {
    public let id: String
    public let document: [String: SyncField]

    public init(_ r: Receipt) {
        id = r.id
        document = [
            "id": .string(r.id), "seq": .int(r.seq), "createdAt": .string(r.createdAt), "threadId": .string(r.threadId), "route": .string(r.route.rawValue),
            "modelVersion": .string(r.modelVersion), "outboundSha256": .string(r.outboundSha256), "outboundChars": .int(r.outboundChars),
            "counts": .map(r.counts.mapValues { .int($0) }),
            "gate": .map(["passed": .bool(r.gate.passed), "checks": .strings(r.gate.checks)]), "armor": .string(r.armor.rawValue),
            "latencyMs": .map(r.latencyMs.mapValues { .int($0) }), "prevHash": .string(r.prevHash), "hash": .string(r.hash),
        ]
    }
}

/// Everything one backup writes for a conversation.
public struct SyncBatch: Sendable, Hashable {
    public struct Turn: Sendable, Hashable {
        /// Deterministic ("003-user"), so a retry never duplicates a turn.
        public let id: String
        public let dto: TurnDTO
    }
    public let threadId: String
    public let thread: ThreadDTO
    public let turns: [Turn]
    public let receipt: ReceiptDTO?
    /// `users/{uid}`: `dial` and `appVersion` only.
    public let profile: [String: SyncField]
}

/// A question and its answer as they went to Gemini and came back.
public struct SyncExchange: Sendable {
    /// Position of the user turn in the conversation (the answer is the next turn).
    public let index: Int
    public let sealed: SealedText
    /// The model's placeholder text, never the restored answer.
    public let modelText: String
    public let route: Route
    public let modelVersion: String
    /// The receipt proving this sealed text left. An exchange without one never left, and is never offered here.
    public let receipt: Receipt
    /// The fidelity check found a real detail Gemini guessed in its reply.
    public let guessedRealDetail: Bool

    public init(index: Int, sealed: SealedText, modelText: String, route: Route, modelVersion: String, receipt: Receipt, guessedRealDetail: Bool) {
        self.index = index
        self.sealed = sealed
        self.modelText = modelText
        self.route = route
        self.modelVersion = modelVersion
        self.receipt = receipt
        self.guessedRealDetail = guessedRealDetail
    }
}

/// Anything that can back up sealed history (Firestore in live mode; nothing in demo and tests).
///
/// Guarantees expected of an implementation: best-effort, never blocks the UI, and writes only what a
/// `SyncBatch` holds.
public protocol SealedSync: Sendable {
    func push(_ batch: SyncBatch) async
    func deleteThread(_ threadId: String) async
    func deleteAll() async
}

/// Builds the backup for a conversation.
///
/// Guarantees (INV-7):
/// - Only exchanges that already went to Gemini (they carry a receipt) are included, so "On this device ·
///   nothing sent" stays true for on-device answers.
/// - A reply in which Gemini wrote a real detail it guessed is left out, with its question: only placeholder text syncs.
/// - Nothing here can read raw text, restored text, an entity map or a receipt's `outboundText`.
public enum SyncBuilder {
    static let iso = Date.ISO8601FormatStyle(timeZone: .gmt)

    public static func batch(
        threadId: String, title: String, createdAt: Date, exchanges: [SyncExchange], dial: DialPreset, appVersion: String, now: Date = Date()
    ) -> SyncBatch? {
        var turns: [SyncBatch.Turn] = []
        var receipt: ReceiptDTO?
        var lastRoute = Route.cloudFirst
        for x in exchanges where !x.guessedRealDetail {
            let at = (try? Date(x.receipt.createdAt, strategy: iso)) ?? now
            turns.append(.init(id: id(x.index, "user"), dto: TurnDTO(user: x.sealed, route: x.route, modelVersion: x.modelVersion, receiptId: x.receipt.id, at: at)))
            turns.append(
                .init(
                    id: id(x.index + 1, "assistant"),
                    dto: TurnDTO(assistantModelText: x.modelText, route: x.route, modelVersion: x.modelVersion, receiptId: x.receipt.id, at: at)))
            receipt = ReceiptDTO(x.receipt)
            lastRoute = x.route
        }
        guard !turns.isEmpty else { return nil }
        return SyncBatch(
            threadId: threadId, thread: ThreadDTO(title: title, createdAt: createdAt, updatedAt: now, lastRoute: lastRoute, turnCount: turns.count),
            turns: turns, receipt: receipt, profile: ["dial": .string(dial.rawValue), "appVersion": .string(String(appVersion.prefix(40)))])
    }

    static func id(_ index: Int, _ role: String) -> String {
        let n = "\(index)"
        return String(repeating: "0", count: max(0, 3 - n.count)) + n + "-" + role
    }
}
