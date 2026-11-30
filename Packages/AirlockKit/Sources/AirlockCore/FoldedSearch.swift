import Foundation

/// Case-, diacritic- and width-insensitive, word-bounded search, shared by the Vault
/// matcher (D1), the egress gate (G1/G2/G5) and the restore fidelity check.
///
/// Guarantees: a hit never starts or ends inside a word — the code point before and
/// after must not be a letter, digit or combining mark — so "Raj" matches "Raj's" and
/// "Raj," but never "Rajesh". Whitespace inside the needle matches any run of
/// whitespace in the haystack. All spans are UTF-16 offsets into the original text.
///
/// Folding is the reference engine's (`web/src/engine/foldedSearch.ts`), not Foundation's
/// compare options: each code point is NFKD-decomposed, marks whose script is "Inherited"
/// (Latin/Greek/Cyrillic accents, Arabic harakat) are dropped, and the rest is lower-cased.
/// Marks that belong to a script — the vowel signs, viramas and nuktas of Devanagari,
/// Bengali, Tamil and other Indic scripts — are letters and stay (FX-04), so "राम" never
/// matches "रोम". Foundation's `.diacriticInsensitive` strips those too.
public enum FoldedSearch {
    /// All non-overlapping hits of `needle` in `haystack`, left to right.
    /// `caseSensitive: true` keeps diacritic/width folding but requires exact letter case
    /// (used for everyday-word names so "Will" the name doesn't match "will" the verb).
    ///
    /// `prefolded` (made from the same `haystack`) saves folding it again for every needle.
    public static func ranges(of needle: String, in haystack: String, caseSensitive: Bool = false, prefolded: Prefolded? = nil) -> [TextSpan] {
        let tokens = FoldCache.shared.tokens(needle, keepCase: caseSensitive)
        guard !tokens.isEmpty else { return [] }
        let f = prefolded?.folded(keepCase: caseSensitive) ?? FoldCache.shared.folded(haystack, keepCase: caseSensitive)
        var results: [TextSpan] = []
        f.text.withUnsafeBufferPointer { text in
            // Cheap reject (the reference engine's `includes`): `firstMatch` returns nil as soon as the first token
            // occurs nowhere, without looking at the other tokens.
            var searchStart = 0
            while searchStart < text.count {
                guard let (fs, fe) = firstMatch(tokens, in: text, from: searchStart), fe > fs else { break }
                let start = f.starts[fs]
                let end = f.ends[fe - 1]
                if isBoundary(f.original, at: start - 1), isBoundary(f.original, at: end) {
                    results.append(TextSpan(start: start, end: end))
                    searchStart = fe
                } else {
                    // Step a whole code point, as the reference engine does (a token never starts inside a surrogate pair).
                    searchStart = fs + (UTF16.isLeadSurrogate(text[fs]) ? 2 : 1)
                }
            }
        }
        return results
    }

    /// A haystack folded once, for callers that search it for many needles (the egress gate).
    ///
    /// Guarantees: `ranges(of:in:caseSensitive:prefolded:)` returns exactly what it returns without it; each
    /// folded form is computed at most once, on first use, and is safe to share between tasks.
    public final class Prefolded: @unchecked Sendable {
        public let haystack: String
        private let lock = NSLock()
        private var sensitive: Folded?
        private var insensitive: Folded?

        public init(_ haystack: String) { self.haystack = haystack }

        fileprivate func folded(keepCase: Bool) -> Folded {
            lock.withLock {
                if let hit = keepCase ? sensitive : insensitive { return hit }
                let value = Folded(haystack, keepCase: keepCase)
                if keepCase { sensitive = value } else { insensitive = value }
                return value
            }
        }
    }

    /// The needle as the reference engine searches for it: split on whitespace, each piece folded.
    fileprivate static func foldedTokens(_ needle: String, keepCase: Bool) -> [[UInt16]] {
        JSText.splitOnWhitespace(needle).map { Array(fold($0, keepCase: keepCase).utf16) }.filter { !$0.isEmpty }
    }

    /// Whether `needle` occurs anywhere in `haystack` (word-bounded, folded).
    public static func contains(_ needle: String, in haystack: String, caseSensitive: Bool = false) -> Bool {
        !ranges(of: needle, in: haystack, caseSensitive: caseSensitive).isEmpty
    }

    /// Lowercased (unless `keepCase`), accent-stripped, width-folded form — for comparing names.
    public static func fold(_ s: String, keepCase: Bool = false) -> String {
        var out = String.UnicodeScalarView()
        for scalar in s.unicodeScalars { foldScalar(scalar, keepCase: keepCase, into: &out) }
        return String(out)
    }

    /// True if the code point at UTF-16 `index` is outside the string or is not part of a word
    /// (letter, mark or number).
    package static func isBoundary(_ ns: NSString, at index: Int) -> Bool {
        guard index >= 0, index < ns.length else { return true }
        var i = index
        let unit = ns.character(at: i)
        if UTF16.isTrailSurrogate(unit), i > 0, UTF16.isLeadSurrogate(ns.character(at: i - 1)) { i -= 1 }
        let first = ns.character(at: i)
        if UTF16.isLeadSurrogate(first), i + 1 < ns.length, UTF16.isTrailSurrogate(ns.character(at: i + 1)) {
            return !JSText.isWordScalar(JSText.scalar(lead: first, trail: ns.character(at: i + 1)))
        }
        return !JSText.isWordScalar(Unicode.Scalar(first))
    }

    static func isBoundary(_ units: [UInt16], at index: Int) -> Bool {
        guard index >= 0, index < units.count else { return true }
        var i = index
        if UTF16.isTrailSurrogate(units[i]), i > 0, UTF16.isLeadSurrogate(units[i - 1]) { i -= 1 }
        let first = units[i]
        if UTF16.isLeadSurrogate(first), i + 1 < units.count, UTF16.isTrailSurrogate(units[i + 1]) {
            return !JSText.isWordScalar(JSText.scalar(lead: first, trail: units[i + 1]))
        }
        return !JSText.isWordScalar(Unicode.Scalar(first))
    }

    // MARK: - Folding

    private static func foldScalar(_ scalar: Unicode.Scalar, keepCase: Bool, into out: inout String.UnicodeScalarView) {
        if scalar.isASCII {
            let v = scalar.value
            if !keepCase, v >= 0x41, v <= 0x5A, let lower = Unicode.Scalar(v + 0x20) { out.append(lower) } else { out.append(scalar) }
            return
        }
        out.append(contentsOf: FoldCache.shared.foldedScalar(scalar, keepCase: keepCase))
    }

    /// NFKD, accents (marks of script "Inherited") removed, then lower-cased unless `keepCase`.
    fileprivate static func computeFold(_ scalar: Unicode.Scalar, keepCase: Bool) -> [Unicode.Scalar] {
        let decomposed = String(String.UnicodeScalarView([scalar])).decomposedStringWithCompatibilityMapping
        var kept = String.UnicodeScalarView()
        for s in decomposed.unicodeScalars where !(JSText.isMark(s) && JSText.isInheritedScript(s)) { kept.append(s) }
        let folded = keepCase ? String(kept) : String(kept).lowercased()
        return Array(folded.unicodeScalars)
    }

    fileprivate final class Folded: Sendable {
        /// The folded text as UTF-16 units.
        let text: [UInt16]
        /// For each folded unit: the original offset where its source code point starts…
        let starts: [Int]
        /// …and where it ends.
        let ends: [Int]
        let original: [UInt16]

        init(_ s: String, keepCase: Bool) {
            var text: [UInt16] = []
            var starts: [Int] = []
            var ends: [Int] = []
            let count = s.utf16.count
            text.reserveCapacity(count)
            starts.reserveCapacity(count)
            ends.reserveCapacity(count)
            var off = 0
            var buffer = String.UnicodeScalarView()
            for scalar in s.unicodeScalars {
                let width = scalar.utf16.count
                if scalar.isASCII {
                    let v = UInt16(scalar.value)
                    text.append(!keepCase && v >= 0x41 && v <= 0x5A ? v + 0x20 : v)
                    starts.append(off)
                    ends.append(off + 1)
                } else {
                    buffer.removeAll(keepingCapacity: true)
                    FoldedSearch.foldScalar(scalar, keepCase: keepCase, into: &buffer)
                    for f in buffer {
                        for unit in f.utf16 {
                            text.append(unit)
                            starts.append(off)
                            ends.append(off + width)
                        }
                    }
                }
                off += width
            }
            self.text = text
            self.starts = starts
            self.ends = ends
            self.original = Array(s.utf16)
        }
    }

    /// Per-code-point fold results and the last few folded haystacks (the gate searches the same
    /// text once per protected term).
    fileprivate final class FoldCache: @unchecked Sendable {
        static let shared = FoldCache()
        private let lock = NSLock()
        private var scalars: [UInt64: [Unicode.Scalar]] = [:]
        private var recent: [(key: String, keepCase: Bool, value: Folded)] = []
        private var needles: [[UInt8]: [[UInt16]]] = [:]

        /// Folded tokens of a needle (terms are searched for again and again).
        func tokens(_ needle: String, keepCase: Bool) -> [[UInt16]] {
            var key = Array(needle.utf8)
            key.append(keepCase ? 1 : 0)
            if let hit = lock.withLock({ needles[key] }) { return hit }
            let value = FoldedSearch.foldedTokens(needle, keepCase: keepCase)
            lock.withLock {
                if needles.count > 4_096 { needles.removeAll(keepingCapacity: true) }
                needles[key] = value
            }
            return value
        }

        func foldedScalar(_ scalar: Unicode.Scalar, keepCase: Bool) -> [Unicode.Scalar] {
            let key = UInt64(scalar.value) << 1 | (keepCase ? 1 : 0)
            lock.lock()
            if let hit = scalars[key] {
                lock.unlock()
                return hit
            }
            lock.unlock()
            let value = FoldedSearch.computeFold(scalar, keepCase: keepCase)
            lock.withLock { scalars[key] = value }
            return value
        }

        /// Compared by bytes: `==` on String treats canonically equivalent text as equal, but its offsets differ.
        private static func sameBytes(_ a: String, _ b: String) -> Bool {
            var (a, b) = (a, b)
            return a.withUTF8 { x in
                b.withUTF8 { y in
                    guard x.count == y.count else { return false }
                    guard let px = x.baseAddress, let py = y.baseAddress else { return true }
                    return memcmp(px, py, x.count) == 0
                }
            }
        }

        func folded(_ s: String, keepCase: Bool) -> Folded {
            let cached: Folded? = lock.withLock {
                recent.last { $0.keepCase == keepCase && Self.sameBytes($0.key, s) }?.value
            }
            if let cached { return cached }
            let value = Folded(s, keepCase: keepCase)
            lock.withLock {
                recent.append((s, keepCase, value))
                if recent.count > 8 { recent.removeFirst() }
            }
            return value
        }
    }

    // MARK: - Matching

    /// Leftmost match of `tokens[0] \s+ tokens[1] …` at or after `from`, as (start, end) in folded units.
    private static func firstMatch(_ tokens: [[UInt16]], in text: UnsafeBufferPointer<UInt16>, from: Int) -> (Int, Int)? {
        let first = tokens[0]
        guard !first.isEmpty, text.count >= first.count else { return nil }
        let head = first[0]
        var i = from
        let last = text.count - first.count
        while i <= last {
            if text[i] == head, matches(first, in: text, at: i), let end = rest(tokens, 1, in: text, at: i + first.count) {
                return (i, end)
            }
            i += 1
        }
        return nil
    }

    private static func matches(_ token: [UInt16], in text: UnsafeBufferPointer<UInt16>, at index: Int) -> Bool {
        guard index + token.count <= text.count else { return false }
        var k = 0
        while k < token.count {
            if text[index + k] != token[k] { return false }
            k += 1
        }
        return true
    }

    /// The remaining tokens, each after one or more whitespace units (greedy, backtracking like `\s+`).
    private static func rest(_ tokens: [[UInt16]], _ n: Int, in text: UnsafeBufferPointer<UInt16>, at index: Int) -> Int? {
        guard n < tokens.count else { return index }
        var ws = index
        while ws < text.count, JSText.isWhitespace(text[ws]) { ws += 1 }
        while ws > index {
            if matches(tokens[n], in: text, at: ws), let end = rest(tokens, n + 1, in: text, at: ws + tokens[n].count) { return end }
            ws -= 1
        }
        return nil
    }
}

/// The character classes the reference engine's JavaScript regular expressions use, so the Swift
/// engine splits, trims and classifies text identically (`\s`, `\p{L}`, `\p{M}`, `\p{N}`, `\p{P}`, `\p{S}`).
///
/// Guarantees: pure functions of the Unicode data shipped with the OS; no locale.
package enum JSText {
    /// JavaScript `\s` (WhiteSpace + LineTerminator), on one UTF-16 unit.
    package static func isWhitespace(_ u: UInt16) -> Bool {
        switch u {
        case 0x09...0x0D, 0x20, 0xA0, 0x1680, 0x2000...0x200A, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000, 0xFEFF: true
        default: false
        }
    }

    package static func isWhitespace(_ s: Unicode.Scalar) -> Bool { s.value <= 0xFFFF && isWhitespace(UInt16(s.value)) }

    /// `s.trim()`.
    package static func trim(_ s: String) -> String {
        let scalars = Array(s.unicodeScalars)
        var a = 0
        var b = scalars.count
        while a < b, isWhitespace(scalars[a]) { a += 1 }
        while b > a, isWhitespace(scalars[b - 1]) { b -= 1 }
        return String(String.UnicodeScalarView(scalars[a..<b]))
    }

    /// `s.split(/\s+/u)` without the empty pieces.
    package static func splitOnWhitespace(_ s: String) -> [String] {
        split(s) { isWhitespace($0) }
    }

    /// Splits on runs of scalars matching `isSeparator`, dropping empty pieces.
    package static func split(_ s: String, where isSeparator: (Unicode.Scalar) -> Bool) -> [String] {
        var out: [String] = []
        var current = String.UnicodeScalarView()
        for scalar in s.unicodeScalars {
            if isSeparator(scalar) {
                if !current.isEmpty { out.append(String(current)) }
                current = String.UnicodeScalarView()
            } else {
                current.append(scalar)
            }
        }
        if !current.isEmpty { out.append(String(current)) }
        return out
    }

    package static func scalar(lead: UInt16, trail: UInt16) -> Unicode.Scalar? {
        Unicode.Scalar(0x10000 + ((UInt32(lead) - 0xD800) << 10) + (UInt32(trail) - 0xDC00))
    }

    package static func isLetter(_ s: Unicode.Scalar) -> Bool {
        switch s.properties.generalCategory {
        case .uppercaseLetter, .lowercaseLetter, .titlecaseLetter, .modifierLetter, .otherLetter: true
        default: false
        }
    }

    package static func isMark(_ s: Unicode.Scalar) -> Bool {
        switch s.properties.generalCategory {
        case .nonspacingMark, .spacingMark, .enclosingMark: true
        default: false
        }
    }

    package static func isNumber(_ s: Unicode.Scalar) -> Bool {
        switch s.properties.generalCategory {
        case .decimalNumber, .letterNumber, .otherNumber: true
        default: false
        }
    }

    package static func isDecimalDigit(_ s: Unicode.Scalar) -> Bool { s.properties.generalCategory == .decimalNumber }
    package static func isUppercaseLetter(_ s: Unicode.Scalar) -> Bool { s.properties.generalCategory == .uppercaseLetter }
    package static func isLowercaseLetter(_ s: Unicode.Scalar) -> Bool { s.properties.generalCategory == .lowercaseLetter }

    /// `\p{P}` or `\p{S}`.
    package static func isPunctuationOrSymbol(_ s: Unicode.Scalar) -> Bool { isPunctuation(s) || isSymbol(s) }

    package static func isPunctuation(_ s: Unicode.Scalar) -> Bool {
        switch s.properties.generalCategory {
        case .connectorPunctuation, .dashPunctuation, .openPunctuation, .closePunctuation, .initialPunctuation, .finalPunctuation,
            .otherPunctuation:
            true
        default: false
        }
    }

    package static func isSymbol(_ s: Unicode.Scalar) -> Bool {
        switch s.properties.generalCategory {
        case .mathSymbol, .currencySymbol, .modifierSymbol, .otherSymbol: true
        default: false
        }
    }

    /// `[\p{L}\p{N}]`.
    package static func isAlphanumeric(_ s: Unicode.Scalar?) -> Bool {
        guard let s else { return false }
        return isLetter(s) || isNumber(s)
    }

    /// `[\p{L}\p{M}\p{N}]`; a lone surrogate (nil) is not a word character.
    package static func isWordScalar(_ s: Unicode.Scalar?) -> Bool {
        guard let s else { return false }
        return isLetter(s) || isMark(s) || isNumber(s)
    }

    /// `\p{Script=Inherited}`. The standard library has no script property, so this asks ICU.
    package static func isInheritedScript(_ s: Unicode.Scalar) -> Bool {
        guard let regex = Regexes.shared.inherited else { return false }
        let str = String(String.UnicodeScalarView([s]))
        return regex.firstMatch(in: str, range: NSRange(location: 0, length: (str as NSString).length)) != nil
    }

    /// `\p{Default_Ignorable_Code_Point}`.
    package static func isDefaultIgnorable(_ s: Unicode.Scalar) -> Bool { s.properties.isDefaultIgnorableCodePoint }

    /// Strips leading and trailing punctuation and symbols (`/^[\p{P}\p{S}]+|[\p{P}\p{S}]+$/gu`).
    package static func stripEdges(_ w: String) -> String {
        let scalars = Array(w.unicodeScalars)
        var a = 0
        var b = scalars.count
        while a < b, isPunctuationOrSymbol(scalars[a]) { a += 1 }
        while b > a, isPunctuationOrSymbol(scalars[b - 1]) { b -= 1 }
        return String(String.UnicodeScalarView(scalars[a..<b]))
    }

    /// JavaScript string order (`a < b`): by UTF-16 code unit.
    package static func precedes(_ a: String, _ b: String) -> Bool { a.utf16.lexicographicallyPrecedes(b.utf16) }

    private final class Regexes: @unchecked Sendable {
        // NSRegularExpression is immutable and thread-safe.
        static let shared = Regexes()
        let inherited = try? NSRegularExpression(pattern: #"\p{script=Inherited}"#)
    }
}
