import AirlockCore
import Foundation

/// One "always protect" entry the user saved (onboarding / Vault screen).
///
/// Stored only on device, encrypted (INV-6). Never synced.
public struct VaultEntry: Sendable, Hashable, Codable, Identifiable {
    public let id: String
    public var canonical: String
    public var aliases: [String]
    public var category: PrivacyCategory
    /// "me", "my landlord", "my employer" — used as the legend role hint.
    public var roleHint: String?
    /// The user themself → always `[[PERSON_ME]]`.
    public var isUser: Bool

    public init(
        id: String, canonical: String, aliases: [String] = [], category: PrivacyCategory, roleHint: String? = nil, isUser: Bool = false
    ) {
        self.id = id
        self.canonical = canonical
        self.aliases = aliases
        self.category = category
        self.roleHint = roleHint
        self.isUser = isUser
    }

    /// Canonical plus aliases, longest first (so "Raj Patel" wins over "Raj").
    public var allTerms: [String] {
        Array(Set([canonical] + aliases).filter { !$0.trimmingCharacters(in: .whitespaces).isEmpty })
            .sorted {
                let (a, b) = ($0.unicodeScalars.count, $1.unicodeScalars.count)
                return a != b ? a > b : $0.utf16.lexicographicallyPrecedes($1.utf16)
            }
    }

    /// The single words this entry's name can appear as on its own (`NameParts`, FX-03).
    public var nameParts: [NamePart] { NameParts.parts(of: allTerms, category: category, fromVault: true) }
}

/// D1 — Vault matcher (`docs/03-PRIVACY-ENGINE.md` §5.1). Highest-priority detector.
///
/// Guarantees: case-, diacritic- and width-insensitive; word-bounded (so "Raj"
/// matches "Raj's" and "RAJ" but not "Rajesh"); multi-word terms tolerate any
/// whitespace between words. A saved name's words on their own ("Ms Chen", "sharma",
/// "Sharmas", "Mueller" for "Müller", "#PriyaSharma") are the same entry (FX-03), and a
/// fitting initial before one ("M. Chen") joins the hit; a word that is also an everyday
/// word ("Will", "Rose") matches only in the letter case it was saved in. Every hit has
/// `confidence: .high`, `detector: .vault` and the entry's id. Hits never overlap: whole
/// terms win over single words, longer terms over shorter.
public struct VaultMatcher: Sendable {
    public let entries: [VaultEntry]

    /// "M. Chen" → the initial belongs to the name when another word of the name starts with it. Looks at the
    /// four UTF-16 units before the hit for `(^|[^\p{L}\p{N}])(\p{Lu})\.? ` ending exactly at the hit.
    static func withInitial(_ span: TextSpan, in ns: NSString, parts: [NamePart]) -> TextSpan {
        let from = max(0, span.start - 4)
        var units: [UInt16] = []
        for i in from..<span.start { units.append(ns.character(at: i)) }
        // Read backwards: a space, an optional full stop, one upper-case letter (BMP or a surrogate pair).
        guard let last = units.last, last == 0x20 else { return span }
        var i = units.count - 1
        if i >= 1, units[i - 1] == 0x2E { i -= 1 }
        guard i >= 1 else { return span }
        var letterStart = i - 1
        var letter = Unicode.Scalar(units[letterStart])
        if letter == nil, UTF16.isTrailSurrogate(units[letterStart]), letterStart >= 1, UTF16.isLeadSurrogate(units[letterStart - 1]) {
            letterStart -= 1
            letter = JSText.scalar(lead: units[letterStart], trail: units[letterStart + 1])
        }
        guard let initial = letter, JSText.isUppercaseLetter(initial) else { return span }
        // The initial must start the window or follow something that is not a letter or digit.
        if letterStart > 0 {
            var before = Unicode.Scalar(units[letterStart - 1])
            if before == nil, UTF16.isTrailSurrogate(units[letterStart - 1]), letterStart >= 2, UTF16.isLeadSurrogate(units[letterStart - 2]) {
                before = JSText.scalar(lead: units[letterStart - 2], trail: units[letterStart - 1])
            }
            if JSText.isAlphanumeric(before) { return span }
        }
        let lowered = String(initial).lowercased()
        guard parts.contains(where: { $0.text.lowercased().hasPrefix(lowered) }) else { return span }
        return TextSpan(start: from + letterStart, end: span.end)
    }

    public init(entries: [VaultEntry]) {
        self.entries = entries
    }

    public func detect(in text: String) -> [Candidate] {
        var hits: [(span: TextSpan, entry: VaultEntry)] = []
        // Longest terms first across all entries.
        let terms = entries.flatMap { entry in entry.allTerms.map { (term: $0, entry: entry) } }.enumerated()
            .sorted {
                let (a, b) = ($0.element.term.unicodeScalars.count, $1.element.term.unicodeScalars.count)
                return a != b ? a > b : $0.offset < $1.offset
            }
            .map(\.element)
        let parts = entries.map(\.nameParts)
        var everyday: [String: Set<String>] = [:]
        for (entry, p) in zip(entries, parts) { everyday[entry.id] = Set(p.filter(\.caseSensitive).map(\.text)) }
        for (term, entry) in terms {
            // A one-word alias that is an everyday word ("Will") matches only as written, never the verb.
            let caseSensitive = everyday[entry.id]?.contains(term) ?? false
            for span in FoldedSearch.ranges(of: term, in: text, caseSensitive: caseSensitive)
            where !hits.contains(where: { $0.span.overlaps(span) }) {
                hits.append((span, entry))
            }
        }
        // A saved name's words on their own ("Ms Chen", "sharma", "José") are the same person (FX-03).
        let ns = text as NSString
        for (entry, entryParts) in zip(entries, parts) {
            for part in entryParts {
                for found in FoldedSearch.ranges(of: part.text, in: text, caseSensitive: part.caseSensitive) {
                    let span = Self.withInitial(found, in: ns, parts: entryParts)
                    if !hits.contains(where: { $0.span.overlaps(span) }) { hits.append((span, entry)) }
                }
            }
        }
        return hits.sorted { $0.span < $1.span }.compactMap { hit in
            guard let value = text.substring(utf16: hit.span) else { return nil }
            return Candidate(
                span: hit.span, text: value, category: hit.entry.category,
                subtype: hit.entry.isUser ? "self" : nil, detector: .vault, confidence: .high,
                roleHint: hit.entry.isUser ? "the user" : hit.entry.roleHint, vaultEntryID: hit.entry.id)
        }
    }
}
