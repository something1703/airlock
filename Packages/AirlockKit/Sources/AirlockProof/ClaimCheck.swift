import AirlockCore
import AirlockPrompts
import AirlockRestore
import Foundation

// Proof mode, part 2: the `claimcheck.v1` request, its VERDICT / WHY / DO / DONT answer and the grounding display.

/// What Gemini concluded about one claim.
public enum ClaimVerdict: String, Sendable, Hashable, Codable {
    case likelyScam = "LIKELY_SCAM"
    case unclear = "UNCLEAR"
    case likelyLegit = "LIKELY_LEGIT"
}

/// One line of the answer, with where it sits in the model text (UTF-16), for inline grounding citations.
public struct AnswerItem: Sendable, Hashable {
    public let text: String
    public let start: Int
    public let end: Int
}

public struct ParsedCheck: Sendable, Hashable {
    public let verdict: ClaimVerdict
    public let why: [AnswerItem]
    public let dos: [AnswerItem]
    public let donts: [AnswerItem]
}

/// A grounding source as shown: numbered in the order Gemini cited them.
public struct NumberedSource: Sendable, Hashable, Identifiable {
    public let n: Int
    public let title: String
    public let url: URL
    public var id: Int { n }
}

/// One answer line with the real details back in (local only) and its source numbers.
public struct CitedItem: Sendable, Hashable {
    /// The model's own text (placeholders).
    public let modelText: String
    public let restored: RestoreResult
    /// Source numbers supporting this line (inline grounding support).
    public let cites: [Int]
}

/// Gemini's grounded answer for one sealed claim.
public struct ClaimFinding: Sendable, Hashable {
    public let verdict: ClaimVerdict
    public let why: [CitedItem]
    public let dos: [CitedItem]
    public let donts: [CitedItem]
    public let sources: [NumberedSource]
    /// Google's Search Suggestions snippet; must be shown with this finding, unmodified.
    public let searchEntryPointHTML: String?
    public let searchQueries: [String]
    public let modelVersion: String
    public let latency: Duration
}

/// The cloud half of Proof: what is asked, and how the answer is read.
///
/// Guarantees:
/// - The request is a `TaskSpec` built from **fixed vocabulary only** (`TacticID.promptName`, `SenderType.rawValue`);
///   the claim itself travels as `SealedText` through a `SearchGroundedEngine`, which accepts nothing else (INV-1).
/// - Only `http` / `https` sources are ever shown; a source can never become `javascript:`.
public enum ClaimCheck {
    public static let promptID = "claimcheck.v1"

    /// Where `claimcheck.v1` quotes the claims. On Apple platforms the sealed claim and its legend travel in the cloud
    /// user turn (`cloud-user.v1`), exactly as gate-hashed, so the prompt points at it instead of repeating it.
    static let claimPointer = "(the sealed message below, between <<< and >>>)"

    public static func task(prompts: PromptLibrary, tactics: [TacticID], senderType: SenderType) throws(PromptError) -> TaskSpec {
        var seen: Set<TacticID> = []
        let names = tactics.filter { seen.insert($0).inserted }.map(\.promptName)
        let instruction = try prompts.render(
            promptID,
            [
                "sealed_claims": claimPointer, "tactics": names.isEmpty ? "none found" : names.joined(separator: ", "),
                "sender_type": senderType.rawValue,
            ])
        return TaskSpec(id: promptID, instruction: instruction, maxOutputTokens: 1_200)
    }

    private static let header = Rx(#"^[\s>#*_-]*(VERDICT|WHY|DON['’]?T|DO NOT|DO)\b[\s*_]*[:：–-][\s*_]*"#)
    private static let bullet = Rx(#"^[\s>*_-]*(?:[-*•·]|\d+[.)])?\s*"#)
    private static let emphasis = Rx(#"\*\*|__"#)
    private static let semicolon = Rx(#";\s+"#)
    private static let verdictWord = Rx(#"LIKELY[\s_]*SCAM|LIKELY[\s_]*LEGIT|UNCLEAR"#)
    private static let spaces = Rx(#"\s+"#)

    private enum Section { case verdict, why, dos, donts }

    /// Parses the VERDICT / WHY / DO / DONT format. Tolerates markdown, bullets and inline lists.
    public static func parse(_ text: String) -> ParsedCheck {
        var sections: [Section: [AnswerItem]] = [:]
        var current: Section?
        var offset = 0
        for line in text.components(separatedBy: "\n") {
            let ns = line as NSString
            let lineStart = offset
            offset += ns.length + 1
            var body = line
            var bodyStart = lineStart
            if let h = header.first(in: line) {
                let name = ns.substring(with: h.range(at: 1)).uppercased().replacingOccurrences(of: "'", with: "")
                    .replacingOccurrences(of: "’", with: "")
                current =
                    switch name {
                    case "VERDICT": .verdict
                    case "WHY": .why
                    case "DO": .dos
                    default: .donts
                    }
                body = ns.substring(from: h.range.length)
                bodyStart = lineStart + h.range.length
            }
            guard let section = current else { continue }
            let parts = section == .dos || section == .donts ? splitInline(body, start: bodyStart) : [(body, bodyStart)]
            for (part, start) in parts {
                let pns = part as NSString
                let lead = bullet.first(in: part)?.range.length ?? 0
                let clean = JSText.trim(emphasis.replacing(in: pns.substring(from: lead), with: ""))
                if !clean.isEmpty { sections[section, default: []].append(AnswerItem(text: clean, start: start + lead, end: start + pns.length)) }
            }
        }
        let stated = (sections[.verdict] ?? []).map(\.text).joined(separator: " ")
        let source = stated.isEmpty ? text : stated
        var verdict = ClaimVerdict.unclear
        if let m = verdictWord.first(in: source) {
            let word = spaces.replacing(in: (source as NSString).substring(with: m.range).uppercased(), with: "_")
            if word == "LIKELY_SCAM" { verdict = .likelyScam } else if word == "LIKELY_LEGIT" { verdict = .likelyLegit }
        }
        return ParsedCheck(
            verdict: verdict, why: sections[.why] ?? [], dos: Array((sections[.dos] ?? []).prefix(4)),
            donts: Array((sections[.donts] ?? []).prefix(3)))
    }

    private static func splitInline(_ body: String, start: Int) -> [(String, Int)] {
        let ns = body as NSString
        let cuts = semicolon.matches(in: body)
        guard !cuts.isEmpty else { return [(body, start)] }
        var out: [(String, Int)] = []
        var at = 0
        for cut in cuts {
            out.append((ns.substring(with: NSRange(location: at, length: cut.range.location - at)), start + at))
            at = cut.range.location + cut.range.length
        }
        out.append((ns.substring(from: at), start + at))
        return out
    }

    /// An `http` or `https` URL, or nil.
    public static func safeHTTPURL(_ uri: String) -> URL? {
        guard let url = URL(string: uri.trimmingCharacters(in: .whitespacesAndNewlines)), let scheme = url.scheme?.lowercased(),
            scheme == "https" || scheme == "http", url.host?.isEmpty == false
        else { return nil }
        return url
    }

    /// Numbers the usable sources and attaches inline citations to each answer line that a support overlaps.
    public static func cite(modelText: String, items: [AnswerItem], sources: [GroundingSource], supports: [GroundingSupport]) -> (
        sources: [NumberedSource], cites: [[Int]]
    ) {
        var byChunk: [Int: Int] = [:]
        var byURL: [URL: Int] = [:]
        var numbered: [NumberedSource] = []
        for s in sources.sorted(by: { $0.chunkIndex < $1.chunkIndex }) {
            guard let url = safeHTTPURL(s.uri) else { continue }
            let n: Int
            if let known = byURL[url] {
                n = known
            } else {
                n = numbered.count + 1
                byURL[url] = n
                let title = (s.title ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                numbered.append(NumberedSource(n: n, title: title.isEmpty ? (url.host ?? url.absoluteString) : title, url: url))
            }
            byChunk[s.chunkIndex] = n
        }
        var cites = items.map { _ in Set<Int>() }
        let ns = modelText as NSString
        for support in supports {
            let t = JSText.trim(support.text)
            guard !t.isEmpty else { continue }
            let found = ns.range(of: t, options: .literal)
            guard found.location != NSNotFound else { continue }
            let end = found.location + found.length
            for (i, item) in items.enumerated() where item.start < end && found.location < item.end {
                for c in support.chunkIndices { if let n = byChunk[c] { cites[i].insert(n) } }
            }
        }
        return (numbered, cites.map { $0.sorted() })
    }

    /// The finding shown for one grounded answer: parsed, cited, and restored on the device.
    public static func finding(_ grounded: GroundedResult, entities: EntityMap) -> ClaimFinding {
        let text = grounded.result.text
        let parsed = parse(text)
        let items = parsed.why + parsed.dos + parsed.donts
        let (sources, cites) = cite(modelText: text, items: items, sources: grounded.sources, supports: grounded.supports)
        let context = RestoreContext(entities: entities)
        var k = 0
        func wrap(_ xs: [AnswerItem]) -> [CitedItem] {
            xs.map { x in
                defer { k += 1 }
                return CitedItem(modelText: x.text, restored: Restorer.restore(x.text, context: context), cites: k < cites.count ? cites[k] : [])
            }
        }
        return ClaimFinding(
            verdict: parsed.verdict, why: wrap(parsed.why), dos: wrap(parsed.dos), donts: wrap(parsed.donts), sources: sources,
            searchEntryPointHTML: grounded.searchEntryPointHTML, searchQueries: grounded.searchQueries, modelVersion: grounded.result.modelVersion,
            latency: grounded.result.latency)
    }
}
