import Foundation

/// One single word a name can appear as on its own.
public struct NamePart: Sendable, Hashable {
    public let text: String
    /// Everyday words and two-letter names match only in the letter case they were written in ("Will", never "will").
    public let caseSensitive: Bool
}

/// The single words a name can appear as on its own (FX-03): "Kumar", "rajesh", "KUMAR" for "Rajesh Kumar".
/// Used by the Vault matcher and the seal pipeline to seal such mentions as the same entity, and by the egress
/// gate to check none is left (port of `web/src/engine/terms.ts`).
///
/// Guarantees:
/// - People: every word of 2+ letters, minus titles and initials. A word is taken from a detected (non-Vault)
///   name only if it was capitalised there, so a model that tags "my landlord" doesn't make "landlord" a name.
/// - Organisations and places: capitalised words of 4+ letters that are not generic ("Hospital", "Street").
/// - Plural/possessive ("Sharmas"), German transliteration ("Mueller"), joined honorifics ("Rajeshji") and the
///   whole name run together ("PriyaSharma") are added for people.
/// - Words that are also everyday words, and two-letter names, stay case-sensitive.
/// - The result is sorted by text (UTF-16 order) and has no duplicates; other categories give no parts.
public enum NameParts {
    /// First names that are also everyday words — matched only in the letter case they were written in.
    public static let commonWords: Set<String> = [
        "will", "may", "june", "april", "august", "rose", "grace", "hope", "joy", "faith", "mark", "bill", "frank", "art", "sky", "river",
        "dawn", "summer", "autumn", "winter", "ray", "rich", "sunny", "honey", "page", "pat", "sue", "jack", "max", "victor", "trust",
        "ivy",
        "lily", "daisy", "ruby", "pearl", "amber", "crystal", "sandy", "rusty", "brook", "gay", "holly", "jean", "rob", "drew", "chase",
        "hunter", "mason", "cash", "king", "queen", "young", "white", "black", "brown", "green", "gray", "grey", "long", "little", "small",
        "good", "best", "street", "the", "and", "for", "you", "your", "our", "his", "her", "dear", "mom", "dad", "mum", "aunt", "uncle",
        "grandma", "mrs", "miss", "prof", "sir", "madam", "dame", "lord", "lady", "doctor",
        // Short or everyday words that are also names: matched only when capitalised (FX-03).
        "guy", "don", "eve", "bob", "lee", "jay", "bud", "gene", "dean", "earl", "grant", "lance", "miles", "norm", "penny", "rod", "sage",
        "wade", "ward", "reed", "cliff", "dale", "glen", "heath", "lane", "bell", "wood", "hill", "stone", "baker", "cook", "ram", "dev",
        "man", "van", "dan", "tim", "ben", "sam", "tom", "kim", "ian", "amy", "roy", "ann", "ali", "sun", "moon", "star", "love", "angel",
        "prince", "major", "christian", "china", "paris", "jordan", "chad", "georgia", "carol", "bishop", "law", "gold", "silver", "day",
        "wise", "price",
    ]

    /// Generic words inside organisation and place names — never identifying on their own.
    public static let genericPlaceWords: Set<String> = [
        "hospital", "clinic", "medical", "centre", "center", "health", "care", "general", "university", "college", "school",
        "academy", "institute", "bank", "group", "company", "corp", "corporation", "inc", "ltd", "llc", "limited", "partners",
        "services", "solutions", "logistics", "properties", "property", "management", "realty", "holdings", "international",
        "national", "global", "city", "county", "state", "north", "south", "east", "west", "new", "saint", "street", "road",
        "avenue", "lane", "drive", "court", "place", "park", "square", "apartment", "apartments", "unit", "suite", "floor",
        "view", "hill", "valley", "lake", "river", "church", "office", "department", "agency", "council", "trust", "foundation",
    ]

    static let titles: Set<String> = [
        "mr", "mrs", "ms", "miss", "mx", "dr", "prof", "sir", "madam", "dame", "shri", "smt", "sri", "mr.", "mrs.", "ms.", "dr.", "prof.",
    ]
    static let transliteration: [Unicode.Scalar: String] = ["ä": "ae", "ö": "oe", "ü": "ue", "Ä": "Ae", "Ö": "Oe", "Ü": "Ue", "ß": "ss"]
    static let honorificSuffixes = ["ji", "saab", "sahab", "sahib", "bhai", "ben", "didi", "anna", "garu"]

    /// Word separators inside a name: whitespace, comma, hyphens and dashes, underscore, slash.
    static func isSeparator(_ s: Unicode.Scalar) -> Bool {
        JSText.isWhitespace(s) || s == "," || s == "-" || (0x2010...0x2015).contains(s.value) || s == "_" || s == "/"
    }

    public static func parts(of forms: some Sequence<String>, category: PrivacyCategory, fromVault: Bool = false) -> [NamePart] {
        guard category == .person || category == .org || category == .location else { return [] }
        var out: [String: Bool] = [:]
        func add(_ text: String, _ caseSensitive: Bool) {
            if let prev = out[text] { if !caseSensitive, prev { out[text] = false } } else { out[text] = caseSensitive }
        }
        for form in forms {
            let words = JSText.split(form, where: isSeparator).map(JSText.stripEdges).filter { !$0.isEmpty }
            for w in words {
                let scalars = Array(w.unicodeScalars)
                let len = scalars.count
                let lower = w.lowercased()
                if scalars.allSatisfy(JSText.isNumber) || titles.contains(lower) { continue }
                let capital = scalars.first.map(JSText.isUppercaseLetter) ?? false
                let cased = scalars.contains { JSText.isUppercaseLetter($0) || JSText.isLowercaseLetter($0) }
                if category == .person {
                    if len < 2 { continue }
                    if cased, !capital, !fromVault { continue }
                    let sensitive = cased && (len < 3 || commonWords.contains(lower) || genericPlaceWords.contains(lower))
                    add(w, sensitive)
                    if !sensitive, len >= 4 {
                        add(w + "s", false)
                        for h in honorificSuffixes { add(w + h, false) }
                    }
                    let t = scalars.map { transliteration[$0] ?? String($0) }.joined()
                    if t.unicodeScalars.elementsEqual(w.unicodeScalars) == false { add(t, sensitive) }
                } else {
                    if len < 4 || !capital || commonWords.contains(lower) || genericPlaceWords.contains(lower) { continue }
                    add(w, true)
                }
            }
            // The whole name run together: "#PriyaSharma", "priyasharma.com".
            if category == .person, words.count >= 2 {
                let joined = words.filter { !titles.contains($0.lowercased()) }.joined()
                if joined.unicodeScalars.count >= 6 { add(joined, false) }
            }
        }
        return out.map { NamePart(text: $0.key, caseSensitive: $0.value) }.sorted { JSText.precedes($0.text, $1.text) }
    }
}
