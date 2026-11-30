import Foundation

/// The words a legend line's role may use (`PatternPacks/roles.json`, shared with web and Android; FX-07).
///
/// Guarantees: `allows` is true only when every whitespace-separated word of the hint (lower-cased, a
/// trailing `'s` removed) is listed — so no free text from the model or a Vault entry ("oncologist at Tata
/// Memorial Mumbai") can reach the cloud through a legend line. If the pack cannot be read the vocabulary
/// is empty and every hint is refused (the generic line for the category is used instead).
public enum RoleVocabulary {
    private struct Pack: Decodable { let words: [String] }

    /// Every listed role word, lower-case.
    public static let words: Set<String> = {
        guard let url = Bundle.module.url(forResource: "roles", withExtension: "json"), let data = try? Data(contentsOf: url),
            let pack = try? JSONDecoder().decode(Pack.self, from: data)
        else { return [] }
        return Set(pack.words)
    }()

    /// Whether every word of `hint` is a listed role word.
    public static func allows(_ hint: String) -> Bool {
        let parts = hint.lowercased().unicodeScalars.split(whereSeparator: isSpace).map { String(String.UnicodeScalarView($0)) }
        guard !parts.isEmpty else { return false }
        return parts.allSatisfy { w in
            if words.contains(w) { return true }
            for suffix in ["'s", "\u{2019}s"] where w.hasSuffix(suffix) { return words.contains(String(w.dropLast(2))) }
            return false
        }
    }

    /// JavaScript `\s`, so the three engines split a hint the same way.
    private static func isSpace(_ s: Unicode.Scalar) -> Bool {
        switch s.value {
        case 0x09...0x0D, 0x20, 0xA0, 0x1680, 0x2000...0x200A, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000, 0xFEFF: true
        default: false
        }
    }
}
