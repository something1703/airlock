import AirlockCore
import AirlockSeal
import Foundation

public enum ConsentDecision: Sendable, Hashable { case allow, deny }

/// One question for the user: what Gemini asked for, and what would be shared.
public struct ConsentRequest: Sendable, Hashable, Identifiable {
    public let id: String
    public let tool: ToolName
    public let request: ToolRequest
}

/// Asks the user. The UI shows a card ("Allow once" / "Don't allow") and answers.
public protocol ConsentBroker: Sendable {
    func decide(_ request: ConsentRequest) async -> ConsentDecision
}

/// One tool call as the user sees it afterwards. `shared` is the exact JSON returned to Gemini (gate-checked).
public struct ToolActivity: Sendable, Hashable, Identifiable, Codable {
    public enum Status: String, Sendable, Hashable, Codable { case asking, allowed, declined, withheld, invalid, limit }
    public let id: String
    /// The tool's name as the model wrote it (cut to 64 characters).
    public let tool: String
    public var status: Status
    public var shared: String?

    public init(id: String, tool: String, status: Status, shared: String?) {
        self.id = id
        self.tool = tool
        self.status = status
        self.shared = shared
    }
}

/// Private tools for one answer.
public struct ToolSetup: Sendable {
    public var tools: [any PrivateTool]
    public var context: ToolContext
    public var gate: EgressGate
    public var broker: any ConsentBroker
    /// Rounds of tool calls (each may hold several parallel calls) before the model must answer. From `AppConfig`.
    public var maxRounds: Int
    /// Tools the user chose "Always allow" for (no card).
    public var alwaysAllow: Set<ToolName>

    public init(
        tools: [any PrivateTool], context: ToolContext, gate: EgressGate, broker: any ConsentBroker, maxRounds: Int, alwaysAllow: Set<ToolName> = []
    ) {
        self.tools = tools
        self.context = context
        self.gate = gate
        self.broker = broker
        self.maxRounds = maxRounds
        self.alwaysAllow = alwaysAllow
    }
}

public struct ToolLoopResult: Sendable {
    public let result: EngineResult
    public let rounds: Int
    public let activity: [ToolActivity]
}

/// Runs one sealed request with private tools.
///
/// Guarantees:
/// - **INV-5:** every function response — results, refusals, errors, the round limit — is produced by
///   `EgressGate.sealToolResult`. A result the gate blocks is replaced by the fixed `withheld` payload, so private
///   text never reaches the engine; the engine's reply type accepts nothing but `SealedText`.
/// - A tool runs only after the user allows that call (or chose "Always allow" for that tool). A tool the user
///   declined is declined again, silently, for the rest of this answer.
/// - After `maxRounds` rounds the model gets `tool_limit_reached` once and must answer.
/// - Arguments come from the cloud and are untrusted: tools validate and clamp them; an unknown tool gets `unknown_tool`.
public actor ToolLoop {
    private let setup: ToolSetup
    private let onActivity: @Sendable ([ToolActivity]) -> Void
    private var activity: [ToolActivity] = []
    private var declined: Set<ToolName> = []
    private var seq = 0
    private var rounds = 0

    public init(setup: ToolSetup, onActivity: @escaping @Sendable ([ToolActivity]) -> Void = { _ in }) {
        self.setup = setup
        self.onActivity = onActivity
    }

    public static func run(
        engine: any ToolCapableEngine, setup: ToolSetup, sealed: SealedText, task: TaskSpec, history: SealedHistory? = nil,
        quality: AnswerQuality = .auto, onActivity: @escaping @Sendable ([ToolActivity]) -> Void = { _ in }
    ) async throws(EngineError) -> ToolLoopResult {
        let loop = ToolLoop(setup: setup, onActivity: onActivity)
        let result = try await engine.runToolRounds(sealed, task: task, history: history, tools: setup.tools.map(\.spec), quality: quality) { calls in
            await loop.round(calls)
        }
        guard !result.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { throw .other(code: "tool-loop-no-answer") }
        return ToolLoopResult(result: result, rounds: await loop.rounds, activity: await loop.activity)
    }

    private func nextID() -> String {
        seq += 1
        return "tool-\(seq)"
    }

    private func publish() { onActivity(activity) }

    private func update(_ id: String, _ change: (inout ToolActivity) -> Void) {
        guard let i = activity.firstIndex(where: { $0.id == id }) else { return }
        change(&activity[i])
    }

    /// The gate-checked reply for a payload, or the fixed `withheld` reply if the gate blocks it.
    private func seal(_ payload: ToolPayload) -> (sealed: SealedText?, withheld: Bool) {
        if let s = try? setup.gate.sealToolResult(payload.json, entities: setup.context.entities) { return (s, false) }
        return (try? setup.gate.sealToolResult(ToolPayload.withheld.json, entities: setup.context.entities), true)
    }

    private static func reply(_ sealed: SealedText?) -> ToolReply { sealed.map { .result($0) } ?? .unavailable }

    static func arguments(_ json: String) -> [String: Any] {
        guard let data = json.data(using: .utf8), let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return [:] }
        return obj
    }

    /// One model turn's function calls → one reply each, in order. `final` tells the engine the model must answer next.
    func round(_ calls: [ToolCall]) async -> (replies: [ToolReply], final: Bool) {
        if rounds >= setup.maxRounds {
            var replies: [ToolReply] = []
            for call in calls {
                let out = seal(.limit)
                activity.append(ToolActivity(id: nextID(), tool: String(call.name.prefix(64)), status: .limit, shared: out.sealed?.value))
                replies.append(Self.reply(out.sealed))
            }
            publish()
            return (replies, true)
        }
        rounds += 1
        // Parallel calls in a turn run side by side, so their consent cards show together.
        let ids = calls.map { _ in nextID() }
        let replies = await withTaskGroup(of: (Int, ToolReply).self) { group in
            for (i, call) in calls.enumerated() {
                group.addTask { (i, await self.execute(call, id: ids[i])) }
            }
            var out = [ToolReply](repeating: .unavailable, count: calls.count)
            for await (i, r) in group { out[i] = r }
            return out
        }
        return (replies, false)
    }

    private func execute(_ call: ToolCall, id: String) async -> ToolReply {
        let args = Self.arguments(call.argumentsJSON)
        guard let tool = setup.tools.first(where: { $0.name.rawValue == call.name }) else {
            let out = seal(.unknownTool)
            activity.append(ToolActivity(id: id, tool: String(call.name.prefix(64)), status: .invalid, shared: out.sealed?.value))
            publish()
            return Self.reply(out.sealed)
        }
        activity.append(ToolActivity(id: id, tool: tool.name.rawValue, status: .asking, shared: nil))
        publish()
        let decision: ConsentDecision
        if declined.contains(tool.name) {
            decision = .deny
        } else if setup.alwaysAllow.contains(tool.name) {
            decision = .allow
        } else {
            decision = await setup.broker.decide(ConsentRequest(id: id, tool: tool.name, request: tool.describe(args, setup.context)))
        }
        let payload: ToolPayload
        var status: ToolActivity.Status
        if decision == .deny {
            declined.insert(tool.name)
            payload = .declined
            status = .declined
        } else {
            payload = tool.run(args, setup.context)
            status = .allowed
        }
        let out = seal(payload)
        if out.withheld { status = .withheld }
        update(id) {
            $0.status = status
            $0.shared = out.sealed?.value
        }
        publish()
        return Self.reply(out.sealed)
    }
}
