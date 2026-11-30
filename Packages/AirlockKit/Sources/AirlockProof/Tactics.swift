import AirlockCore
import AirlockDetect
import AirlockPrompts
import Foundation

// Proof mode, part 1 (docs/02-ARCHITECTURE.md §6.4, docs/04-PROMPTS.md §7): red flags found on the device.
// The native port of the first half of `web/src/engine/proof.ts`.

/// A pressure tactic. **A fixed vocabulary**: with `SenderType`, the only non-sealed words Proof may send to the cloud.
public enum TacticID: String, Sendable, Hashable, Codable, CaseIterable {
    case urgency, secrecy, authority, fear
    case unusualPayment = "unusual_payment"
    case credentialRequest = "credential_request"
    case link
    case tooGood = "too_good"
    case emotional

    /// Plain English name sent to the cloud in `{{tactics}}` (a fixed string, no user content).
    public var promptName: String {
        switch self {
        case .urgency: "urgency"
        case .secrecy: "secrecy"
        case .authority: "authority"
        case .fear: "fear"
        case .unusualPayment: "unusual payment"
        case .credentialRequest: "credential request"
        case .link: "link to click or app to install"
        case .tooGood: "too good to be true"
        case .emotional: "emotional pressure"
        }
    }

    /// How strongly the tactic suggests a scam (a pattern finding can weigh more, e.g. a look-alike link).
    public var weight: Int {
        switch self {
        case .urgency, .authority, .link, .emotional: 1
        case .secrecy, .fear, .tooGood: 2
        case .unusualPayment, .credentialRequest: 3
        }
    }

    /// The phrase used in the share warning (fixed; never text from the message).
    var sharePhrase: String {
        switch self {
        case .urgency: "rushes you to act"
        case .secrecy: "asks you to keep it secret"
        case .authority: "claims to be from an official organisation"
        case .fear: "threatens you with a locked account, a fine or the police"
        case .unusualPayment: "asks for an unusual payment, like gift cards or crypto"
        case .credentialRequest: "asks for a code, PIN or password"
        case .link: "pushes you to click a link or install something"
        case .tooGood: "promises a prize, refund or easy money"
        case .emotional: "plays on your feelings"
        }
    }
}

/// Who a message claims to come from. The raw value is the fixed phrase sent in `{{sender_type}}`.
public enum SenderType: String, Sendable, Hashable, Codable, CaseIterable {
    case bank = "a bank or payment service"
    case delivery = "a delivery company"
    case government = "a government agency"
    case techSupport = "tech support"
    case utility = "a phone or utility company"
    case shop = "an online shop or service"
    case employer = "an employer or boss"
    case family = "a family member or friend"
    case unknown
}

/// The fixed explanation a pattern rule gives (the app owns the wording, so it can be localised).
public enum TacticDetail: String, Sendable, Hashable, Codable, CaseIterable {
    case giftCards, crypto, hardToReverse, codeRequest, remoteAccess, deadline, threat, keepQuiet, prize, emergency, official
    case shortenedLink, oddEnding, bareNumberAddress, loginCopy, senderMismatch, notGovernment
}

/// One red flag. `evidence` is a quote from the message — shown on this device only, never sent.
public struct TacticFlag: Sendable, Hashable {
    public enum Source: String, Sendable, Hashable { case pattern, model }
    public let tactic: TacticID
    public let evidence: String?
    public let source: Source
    /// Present for pattern findings; model findings use the tactic's general explanation.
    public let detail: TacticDetail?
    public let weight: Int

    public init(tactic: TacticID, evidence: String?, source: Source, detail: TacticDetail?, weight: Int) {
        self.tactic = tactic
        self.evidence = evidence
        self.source = source
        self.detail = detail
        self.weight = weight
    }
}

/// A link in the message and the most worrying thing about its address (nil = nothing odd about the address itself).
public struct LinkFinding: Sendable, Hashable {
    public let url: String
    public let host: String
    public let detail: TacticDetail?
    public let weight: Int
}

/// A JavaScript-flavoured pattern compiled for ICU (`JSRegex`), so the three engines match the same text.
struct Rx: @unchecked Sendable {
    let regex: NSRegularExpression?

    init(_ js: String, caseInsensitive: Bool = true) {
        regex = JSRegex.compile(js, caseInsensitive: caseInsensitive)
    }

    func matches(in s: String) -> [NSTextCheckingResult] {
        regex?.matches(in: s, range: NSRange(location: 0, length: (s as NSString).length)) ?? []
    }

    func first(in s: String) -> NSTextCheckingResult? {
        regex?.firstMatch(in: s, range: NSRange(location: 0, length: (s as NSString).length))
    }

    func test(_ s: String) -> Bool { first(in: s) != nil }

    func replacing(in s: String, with template: String) -> String {
        regex?.stringByReplacingMatches(in: s, range: NSRange(location: 0, length: (s as NSString).length), withTemplate: template) ?? s
    }
}

/// Deterministic red flags (docs/04-PROMPTS.md §7): link mismatch, shortened URLs, gift cards, crypto, code requests …
///
/// Guarantees: pure and local — no model, no network; every explanation is a fixed `TacticDetail`.
public enum TacticRules {
    static let shorteners: Set<String> = [
        "bit.ly", "tinyurl.com", "t.co", "goo.gl", "ow.ly", "is.gd", "buff.ly", "cutt.ly", "rebrand.ly", "shorturl.at", "tiny.cc", "rb.gy",
        "t.ly", "s.id", "bl.ink", "shorturl.ca", "v.gd", "qrco.de",
    ]
    static let oddTLDs: Set<String> = [
        "xyz", "top", "click", "live", "icu", "online", "site", "link", "support", "tk", "ml", "ga", "cf", "gq", "vip", "club", "win", "loan",
        "zip", "mov", "rest", "bar", "buzz", "monster", "sbs", "cfd", "cyou", "quest", "info",
    ]
    static let bareTLDs =
        "com|net|org|info|biz|io|co|uk|us|ca|au|in|de|fr|ie|nz|ly|me|xyz|top|click|live|icu|online|site|shop|app|link|support|help|gov|edu|ru|cn|tk|ml|ga|cf|gq|cc|ws|vip|club|win|loan|zip|mov|rest|bar|buzz|monster|sbs|cfd|cyou|quest|example"
    static let url = Rx(
        #"\b(?:https?://[^\s<>"'()\]]+|www\.[^\s<>"'()\]]+|(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+(?:"# + bareTLDs
            + #")\b(?:/[^\s<>"'()\]]*)?)"#)
    static let loginWords = Rx(
        #"(?:^|[.-])(?:login|log-in|signin|secure|verify|verification|account|update|support|billing|confirm|auth|wallet|refund|unlock|recover|helpdesk|service)(?:[.-]|$)"#,
        caseInsensitive: false)
    static let govSuffix = Rx(#"\.(?:gov|mil)(?:\.[a-z]{2})?$|\.gc\.ca$|\.europa\.eu$|\.nhs\.uk$"#, caseInsensitive: false)
    static let impersonated = [
        "paypal", "amazon", "apple", "icloud", "netflix", "microsoft", "google", "usps", "fedex", "dhl", "royalmail", "evri", "hmrc", "irs",
        "chase", "wellsfargo", "barclays", "hsbc", "santander", "coinbase", "binance", "whatsapp", "facebook", "instagram",
    ]
    static let brandWord = Rx(#"(?<=[a-z,] )[A-Z][A-Za-z]{3,}\b"#, caseInsensitive: false)
    static let scheme = Rx(#"^https?://"#)
    static let trailingPunctuation = Rx(#"[.,;:!?]+$"#)
    static let ipHost = Rx(#"^\d{1,3}(?:\.\d{1,3}){3}$"#)
    static let negation = Rx(#"\b(?:never|don'?t|do not|won'?t|will not|no one should|nobody will)\b[^.!?]*$"#, caseInsensitive: false)

    struct Rule: Sendable {
        let tactic: TacticID
        let rx: Rx
        let detail: TacticDetail
        var weight: Int?
        /// A match preceded by "never", "don't" … is a warning, not a request ("never share this code").
        var negatable = false
    }

    static let rules: [Rule] = [
        Rule(
            tactic: .unusualPayment,
            rx: Rx(#"\b(?:gift ?cards?|itunes cards?|google play cards?|steam cards?|apple gift|amazon gift|vanilla (?:visa|card)|voucher codes?)\b"#),
            detail: .giftCards),
        Rule(
            tactic: .unusualPayment,
            rx: Rx(#"\b(?:bitcoin|btc|ethereum|usdt|tether|crypto(?:currency)? wallet|bc1[a-z0-9]{25,59}|0x[a-f0-9]{40})\b"#), detail: .crypto),
        Rule(
            tactic: .unusualPayment,
            rx: Rx(#"\b(?:western union|moneygram|wire (?:the )?(?:money|transfer|funds)|zelle|venmo|cash ?app|friends and family)\b"#),
            detail: .hardToReverse, weight: 2),
        Rule(
            tactic: .credentialRequest,
            rx: Rx(
                #"\b(?:send|share|reply with|text (?:me|us|back)|tell (?:me|us)|give (?:me|us)|read (?:me|us|it|out)|forward|provide)\b[^.!?\n]{0,30}\b(?:code|pin|password|passcode|otp|one[- ]time|login details|security (?:number|question)s?|card details)\b"#
            ), detail: .codeRequest, negatable: true),
        Rule(
            tactic: .link,
            rx: Rx(#"\b(?:anydesk|teamviewer|quick ?support|remote access|install (?:this|the|our) app|download (?:this|the|our) app|\.apk\b)"#),
            detail: .remoteAccess, weight: 3),
        Rule(
            tactic: .urgency,
            rx: Rx(
                #"\b(?:within (?:the next )?\d+ ?(?:minutes?|mins?|hours?|hrs?)|immediately|act now|right away|final (?:notice|warning|reminder)|last chance|urgent(?:ly)?|today only|before midnight|expires? today)\b"#
            ), detail: .deadline),
        Rule(
            tactic: .fear,
            rx: Rx(
                #"\b(?:(?:account|card|access|number)\s+(?:has been|is|will be|was)\s+(?:locked|suspended|frozen|closed|blocked|disabled|restricted)|arrest(?:ed)?|warrant|legal action|lawsuit|prosecut\w*|penalt(?:y|ies)|deport\w*)\b"#
            ), detail: .threat),
        Rule(
            tactic: .secrecy,
            rx: Rx(#"\b(?:don'?t tell|do not tell|keep (?:this|it) (?:between us|secret|quiet|confidential|to yourself)|tell no ?one|don'?t mention)\b"#),
            detail: .keepQuiet),
        Rule(
            tactic: .tooGood,
            rx: Rx(
                #"\b(?:you(?:'ve| have) (?:won|been selected)|claim your (?:prize|reward|refund|gift)|lottery|jackpot|guaranteed (?:returns?|profits?)|double your money|risk[- ]free (?:returns?|investment))\b"#
            ), detail: .prize),
        Rule(
            tactic: .emotional,
            rx: Rx(#"\b(?:hi (?:mum|mom|dad)\b|new number|lost my phone|broke my phone|family emergency|i'?m in (?:trouble|hospital|jail))"#),
            detail: .emergency),
        Rule(
            tactic: .authority,
            rx: Rx(#"\b(?:police|irs|hmrc|tax office|social security|federal|fraud (?:team|department)|security team|tech support|microsoft support|apple support)\b"#),
            detail: .official),
    ]

    /// Keyword lists per sender type; on a tie the earlier type wins (a "customs fee" on a parcel is a delivery text).
    static let senderWords: [(SenderType, Rx)] = [
        (.delivery, Rx(#"\b(?:parcel|package|delivery|deliver|courier|shipment|shipping|usps|ups|fedex|dhl|royal mail|evri|redelivery|tracking)\b"#)),
        (
            .bank,
            Rx(#"\b(?:bank(?! holiday)|banking|card|credit union|debit|visa|mastercard|paypal|account number|overdraft|statement|transfer|payee)\b"#)
        ),
        (
            .government,
            Rx(
                #"\b(?:tax|irs|hmrc|revenue|government|police|court|fine|social security|dmv|council|immigration|visa application|customs|benefits?|refund from|federal)\b"#
            )
        ),
        (.techSupport, Rx(#"\b(?:tech support|microsoft|windows|virus|malware|your computer|icloud|apple id|antivirus|hacked)\b"#)),
        (.utility, Rx(#"\b(?:electricity|energy|gas bill|water bill|broadband|phone bill|mobile plan|carrier|utility|meter)\b"#)),
        (.shop, Rx(#"\b(?:order|subscription|netflix|amazon|prime|membership|purchase|prize|reward|voucher|store)\b"#)),
        (.employer, Rx(#"\b(?:boss|ceo|manager|hr department|payroll|the team|my meeting|in a meeting|colleague|job offer|recruit\w*)\b"#)),
        (.family, Rx(#"\b(?:mum|mom|dad|grandma|grandpa|son|daughter|it'?s me|new number|lost my phone|love you|darling|sweetheart)\b"#)),
    ]

    /// Every pattern compiled (a unit test pins this, so a rule can't silently stop matching).
    static var allCompiled: Bool {
        ([url, loginWords, govSuffix, brandWord, scheme, trailingPunctuation, ipHost, negation] + rules.map(\.rx) + senderWords.map(\.1))
            .allSatisfy { $0.regex != nil }
    }

    /// Host of a matched link, lowercase, without `www.`.
    public static func linkHost(_ url: String) -> String {
        var host = scheme.replacing(in: url, with: "")
        if let cut = host.unicodeScalars.firstIndex(where: { $0 == "/" || $0 == "?" || $0 == "#" || $0 == ":" }) {
            host = String(host.unicodeScalars[..<cut])
        }
        host = host.lowercased()
        while host.hasSuffix(".") { host.removeLast() }
        if host.hasPrefix("www.") { host.removeFirst(4) }
        return host
    }

    /// Registrable domain: the last two labels, or three for `co.uk`-style second levels.
    public static func registrableDomain(_ host: String) -> String {
        let labels = host.components(separatedBy: ".")
        guard labels.count > 2 else { return host }
        let sld = labels[labels.count - 2]
        let tld = labels[labels.count - 1]
        let n = tld.utf16.count == 2 && ["co", "com", "org", "gov", "ac", "net", "gc", "nhs", "ltd"].contains(sld) ? 3 : 2
        return labels.suffix(n).joined(separator: ".")
    }

    /// Every link in the message with its most worrying property.
    public static func linkFindings(in raw: String, senderType: SenderType) -> [LinkFinding] {
        let ns = raw as NSString
        // Brand-like words: the usual impersonated names, plus capitalised words mid-sentence ("your Examplebank card").
        var brands = impersonated
        for m in brandWord.matches(in: raw) {
            let word = ns.substring(with: m.range).lowercased()
            if !brands.contains(word) { brands.append(word) }
        }
        var out: [LinkFinding] = []
        for m in url.matches(in: raw) {
            let link = trailingPunctuation.replacing(in: ns.substring(with: m.range), with: "")
            let host = linkHost(link)
            guard host.contains(".") else { continue }
            let reg = registrableDomain(host)
            let main = reg.components(separatedBy: ".").first ?? reg
            let tld = host.components(separatedBy: ".").last ?? ""
            var detail: TacticDetail?
            var weight = 1
            func worse(_ d: TacticDetail, _ w: Int) {
                if w > weight || detail == nil {
                    detail = d
                    weight = max(weight, w)
                }
            }
            if shorteners.contains(host) { worse(.shortenedLink, 2) }
            if oddTLDs.contains(tld) { worse(.oddEnding, 2) }
            if ipHost.test(host) { worse(.bareNumberAddress, 3) }
            let prefix = String(host.utf16.prefix(max(0, host.utf16.count - reg.utf16.count))) ?? ""
            if loginWords.test(".\(prefix)\(main).") && main.contains("-") { worse(.loginCopy, 3) }
            let labels = Array(host.components(separatedBy: ".").dropLast())
            let mainParts = main.components(separatedBy: "-")
            let borrowed = brands.contains { b in
                (labels.contains(b) && main != b) || (impersonated.contains(b) && main.contains("-") && mainParts.contains(b))
            }
            if borrowed { worse(.senderMismatch, 3) }
            if senderType == .government && !govSuffix.test(host) { worse(.notGovernment, 3) }
            out.append(LinkFinding(url: link, host: host, detail: detail, weight: weight))
        }
        return out
    }

    static func negated(_ ns: NSString, at index: Int) -> Bool {
        let from = max(0, index - 24)
        return negation.test(ns.substring(with: NSRange(location: from, length: index - from)).lowercased())
    }

    /// The deterministic red flags in a message.
    public static func patternTactics(in raw: String, senderType: SenderType? = nil) -> [TacticFlag] {
        let ns = raw as NSString
        var flags: [TacticFlag] = []
        for rule in rules {
            for m in rule.rx.matches(in: raw) {
                if rule.negatable && negated(ns, at: m.range.location) { continue }
                flags.append(
                    TacticFlag(
                        tactic: rule.tactic, evidence: JSText.trim(ns.substring(with: m.range)), source: .pattern, detail: rule.detail,
                        weight: rule.weight ?? rule.tactic.weight))
                break
            }
        }
        for l in linkFindings(in: raw, senderType: senderType ?? self.senderType(of: raw)) {
            if let d = l.detail { flags.append(TacticFlag(tactic: .link, evidence: l.url, source: .pattern, detail: d, weight: l.weight)) }
        }
        return flags
    }

    /// Who the message claims to come from, from fixed keyword lists (a fixed phrase, safe to send).
    public static func senderType(of raw: String) -> SenderType {
        var best = SenderType.unknown
        var bestCount = 0
        for (type, rx) in senderWords {
            let count = rx.matches(in: raw).count
            if count > bestCount {
                best = type
                bestCount = count
            }
        }
        return best
    }
}

/// What the on-device scan found.
public struct TacticScan: Sendable, Hashable {
    public enum ModelStatus: String, Sendable, Hashable { case ok, unavailable, failed }
    public let flags: [TacticFlag]
    /// Raw claims from the on-device model — derived from the message, so they must be sealed before leaving.
    public let claims: [String]
    public let senderType: SenderType
    public let modelStatus: ModelStatus
}

/// `tactics.v1` on the phone-only engine, merged with the pattern rules.
///
/// Guarantees: holds **only a `PhoneOnlyEngine`** — the raw message cannot reach a cloud model from here
/// (INV-1, INV-3). If the model is unavailable or fails, the pattern flags are still returned and there are
/// no claims, so nothing can be sent (INV-9).
public struct TacticScanner: Sendable {
    /// Longest message `tactics.v1` reads (UTF-16). The pattern rules read all of it.
    public static let maxInputUTF16 = 8_000
    public static let maxClaims = 3

    let phone: any PhoneOnlyEngine
    let prompts: PromptLibrary

    public init(phone: any PhoneOnlyEngine, prompts: PromptLibrary) {
        self.phone = phone
        self.prompts = prompts
    }

    public func scan(_ raw: RawText) async -> TacticScan {
        await scan(text: raw.value)
    }

    func scan(text raw: String) async -> TacticScan {
        let sender = TacticRules.senderType(of: raw)
        let pattern = TacticRules.patternTactics(in: raw, senderType: sender)
        var status = TacticScan.ModelStatus.ok
        var model: (flags: [TacticFlag], claims: [String])?
        if await phone.availability() != .available {
            status = .unavailable
        } else if let prompt = try? prompts.render("tactics.v1", ["message": String(raw.utf16.prefix(Self.maxInputUTF16)) ?? raw]) {
            do {
                let output = try await phone.respond(PhonePrompt(promptID: "tactics.v1", text: prompt), options: .analysis).text
                model = Self.parse(output, raw: raw)
                if model == nil { status = .failed }
            } catch {
                if case .unavailable = error { status = .unavailable } else { status = .failed }
            }
        } else {
            status = .failed
        }
        return TacticScan(
            flags: Self.merge(pattern: pattern, model: model?.flags ?? []), claims: Self.cleanClaims(model?.claims ?? []), senderType: sender,
            modelStatus: status)
    }

    private static let quotes = Rx(#"^["'“”‘’]+|["'“”‘’]+$"#)
    private static let notWord = Rx(#"[^\p{L}\p{N}]+"#)
    private static let spaceOrHyphen = Rx(#"[\s-]+"#)
    private static let lineBreaks = Rx(#"[\r\n]+"#)
    private static let leadingBullet = Rx(#"^[-*•\d.)\s]+"#)
    private static let letter = Rx(#"\p{L}"#)

    /// nil = drop the tactic (a hallucination); otherwise the quote to show, which may itself be nil.
    static func verifiedEvidence(_ evidence: String, in raw: String) -> String?? {
        let e = quotes.replacing(in: JSText.trim(evidence), with: "")
        guard !e.isEmpty else { return nil }
        if FoldedSearch.contains(e, in: raw) {
            return .some(e.utf16.count > 140 ? (String(e.utf16.prefix(137)) ?? e) + "…" : e)
        }
        let words = notWord.replacing(in: FoldedSearch.fold(e), with: " ").split(separator: " ").filter { $0.utf16.count >= 3 }
        guard !words.isEmpty else { return nil }
        let hay = FoldedSearch.fold(raw)
        let found = words.filter { hay.contains($0) }.count
        return Double(found) / Double(words.count) >= 0.67 ? .some(nil) : nil
    }

    /// Parses `tactics.v1` output. nil if it isn't the expected JSON. A tactic is kept only if its name is in
    /// the fixed vocabulary and its evidence is really in the message.
    public static func parse(_ output: String, raw: String) -> (flags: [TacticFlag], claims: [String])? {
        guard let json = LLMDetector.firstJSONObject(in: output), let data = json.data(using: .utf8),
            let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any]
        else { return nil }
        var flags: [TacticFlag] = []
        for item in obj["tactics"] as? [Any] ?? [] {
            guard let t = item as? [String: Any] else { continue }
            let name = spaceOrHyphen.replacing(in: JSText.trim(t["tactic"] as? String ?? "").lowercased(), with: "_")
            guard let id = TacticID(rawValue: name), let evidence = verifiedEvidence(t["evidence"] as? String ?? "", in: raw) else { continue }
            flags.append(TacticFlag(tactic: id, evidence: evidence, source: .model, detail: nil, weight: id.weight))
        }
        return (flags, (obj["claims"] as? [Any] ?? []).compactMap { $0 as? String })
    }

    /// Pattern flags first, then model flags for tactics the patterns didn't find.
    public static func merge(pattern: [TacticFlag], model: [TacticFlag]) -> [TacticFlag] {
        var out = pattern
        for f in model where !out.contains(where: { $0.tactic == f.tactic }) { out.append(f) }
        return out
    }

    /// Cleans the model's claims: one line each, 8–240 characters, no duplicates, at most `maxClaims`.
    public static func cleanClaims(_ claims: [String]) -> [String] {
        var out: [String] = []
        var seen: Set<String> = []
        for c in claims {
            let oneLine = Normaliser.normalise(lineBreaks.replacing(in: c, with: " ")).text
            let line = JSText.trim(leadingBullet.replacing(in: JSText.trim(oneLine), with: ""))
            guard line.utf16.count >= 8, letter.test(line) else { continue }
            var clipped = line
            if line.utf16.count > 240 {
                var head = String(line.utf16.prefix(237)) ?? line
                while let last = head.unicodeScalars.last, JSText.isWhitespace(last) { head.unicodeScalars.removeLast() }
                clipped = head + "…"
            }
            guard seen.insert(FoldedSearch.fold(clipped)).inserted else { continue }
            out.append(clipped)
            if out.count == maxClaims { break }
        }
        return out
    }
}
