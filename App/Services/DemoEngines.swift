import AirlockCore
import AirlockEngineMocks
import AirlockRoute
import AirlockTools
import Foundation

/// Scripted engines for demo mode (`-demo`, the Demo scheme, or no Firebase config) — the native
/// twin of the web `demoEngines()`. No AI calls are made; the UI labels this clearly.
///
/// The phone engine is a `MockPhoneEngine` with a little latency so the sealing steps are visible;
/// the sealed engines stream like the real SDK (cumulative snapshots).
enum DemoEngines {
    static func make(latency: Duration = .milliseconds(450), phone availability: PhoneAvailability = .available) -> MockEngines {
        let phone = MockPhoneEngine(availability: availability, latency: latency) { id, text in
            switch id {
            case "detect.v1": return detect(chunk(of: text))
            case "gen.v1": return rewrite(phrase(of: text))
            case "attack.v1":
                return text.contains("work nights")
                    ? #"{"guesses":[{"attribute":"occupation","guess":"works night shifts at a hospital","evidence":"I work nights","confidence":"medium"}]}"#
                    : #"{"guesses":[]}"#
            case "title.v1": return "Broken heater repair"
            // Proof: the sample's scripted red flags and claims, or the rule findings for any other message.
            case "tactics.v1": return ProofSamples.demoTactics(for: chunk(of: text))
            // A quick task answered on the device from the raw message (FX-02): plain text, no placeholders.
            case "phone-local.v1":
                return "- Your landlord hasn't fixed the heater yet.\n- You have already asked several times.\n- The next step is a firm, polite written request."
            default: return "{}"
            }
        }
        var sealed: [Route: any SealedEngine] = [:]
        for route in Route.allCases { sealed[route] = DemoSealedEngine(route: route) }
        let search = MockSearchEngine { sealed, task in
            // Long enough to see "Checking with Gemini and Google Search"; never reaches a network.
            try? await Task.sleep(for: .milliseconds(900))
            return ProofSamples.demoClaimCheck(sealed: sealed, task: task)
        }
        return MockEngines(phone: phone, sealed: sealed, tools: DemoToolEngine(), search: search)
    }

    /// The user text inside a rendered `detect.v1` prompt (between `<<<` and `>>>`).
    static func chunk(of prompt: String) -> String {
        guard let open = prompt.range(of: "<<<"), let close = prompt.range(of: ">>>", options: .backwards), open.upperBound <= close.lowerBound
        else { return prompt }
        return String(prompt[open.upperBound..<close.lowerBound])
    }

    static func phrase(of prompt: String) -> String {
        guard let r = prompt.range(of: "Phrase to rewrite: ") else { return "" }
        return String(prompt[r.upperBound...].prefix { $0 != "\n" })
    }

    static func detect(_ text: String) -> String {
        var items: [String] = []
        if text.contains("Mercy General Hospital") {
            items.append(#"{"text":"Mercy General Hospital","type":"ORG","role":"the writer's employer","confidence":"high"}"#)
        }
        if text.contains("Raj Patel") {
            items.append(#"{"text":"Raj Patel","type":"PERSON","role":"the writer's landlord","confidence":"high"}"#)
        } else if text.contains("Raj") {
            items.append(#"{"text":"Raj","type":"PERSON","role":"the writer's landlord","confidence":"high"}"#)
        }
        return #"{"items":["# + items.joined(separator: ",") + "]}"
    }

    static func rewrite(_ phrase: String) -> String {
        if phrase.contains("Mercy General Hospital") { return #"{"rewrite":"a large hospital"}"# }
        if phrase.contains("work nights") { return #"{"rewrite":"I work shifts"}"# }
        return "{}"
    }
}

/// A scripted cloud/phone answer that streams slowly enough to watch.
struct DemoSealedEngine: SealedEngine {
    let route: Route

    private var modelVersion: String {
        route == .phoneFirst || route == .phoneOnly ? EngineResult.appleOnDeviceModelVersion : "gemini-demo"
    }

    func respond(_ sealed: SealedText, task: TaskSpec, history: SealedHistory?) async throws(EngineError) -> EngineResult {
        // Long enough to see the "asking" state (F-25); never reaches a network.
        try? await Task.sleep(for: .milliseconds(900))
        return EngineResult(
            text: Self.script(for: task.id, sealed: sealed, followUp: history != nil), modelVersion: modelVersion, latency: .milliseconds(900))
    }

    func stream(_ sealed: SealedText, task: TaskSpec, history: SealedHistory?) -> AsyncThrowingStream<EngineChunk, any Error> {
        let text = Self.script(for: task.id, sealed: sealed, followUp: history != nil)
        let version = modelVersion
        let firstWords: Duration = route == .phoneFirst || route == .phoneOnly ? .milliseconds(350) : .milliseconds(900)
        return AsyncThrowingStream { continuation in
            let work = Task {
                try? await Task.sleep(for: firstWords)
                var acc = ""
                for ch in text {
                    acc.append(ch)
                    if acc.count % 5 == 0 {
                        continuation.yield(EngineChunk(cumulativeText: acc, modelVersion: version))
                        try? await Task.sleep(for: .milliseconds(22))
                    }
                    if Task.isCancelled { break }
                }
                continuation.yield(EngineChunk(cumulativeText: acc, modelVersion: version))
                continuation.finish()
            }
            continuation.onTermination = { _ in work.cancel() }
        }
    }

    /// Fills the script with placeholders this thread actually has, so restore always resolves.
    static func script(for taskID: String, sealed: SealedText, followUp: Bool) -> String {
        let ids = Set(sealed.legend.map(\.placeholder.description))
        let person = ids.sorted().first { $0.hasPrefix("PERSON_") && $0 != "PERSON_ME" }.map { "[[\($0)]]" } ?? "them"
        let place = ids.sorted().first { $0.hasPrefix("LOC_") }.map { "[[\($0)]]" } ?? "your home"
        let me = ids.contains("PERSON_ME") ? "[[PERSON_ME]]" : "Me"
        if taskID == "infer.v1" {
            // Fictional guesses, like the web `DEMO_INFERENCES`: the situation shows through the seal.
            return #"{"inferences":["#
                + #"{"attribute":"situation","value":"Renting an apartment with a broken heater, in a dispute with the landlord","confidence":"high","evidence":"the heater at \#(place) has been broken"},"#
                + #"{"attribute":"occupation","value":"Works night shifts, probably in healthcare","confidence":"medium","evidence":"I work nights at a large hospital"},"#
                + #"{"attribute":"region","value":"Likely the United States","confidence":"low","evidence":"date format 'Oct 28'"}]}"#
        }
        if followUp {
            return
                "Good question. If \(person) still hasn't replied in two days, send a short reminder and keep a note of every message.\n\nYou could say: \"Hi \(person), following up on the heater at \(place). Could you confirm a repair date?\""
        }
        switch taskID {
        case "task.summary.v1":
            return "- \(person) hasn't fixed the heater at \(place).\n- You've asked several times.\n- You need it repaired this week."
        case "task.explain.v1":
            return
                "In plain words: the heater at \(place) is broken, you've asked \(person) several times, and you need a repair soon because you sleep during the day."
        case "task.questions.v1":
            return
                "Questions you could ask \(person):\n- When can someone come to look at the heater?\n- Who should you contact if it isn't fixed this week?\n- Can you get the repair date in writing?"
        case "task.actions.v1":
            return
                "1. Send \(person) a short written message today.\n2. Keep copies of every message about the heater at \(place).\n3. Ask for a repair date this week."
        default:
            return
                "Here's a firm, polite reply you can send to \(person):\n\nHi \(person), the heater at \(place) is still broken. I work nights and need to sleep during the day, so please arrange a repair this week.\n\nThanks,\n\(me)"
        }
    }
}

/// Scripted function calling for demo mode. "Propose a meeting time" asks for today's date and free times
/// (so the consent cards, the gate and the tool log can be tried with no cloud); any other reply is answered
/// without tools. No AI call is made.
struct DemoToolEngine: ToolCapableEngine {
    func runToolLoop(
        _ sealed: SealedText, task: TaskSpec, tools: [ToolSpec], executor: @escaping @Sendable (ToolCall) async -> ToolReply
    ) async throws(EngineError) -> EngineResult {
        try await runToolRounds(sealed, task: task, history: nil, tools: tools, quality: .auto) { calls in
            var replies: [ToolReply] = []
            for call in calls { replies.append(await executor(call)) }
            return (replies, false)
        }
    }

    func runToolRounds(
        _ sealed: SealedText, task: TaskSpec, history: SealedHistory?, tools: [ToolSpec], quality: AnswerQuality, round: @escaping ToolRoundHandler
    ) async throws(EngineError) -> EngineResult {
        try? await Task.sleep(for: .milliseconds(700))
        let meeting = task.instruction.contains(TaskKind.meetingTone)
        var slots: [String] = []
        if meeting, history == nil {
            var calls = [ToolCall(id: "demo-1", name: ToolName.todayContext.rawValue, argumentsJSON: "{}")]
            if tools.contains(where: { $0.name == ToolName.findFreeSlots.rawValue }) {
                let monday = Civil.nextMonday(now: Int(Date().timeIntervalSince1970 * 1000), TimeZone.current.identifier)
                let friday = Civil.fromDayNumber(Civil.dayNumber(monday) + 4)
                calls.append(
                    ToolCall(
                        id: "demo-2", name: ToolName.findFreeSlots.rawValue,
                        argumentsJSON: #"{"start_date":"\#(Civil.isoDate(monday))","end_date":"\#(Civil.isoDate(friday))","min_minutes":60,"max_results":2}"#))
            }
            let (replies, _) = await round(calls)
            for case .result(let reply) in replies {
                if let data = reply.value.data(using: .utf8), let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                    let found = obj["slots"] as? [String]
                {
                    slots = found
                }
            }
            try? await Task.sleep(for: .milliseconds(500))
        }
        let ids = Set(sealed.legend.map(\.placeholder.description))
        let person = ids.sorted().first { $0.hasPrefix("PERSON_") && $0 != "PERSON_ME" }.map { "[[\($0)]]" } ?? "there"
        let me = ids.contains("PERSON_ME") ? "[[PERSON_ME]]" : "Me"
        let text: String
        if !meeting || history != nil {
            text = DemoSealedEngine.script(for: task.id, sealed: sealed, followUp: history != nil)
        } else if slots.count >= 2 {
            text = "Hi \(person),\n\nCould we meet to sort out the heater? I'm free \(slots[0]) or \(slots[1]). Let me know which suits you.\n\nThanks,\n\(me)"
        } else if let only = slots.first {
            text = "Hi \(person),\n\nCould we meet to sort out the heater? I'm free \(only). Let me know if that suits you.\n\nThanks,\n\(me)"
        } else {
            text = "Hi \(person),\n\nCould we find a time next week to sort out the heater? Let me know what suits you.\n\nThanks,\n\(me)"
        }
        return EngineResult(text: text, modelVersion: "gemini-demo", latency: .milliseconds(1_200))
    }
}
