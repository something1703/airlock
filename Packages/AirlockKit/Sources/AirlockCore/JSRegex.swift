import Foundation

/// Rewrites a JavaScript (`u`-flag) regular expression so ICU / `NSRegularExpression` matches what the
/// reference engine matches. The pattern packs are written for JavaScript and shared by all three engines.
///
/// Guarantees: only these constructs are rewritten, everything else is passed through unchanged —
/// - `\d`, `\w`, `\b` (and `\D`, `\W`, `\B`) are ASCII-only, as in JavaScript. ICU's are Unicode-aware:
///   its `\d` matches any decimal digit and its `\b` sees no boundary between "नंबर" and "9", so a phone
///   number written straight after Hindi text would be missed;
/// - `\s` / `\S` use the ECMAScript whitespace set (ICU's lacks U+000B and U+FEFF);
/// - `.` excludes only the JavaScript line terminators (`\n`, `\r`, U+2028, U+2029).
/// Inside a character class `\d`, `\w` and `\s` are expanded in place; `\D`, `\W`, `\S` are left as written
/// there (no pack uses them).
package enum JSRegex {
    private static let word = "A-Za-z0-9_"
    private static let space = #"\t\n\u000B\f\r    -     　﻿"#
    private static let boundary = "(?:(?<=[\(word)])(?![\(word)])|(?<![\(word)])(?=[\(word)]))"
    private static let notBoundary = "(?:(?<=[\(word)])(?=[\(word)])|(?<![\(word)])(?![\(word)]))"

    package static func translate(_ source: String) -> String {
        var out = ""
        var inClass = false
        var chars = source.makeIterator()
        while let c = chars.next() {
            if c == "\\" {
                guard let e = chars.next() else {
                    out.append(c)
                    break
                }
                switch (e, inClass) {
                case ("d", false): out += "[0-9]"
                case ("D", false): out += "[^0-9]"
                case ("w", false): out += "[\(word)]"
                case ("W", false): out += "[^\(word)]"
                case ("s", false): out += "[\(space)]"
                case ("S", false): out += "[^\(space)]"
                case ("b", false): out += boundary
                case ("B", false): out += notBoundary
                case ("d", true): out += "0-9"
                case ("w", true): out += word
                case ("s", true): out += space
                default:
                    out.append(c)
                    out.append(e)
                }
            } else if inClass {
                if c == "]" { inClass = false }
                out.append(c)
            } else if c == "[" {
                inClass = true
                out.append(c)
            } else if c == "." {
                out += #"[^\n\r  ]"#
            } else {
                out.append(c)
            }
        }
        return out
    }

    /// Compiles a JavaScript pattern for ICU. `caseInsensitive` is the `i` flag.
    package static func compile(_ source: String, caseInsensitive: Bool = false) -> NSRegularExpression? {
        try? NSRegularExpression(pattern: translate(source), options: caseInsensitive ? [.caseInsensitive] : [])
    }
}
