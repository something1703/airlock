import AirlockCore
import AirlockPrompts
import Foundation

/// Names a conversation on device from its **sealed** first message (`title.v1`).
///
/// Guarantees:
/// - Input is `SealedText` only, so a title is generated from text that already passed the
///   egress gate — it can't contain a real name the gate would have caught.
/// - Runs on the phone-only engine; nothing leaves the device.
/// - The model's output is accepted only if it is short plain words with no placeholder-like
///   tokens (`clean(_:)`); otherwise `nil` and the caller keeps its rule-based title.
public struct ThreadTitler: Sendable {
    /// The rule-based title shown until (or instead of) the on-device one: the first few words of the sealed text
    /// (port of the reference `titleFrom`). Placeholders are dropped with the preposition before them, not spelled
    /// out ("Hi someone the heater at a place" read badly), and so are a greeting and trailing filler words.
    ///
    /// Guarantees: made from sealed text only and never contains a placeholder token; nil when nothing readable is
    /// left (the caller shows its own "New conversation").
    public static func fallbackTitle(fromSealed sealed: String) -> String? {
        var s = sealed
        if let re = regexes.placeholder {
            s = re.stringByReplacingMatches(in: s, range: NSRange(location: 0, length: (s as NSString).length), withTemplate: " ")
        }
        var kept = String.UnicodeScalarView()
        for u in s.unicodeScalars { kept.append(JSText.isLetter(u) || JSText.isNumber(u) || u == "'" || u == " " ? u : " ") }
        var words = JSText.splitOnWhitespace(String(kept))
        while words.count > 1, greetings.contains(words[0].lowercased()) { words.removeFirst() }
        var head = Array(words.prefix(6))
        while head.count > 1, let last = head.last, filler.contains(last.lowercased()) { head.removeLast() }
        let t = head.joined(separator: " ")
        guard t.utf16.count >= 3 else { return nil }
        return t.prefix(1).uppercased() + t.dropFirst()
    }

    private static let greetings: Set<String> = ["hi", "hello", "hey", "dear", "team", "all", "everyone", "regards", "thanks"]
    private static let filler: Set<String> = [
        "a", "an", "the", "at", "to", "of", "and", "or", "in", "on", "for", "with", "my", "your", "since", "has", "is", "was", "been",
    ]

    private final class Regexes: @unchecked Sendable {
        // The word boundary is JavaScript's (ASCII word characters), written out because ICU's also counts accented letters.
        let placeholder = try? NSRegularExpression(
            pattern: #"(?:(?<![A-Za-z0-9_])(?:at|in|on|to|from|with|for|of|near|by)\s+)?\[\[[A-Z]+_(?:[0-9]+|ME)\]\]"#,
            options: [.caseInsensitive])
    }
    private static let regexes = Regexes()

    public let phone: any PhoneOnlyEngine
    public let prompts: PromptLibrary

    public init(phone: any PhoneOnlyEngine, prompts: PromptLibrary) {
        self.phone = phone
        self.prompts = prompts
    }

    public func title(for sealed: SealedText) async -> String? {
        guard await phone.availability() == .available,
            let text = try? prompts.render("title.v1", ["sealed_first_message": String(sealed.value.prefix(2_000))]),
            let out = try? await phone.respond(PhonePrompt(promptID: "title.v1", text: text), options: .analysis).text
        else { return nil }
        return Self.clean(out)
    }

    /// Port of the web `cleanTitle`: first line, quotes/markdown trimmed, ≤ 60 characters,
    /// ≤ 7 words, at least one letter, no `[[`, `_<digit>`, `ME` token or brackets.
    public static func clean(_ output: String) -> String? {
        guard var line = output.trimmingCharacters(in: .whitespacesAndNewlines).split(separator: "\n", omittingEmptySubsequences: false).first.map(String.init)
        else { return nil }
        if let r = line.range(of: #"^title:\s*"#, options: [.regularExpression, .caseInsensitive]) { line.removeSubrange(r) }
        line = line.replacingOccurrences(of: #"^["'*#\s]+"#, with: "", options: .regularExpression)
        line = line.replacingOccurrences(of: #"["'*.\s]+$"#, with: "", options: .regularExpression)
        line = line.trimmingCharacters(in: .whitespaces)
        guard !line.isEmpty, line.count <= 60 else { return nil }
        if line.range(of: #"\[\[|_\d|\bME\b|[{}<>]"#, options: .regularExpression) != nil { return nil }
        guard line.contains(where: \.isLetter) else { return nil }
        guard line.split(whereSeparator: \.isWhitespace).count <= 7 else { return nil }
        return line.prefix(1).uppercased() + line.dropFirst()
    }
}
