import AirlockCore
import AirlockDetect
import Foundation

/// Further mentions of details the detectors already found (port of `web/src/engine/mentions.ts`).
///
/// Guarantees: every returned candidate's `text` is the input's UTF-16 substring at `span`, points at the
/// detail it repeats through `sameAs` (so the merger files it under the same placeholder), and never
/// overlaps a candidate it was given or another one it returns.
enum Mentions {
    /// FX-03 — a detected name's words on their own are the same entity. Every person, organisation and place
    /// found in this message by the model (or the NL tagger) or already known in the thread is searched for
    /// again by its `NameParts`, in any letter case ("later kumar denied it", "Signed: KUMAR",
    /// "rajesh_kumar.pdf"). Vault names are handled by the Vault matcher itself.
    static func expandNames(in text: String, candidates: [Candidate], existing: EntityMap) -> [Candidate] {
        struct Source {
            let canonical: String
            let category: PrivacyCategory
            let forms: [String]
            let role: String?
            let detector: DetectorID
        }
        func named(_ c: PrivacyCategory) -> Bool { c == .person || c == .org || c == .location }
        var sources: [Source] = []
        for c in candidates where c.detector != .vault && c.detector != .pattern && named(c.category) {
            // The NL tagger is a weaker source (Apple-only, no reference-engine equivalent): its repeats stay `.nl` / medium.
            sources.append(
                Source(canonical: c.text, category: c.category, forms: [c.text], role: c.roleHint, detector: c.detector == .nl ? .nl : .llm)
            )
        }
        for e in existing.sorted where e.vaultEntryID == nil && e.action.mustNotEgress && named(e.category) {
            sources.append(
                Source(canonical: e.canonical, category: e.category, forms: e.surfaceForms.sorted(), role: e.roleHint, detector: .llm))
        }
        var taken = candidates.map(\.span)
        var out: [Candidate] = []
        for s in sources {
            for part in NameParts.parts(of: s.forms, category: s.category) {
                for span in FoldedSearch.ranges(of: part.text, in: text, caseSensitive: part.caseSensitive)
                where !taken.contains(where: { $0.overlaps(span) }) {
                    guard let value = text.substring(utf16: span) else { continue }
                    taken.append(span)
                    out.append(
                        Candidate(
                            span: span, text: value, category: s.category, subtype: s.category == .location ? "place" : nil,
                            detector: s.detector, confidence: s.detector == .nl ? .medium : .high, roleHint: s.role, sameAs: s.canonical))
                }
            }
        }
        return out.sorted { $0.span < $1.span }
    }

    /// Candidates for every re-spelled contact / ID / secret the rules already found, pointing at the original.
    static func expandValues(in text: String, candidates: [Candidate]) -> [Candidate] {
        var taken = candidates.map(\.span)
        var out: [Candidate] = []
        let hay = Squeezed(text)
        for c in candidates where c.category == .contact || c.category == .id || c.category == .secret {
            for span in respelledRanges(of: c.text, in: hay) where !taken.contains(where: { $0.overlaps(span) }) {
                guard let value = text.substring(utf16: span) else { continue }
                taken.append(span)
                out.append(
                    Candidate(
                        span: span, text: value, category: c.category, subtype: c.subtype, detector: c.detector, confidence: .high,
                        sameAs: c.text))
            }
        }
        return out
    }

    /// Lower-cased letters and digits only, with the original UTF-16 offset each kept code point came from.
    ///
    /// `at` has one entry per kept code point while `text` is UTF-16, exactly as in the reference engine; the
    /// two only differ for letters outside the BMP, where `respelledRanges` drops a hit it cannot place.
    private static func squeeze(_ s: String) -> (text: [UInt16], at: [Int]) {
        var text: [UInt16] = []
        var at: [Int] = []
        var off = 0
        for scalar in s.unicodeScalars {
            if JSText.isAlphanumeric(scalar) {
                let folded: String
                if scalar.isASCII {
                    folded = String(scalar).lowercased()
                } else {
                    folded = String(scalar).decomposedStringWithCompatibilityMapping.lowercased()
                }
                for u in folded.unicodeScalars where JSText.isAlphanumeric(u) {
                    text.append(contentsOf: u.utf16)
                    at.append(off)
                }
            }
            off += scalar.utf16.count
        }
        return (text, at)
    }

    /// "bob.smith@example.com" → "bob dot smith at example dot com", the way people spell an address out.
    private static func spoken(_ v: String) -> String {
        v.replacingOccurrences(of: "@", with: " at ", options: [.literal]).replacingOccurrences(of: ".", with: " dot ", options: [.literal])
    }

    /// Where a contact, ID or secret shows up again in another spelling (FX-09): different separators
    /// ("4111.1111.1111.1111"), another letter case, line breaks, or an email spelled out. Compared on letters
    /// and digits only; a hit must start and end on a word boundary of the original text. Values shorter than
    /// 8 letters and digits are skipped.
    static func respelledRanges(of value: String, in text: String) -> [TextSpan] {
        respelledRanges(of: value, in: Squeezed(text))
    }

    /// A text prepared for `respelledRanges` (the gate and the pipeline search one text for many values).
    struct Squeezed {
        let units: [UInt16]
        let text: [UInt16]
        let at: [Int]
        init(_ s: String) {
            units = Array(s.utf16)
            (text, at) = Mentions.squeeze(s)
        }
    }

    static func respelledRanges(of value: String, in hay: Squeezed) -> [TextSpan] {
        let units = hay.units
        var needles = [squeeze(value).text]
        if value.contains("@") {
            let s = squeeze(spoken(value)).text
            if !needles.contains(s) { needles.append(s) }
        }
        func alphanumeric(at index: Int) -> Bool { JSText.isAlphanumeric(Unicode.Scalar(units[index])) }
        var out: [TextSpan] = []
        for needle in needles where needle.count >= 8 && needle.count <= hay.text.count {
            var from = 0
            while from + needle.count <= hay.text.count {
                guard let i = firstIndex(of: needle, in: hay.text, from: from) else { break }
                from = i + 1
                let lastIndex = i + needle.count - 1
                guard i < hay.at.count, lastIndex < hay.at.count else { continue }
                let start = hay.at[i]
                let last = hay.at[lastIndex]
                let pair = UTF16.isLeadSurrogate(units[last]) && last + 1 < units.count && UTF16.isTrailSurrogate(units[last + 1])
                let end = last + (pair ? 2 : 1)
                if start > 0, alphanumeric(at: start - 1) { continue }
                if end < units.count, alphanumeric(at: end) { continue }
                if !out.contains(where: { $0.start < end && start < $0.end }) { out.append(TextSpan(start: start, end: end)) }
            }
        }
        return out.sorted { $0.start < $1.start }
    }

    private static func firstIndex(of needle: [UInt16], in hay: [UInt16], from: Int) -> Int? {
        guard let head = needle.first else { return nil }
        var i = from
        let last = hay.count - needle.count
        outer: while i <= last {
            if hay[i] == head {
                var k = 1
                while k < needle.count {
                    if hay[i + k] != needle[k] {
                        i += 1
                        continue outer
                    }
                    k += 1
                }
                return i
            }
            i += 1
        }
        return nil
    }
}
