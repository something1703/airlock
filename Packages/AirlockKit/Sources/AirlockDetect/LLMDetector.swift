import AirlockCore
import AirlockPrompts
import Foundation
import NaturalLanguage

/// What the on-device detector found, and what it couldn't do.
public struct LLMDetectionReport: Sendable, Hashable {
    public var candidates: [Candidate] = []
    /// Chunk indexes the model couldn't parse even after one repair (forced review).
    public var failedChunks: [Int] = []
    /// Chunk indexes Apple's guardrails refused (forced review, highlighted).
    public var refusedChunks: [Int] = []
    /// Model "found" text that isn't in the input — dropped (local metric only).
    public var hallucinatedDropped = 0
    /// Names, organisations or places the model reported that could not be found in the text, or whose type
    /// label was unusable (FX-05). Any value above zero forces review (`ReviewReason.modelUnclear`).
    public var unclear = 0
    public var repairsUsed = 0
    /// Set if the phone model was unavailable; detection fell back to rules.
    public var unavailable: PhoneAvailability?
    public var chunkCount = 0
    /// `detect.v2`: the model's own "a large hospital" phrase for an ORG / LOCATION / HEALTH item, by
    /// `LLMDetector.generalKey`. Unchecked: the pipeline shape-checks it and the Sealer validates it before use.
    public var generals: [String: String] = [:]

    /// An empty report: no model has read anything (FX-02 rules-only draft).
    public init() {}

    public var isComplete: Bool { failedChunks.isEmpty && refusedChunks.isEmpty && unavailable == nil }
}

/// D4 — on-device LLM entity detection (`docs/03-PRIVACY-ENGINE.md` §5.4, prompt `detect.v1`).
///
/// Guarantees:
/// - Uses only a `PhoneOnlyEngine` (INV-3).
/// - **Every returned candidate's text is an exact substring of the input at its span.**
///   Items the model invented are dropped; never trusted.
/// - Broken JSON gets exactly one `detect-repair.v1` attempt; `contextTooLong` halves the
///   chunk (at most twice); refusals and failures are reported, never silently ignored.
public struct LLMDetector: Sendable {
    public static let detectV1 = "detect.v1"
    public static let detectV2 = "detect.v2"

    public let engine: any PhoneOnlyEngine
    public let prompts: PromptLibrary
    public let budgetTokens: Int
    /// `detect.v1` (JSON, default) or `detect.v2` (one line per detail). Both replies parse either way.
    public let promptID: String
    private let masks: [Candidate]

    /// - Parameter masks: rule hits to hide from the model in a `detect.v2` prompt (`[email]`, `[phone]`, `[id]`…) so it
    ///   doesn't write them back out. Ignored for `detect.v1`, which sees the text as written.
    public init(engine: any PhoneOnlyEngine, prompts: PromptLibrary, budgetTokens: Int, promptID: String = LLMDetector.detectV1, masks: [Candidate] = []) {
        self.engine = engine
        self.prompts = prompts
        self.budgetTokens = budgetTokens
        self.promptID = promptID
        self.masks = promptID == Self.detectV2 ? masks : []
    }

    /// Key into `LLMDetectionReport.generals`.
    public static func generalKey(_ category: PrivacyCategory, _ text: String) -> String { "\(category.rawValue):\(text.lowercased())" }

    public func detect(in text: String, progress: @Sendable (_ section: Int, _ of: Int) -> Void = { _, _ in }) async -> LLMDetectionReport {
        var report = LLMDetectionReport()
        let availability = await engine.availability()
        guard availability == .available else {
            report.unavailable = availability
            return report
        }
        let chunks = Chunker.chunks(text, budgetTokens: budgetTokens)
        report.chunkCount = chunks.count
        var seen: Set<String> = []
        for chunk in chunks {
            if Task.isCancelled { break }
            progress(chunk.index + 1, chunks.count)
            let outcome = await run(chunk, fullText: text, depth: 0, report: &report)
            if case .stop = outcome { break }
            for c in outcome.candidates {
                let key = "\(c.span.start):\(c.span.end):\(c.category.rawValue)"
                if seen.insert(key).inserted { report.candidates.append(c) }
            }
        }
        report.candidates.sort { $0.span < $1.span }
        return report
    }

    enum Outcome {
        case found([Candidate])
        case stop
        var candidates: [Candidate] { if case .found(let c) = self { c } else { [] } }
    }

    private func run(_ chunk: Chunk, fullText: String, depth: Int, report: inout LLMDetectionReport) async -> Outcome {
        let prompt: PhonePrompt
        do throws(PromptError) {
            prompt = PhonePrompt(promptID: promptID, text: try prompts.render(promptID, ["chunk": Self.maskChunk(chunk, masks: masks)]))
        } catch {
            report.failedChunks.append(chunk.index)
            return .found([])
        }
        let output: String
        do throws(EngineError) {
            output = try await engine.respond(prompt, options: .analysis).text
        } catch {
            return await handle(error, chunk: chunk, fullText: fullText, depth: depth, report: &report)
        }
        if let items = Self.parse(output) { return .found(locate(items, in: chunk, report: &report)) }

        // One repair attempt, then give up on this chunk (rules + forced review cover it).
        report.repairsUsed += 1
        guard let repairText = try? prompts.render("detect-repair.v1", ["broken": output]) else {
            report.failedChunks.append(chunk.index)
            return .found([])
        }
        let repaired: String
        do throws(EngineError) {
            repaired = try await engine.respond(PhonePrompt(promptID: "detect-repair.v1", text: repairText), options: .analysis).text
        } catch {
            return await handle(error, chunk: chunk, fullText: fullText, depth: depth, report: &report)
        }
        if let items = Self.parse(repaired) { return .found(locate(items, in: chunk, report: &report)) }
        report.failedChunks.append(chunk.index)
        return .found([])
    }

    private func handle(_ error: EngineError, chunk: Chunk, fullText: String, depth: Int, report: inout LLMDetectionReport) async -> Outcome
    {
        switch error {
        case .contextTooLong where depth < 2:
            var found: [Candidate] = []
            for half in Chunker.halve(chunk, in: fullText) where half.span != chunk.span {
                let o = await run(half, fullText: fullText, depth: depth + 1, report: &report)
                if case .stop = o { return .stop }
                found += o.candidates
            }
            return .found(found)
        case .refused:
            report.refusedChunks.append(chunk.index)
            return .found([])
        case .unavailable(let a):
            report.unavailable = a
            return .stop
        case .cancelled:
            return .stop
        default:
            report.failedChunks.append(chunk.index)
            return .found([])
        }
    }

    // MARK: Parsing

    struct Item: Hashable {
        let text: String
        let type: String
        let role: String?
        let sameAs: String?
        let confidence: Confidence
        let general: String?
    }

    /// `detect.v2` reply: `TYPE | exact text | role | general`, one per line, `?TYPE` when unsure, `END` last. Returns nil
    /// when the reply holds neither a line in that form nor `END` (so it can be repaired). A bare `END` is a valid
    /// "nothing found".
    static func parseLines(_ output: String) -> [Item]? {
        var items: [Item] = []
        var sawEnd = false
        var sawLine = false
        func dash(_ f: String?) -> String? { f.flatMap { $0.isEmpty || $0 == "-" ? nil : $0 } }
        for raw in output.split(whereSeparator: \.isNewline) {
            let line = raw.trimmingCharacters(in: .whitespacesAndNewlines).replacing(/^[-*•]\s+/, with: "")
            if line.isEmpty { continue }
            if line.uppercased() == "END" {
                sawEnd = true
                break
            }
            guard let m = line.wholeMatch(of: /(\??)\s*([A-Za-z_ ]+?)\s*\|(.*)/) else { continue }
            sawLine = true
            let fields = m.3.split(separator: "|", omittingEmptySubsequences: false).map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            let text = fields.first ?? ""
            if text.isEmpty { continue }
            items.append(
                Item(
                    text: text, type: String(m.2).uppercased(), role: dash(fields.count > 1 ? fields[1] : nil), sameAs: nil,
                    confidence: m.1.isEmpty ? .high : .low, general: dash(fields.count > 2 ? fields[2] : nil)))
        }
        return sawLine || sawEnd ? items : nil
    }

    /// Lenient: strips code fences, takes the first balanced `{…}`, ignores unknown keys. Tries the v2 line form first.
    static func parse(_ output: String) -> [Item]? {
        if let lines = parseLines(output) { return lines }
        guard let json = firstJSONObject(in: output), let data = json.data(using: .utf8),
            let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
            let items = obj["items"] as? [Any]
        else { return nil }
        return items.compactMap { any in
            guard let d = any as? [String: Any], let text = d["text"] as? String, let type = d["type"] as? String,
                !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            else { return nil }
            let conf = (d["confidence"] as? String).flatMap { Confidence(rawValue: $0.lowercased()) } ?? .medium
            let general = (d["general"] as? String).map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.flatMap { $0.isEmpty ? nil : $0 }
            return Item(text: text, type: type.uppercased(), role: d["role"] as? String, sameAs: d["same_as"] as? String, confidence: conf, general: general)
        }
    }

    package static func firstJSONObject(in s: String) -> String? {
        let chars = Array(s.utf16)
        guard let start = chars.firstIndex(of: UInt16(UInt8(ascii: "{"))) else { return nil }
        var depth = 0
        var inString = false
        var escaped = false
        for i in start..<chars.count {
            let c = chars[i]
            if inString {
                if escaped {
                    escaped = false
                } else if c == UInt16(UInt8(ascii: "\\")) {
                    escaped = true
                } else if c == UInt16(UInt8(ascii: "\"")) {
                    inString = false
                }
                continue
            }
            switch c {
            case UInt16(UInt8(ascii: "\"")): inString = true
            case UInt16(UInt8(ascii: "{")): depth += 1
            case UInt16(UInt8(ascii: "}")):
                depth -= 1
                if depth == 0 { return String(decoding: chars[start...i], as: UTF16.self) }
            default: break
            }
        }
        return nil
    }

    /// Exact label, else by containment ("FULL_NAME", "PERSON NAME" → person). Nil if nothing fits.
    static func category(_ type: String) -> PrivacyCategory? {
        switch type {
        case "PERSON", "NAME": return .person
        case "ORG", "ORGANIZATION", "ORGANISATION", "COMPANY": return .org
        case "LOCATION", "LOC", "PLACE", "ADDRESS": return .location
        case "CONTACT", "EMAIL", "PHONE": return .contact
        case "ID", "NUMBER": return .id
        case "DATE", "DOB": return .date
        case "HEALTH", "MEDICAL": return .health
        case "SECRET", "PASSWORD": return .secret
        default: break
        }
        let words = Set(type.unicodeScalars.split { !("A"..."Z").contains($0) }.map { String(String.UnicodeScalarView($0)) })
        if words.isEmpty { return nil }
        func has(_ w: String...) -> Bool { w.contains(where: words.contains) }
        if has("DOB", "BIRTH", "BIRTHDAY", "BIRTHDATE") { return .date }
        if has("PERSON", "NAME", "PEOPLE", "INDIVIDUAL") { return .person }
        if has("ORG", "ORGANIZATION", "ORGANISATION", "COMPANY", "EMPLOYER", "INSTITUTION") { return .org }
        // Contact before location: "EMAIL ADDRESS" is a contact, not a place.
        if has("EMAIL", "PHONE", "CONTACT", "URL", "HANDLE") { return .contact }
        if has("LOCATION", "LOC", "PLACE", "ADDRESS", "CITY", "STREET") { return .location }
        if has("PASSWORD", "SECRET", "PIN", "OTP") { return .secret }
        if has("ID", "NUMBER", "ACCOUNT") { return .id }
        if has("DATE") { return .date }
        if has("HEALTH", "MEDICAL", "DIAGNOSIS", "CONDITION") { return .health }
        return nil
    }

    private final class Shapes: @unchecked Sendable {
        // NSRegularExpression is immutable and thread-safe. `\s` and `\d` are spelled out because ICU's are wider
        // than JavaScript's (docs/API-NOTES.md, "Porting the reference engine").
        static let shared = Shapes()
        static let space = #"[\t\n\u000B\f\r    -     　﻿]"#
        /// A leading courtesy title ("Mr. ", "Dr ").
        let title = try? NSRegularExpression(
            pattern: #"^(?:mr|mrs|ms|miss|mx|dr|prof|sir|madam|shri|smt|sri)\.?"# + space + "+", options: [.caseInsensitive])
        let duration = try? NSRegularExpression(
            pattern: #"^(?:(?:about|around|within|over|under|nearly|almost)"# + space + #"+)?"#
                + #"(?:[0-9]+|a|an|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|few|several|couple of)"#
                + space + #"*(?:-"# + space + #"*)?(?:second|minute|hour|day|night|week|fortnight|month|quarter|year|decade)s?\z"#,
            options: [.caseInsensitive])
        /// A single capitalised word or two to four of them: shaped like a person's name.
        let nameShaped = try? NSRegularExpression(
            pattern: #"^(?:\p{Lu}[\p{L}\p{M}'’.-]*)(?:"# + space + #"+\p{Lu}[\p{L}\p{M}'’.-]*){0,3}\z"#)

        func test(_ regex: NSRegularExpression?, _ s: String) -> Bool {
            guard let regex else { return false }
            return regex.firstMatch(in: s, range: NSRange(location: 0, length: (s as NSString).length)) != nil
        }
    }

    /// "14 days", "two weeks": a length of time, not a date — it identifies nobody.
    static func isDuration(_ s: String) -> Bool { Shapes.shared.test(Shapes.shared.duration, JSText.trim(s)) }

    static func startsWithTitle(_ s: String) -> Bool { Shapes.shared.test(Shapes.shared.title, s) }

    /// `s` without a leading courtesy title.
    static func withoutTitle(_ s: String) -> String {
        guard let regex = Shapes.shared.title else { return s }
        let ns = s as NSString
        guard let m = regex.firstMatch(in: s, range: NSRange(location: 0, length: ns.length)) else { return s }
        return ns.substring(from: m.range.length)
    }

    /// Turns what the model returned into candidates, each an exact substring of the chunk.
    private func locate(_ items: [Item], in chunk: Chunk, report: inout LLMDetectionReport) -> [Candidate] {
        var out: [Candidate] = []
        for item in items {
            // A mask token ("[email]") the model echoed back is not a detail.
            let t = JSText.trim(item.text)
            if t.hasPrefix("["), t.hasSuffix("]"), t.utf16.count >= 2, !t.dropFirst().dropLast().contains("]") { continue }
            guard var category = Self.category(item.type) else {
                // An unusable label on something name-shaped must not vanish silently (FX-05).
                if Shapes.shared.test(Shapes.shared.nameShaped, t) { report.unclear += 1 }
                continue
            }
            // A "health" label on a person-shaped name ("Dr Mehta") is a person; Balanced would otherwise keep it.
            if category == .health, Self.startsWithTitle(t) { category = .person }
            // A length of time is not a date; an amount of money is not an ID. Both identify nobody.
            if category == .date, Self.isDuration(item.text) { continue }
            if category == .id, MoneyBucketer.find(in: t).contains(where: { $0.span.start == 0 && $0.span.end == t.utf16.count }) { continue }
            let ranges = Self.occurrences(of: item.text, in: chunk.text)
            guard !ranges.isEmpty else {
                report.hallucinatedDropped += 1
                if category == .person || category == .org || category == .location { report.unclear += 1 }
                continue
            }
            if let g = item.general, category == .org || category == .location || category == .health {
                let k = Self.generalKey(category, item.text)
                if report.generals[k] == nil { report.generals[k] = g }
            }
            // Only a date the model called a birth date is one; any other date keeps the plain subtype.
            let subtype: String? =
                switch category {
                case .location: item.text.unicodeScalars.contains(where: JSText.isNumber) ? "address" : "place"
                case .date: item.type.contains("DOB") || item.type.contains("BIRTH") ? "dob" : "date"
                default: nil
                }
            for r in ranges {
                guard let value = chunk.text.substring(utf16: r) else { continue }
                out.append(
                    Candidate(
                        span: TextSpan(start: chunk.span.start + r.start, end: chunk.span.start + r.end), text: value, category: category,
                        subtype: subtype, detector: .llm, confidence: item.confidence, roleHint: item.role, sameAs: item.sameAs))
            }
        }
        return out
    }

    /// The chunk as the model sees it for `detect.v2`: contact, ID and secret hits the rules already found become `[email]`,
    /// `[phone]`, `[id]`, `[secret]`. Locating spans still uses the original chunk text. With no masks, unchanged.
    static func maskChunk(_ chunk: Chunk, masks: [Candidate]) -> String {
        let inside = masks.filter {
            ($0.category == .contact || $0.category == .id || $0.category == .secret)
                && $0.span.start >= chunk.span.start && $0.span.end <= chunk.span.end
        }
        .sorted { $0.span.start != $1.span.start ? $0.span.start < $1.span.start : $0.span.end > $1.span.end }
        if inside.isEmpty { return chunk.text }
        let ns = chunk.text as NSString
        var out = ""
        var at = chunk.span.start
        for c in inside {
            if c.span.start < at { continue }  // overlaps a mask already applied
            out += ns.substring(with: NSRange(location: at - chunk.span.start, length: c.span.start - at))
            out += Self.maskToken(c)
            at = c.span.end
        }
        return out + ns.substring(from: at - chunk.span.start)
    }

    private static func maskToken(_ c: Candidate) -> String {
        switch c.category {
        case .contact:
            switch c.subtype {
            case "email": "[email]"
            case "phone": "[phone]"
            case "url": "[link]"
            case "handle": "[handle]"
            default: "[contact]"
            }
        case .secret: "[secret]"
        default: "[id]"
        }
    }

    /// Word-bounded occurrences of what the model returned. Tried in order, first hit wins: exact; lower-cased;
    /// folded (case, accents, width, any run of whitespace incl. line breaks, curly apostrophes); the same without
    /// a leading title ("Mr. Rajesh Kumar" → "Rajesh Kumar").
    static func occurrences(of needle: String, in hay: String) -> [TextSpan] {
        let original = hay as NSString
        func scan(_ h: NSString, _ n: String) -> [TextSpan] {
            let length = (n as NSString).length
            guard length > 0 else { return [] }
            var out: [TextSpan] = []
            var from = 0
            while from < h.length {
                let r = h.range(of: n, options: [.literal], range: NSRange(location: from, length: h.length - from))
                guard r.location != NSNotFound else { break }
                if FoldedSearch.isBoundary(original, at: r.location - 1), FoldedSearch.isBoundary(original, at: r.location + length) {
                    out.append(TextSpan(start: r.location, end: r.location + length))
                }
                from = r.location + length
            }
            return out
        }
        let exact = scan(original, needle)
        if !exact.isEmpty { return exact }
        let lower = hay.lowercased() as NSString
        let ci = lower.length == original.length ? scan(lower, needle.lowercased()) : []
        if !ci.isEmpty { return ci }
        var straight = needle
        for q in ["\u{2018}", "\u{2019}", "\u{02BC}", "\u{2032}"] { straight = straight.replacingOccurrences(of: q, with: "'", options: [.literal]) }
        for q in ["\u{201C}", "\u{201D}"] { straight = straight.replacingOccurrences(of: q, with: "\"", options: [.literal]) }
        let folded = FoldedSearch.ranges(of: straight, in: hay)
        if !folded.isEmpty { return folded }
        let bare = withoutTitle(straight)
        guard bare.utf16.count != straight.utf16.count, JSText.trim(bare).utf16.count >= 2 else { return [] }
        return FoldedSearch.ranges(of: bare, in: hay)
    }
}

/// D3 — Apple NaturalLanguage name tagger (flag `nltagger_enabled`; rule question Q-1).
///
/// Guarantees: deterministic for a given OS; `.medium` confidence; the app works fully with it off.
public enum NLDetector {
    public static func detect(in text: String) -> [Candidate] {
        let tagger = NLTagger(tagSchemes: [.nameType])
        tagger.string = text
        var out: [Candidate] = []
        let options: NLTagger.Options = [.omitPunctuation, .omitWhitespace, .joinNames]
        tagger.enumerateTags(in: text.startIndex..<text.endIndex, unit: .word, scheme: .nameType, options: options) { tag, range in
            let category: PrivacyCategory? =
                switch tag {
                case .personalName: .person
                case .placeName: .location
                case .organizationName: .org
                default: nil
                }
            if let category {
                out.append(
                    Candidate(
                        span: TextSpan(NSRange(range, in: text)), text: String(text[range]), category: category,
                        subtype: category == .location ? "place" : nil, detector: .nl, confidence: .medium))
            }
            return true
        }
        return out
    }
}
