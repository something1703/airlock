import AirlockCore
import AirlockProof
import Foundation

/// Fictional sample messages for Proof ("Try a sample") and the scripted demo engines — the native twin of
/// `web/src/app/proofSamples.ts`. Every name, company, domain, amount and code here is made up.
struct ProofSample: Sendable, Identifiable {
    let id: String
    let label: String
    let message: String
    /// What the demo's "on-device model" answers to `tactics.v1`.
    let tactics: [(tactic: String, evidence: String)]
    let claims: [String]
    /// What the demo's "Gemini + Google Search" answers to `claimcheck.v1`, one per claim.
    let cloud: [String]
}

enum ProofSamples {
    static let all: [ProofSample] = [
        ProofSample(
            id: "bank", label: String(localized: "A text from “your bank”"),
            message:
                "Lakeview Bank: we noticed a suspicious payment of £740 on your card. Your account has been frozen. To unlock it, reply with the 6-digit code we just sent you within 2 hours. Do not share this message with anyone.",
            tactics: [("secrecy", "Do not share this message with anyone"), ("authority", "Lakeview Bank")],
            claims: ["A bank has frozen the account because of a suspicious payment", "The account can be unlocked by replying with a one-time code"],
            cloud: [
                "VERDICT: LIKELY_SCAM\nWHY: Texts saying an account is frozen after a \"suspicious payment\" are a widely reported bank-impersonation scam. Banks say they'll ask you to call the number on your card instead.\nDO:\n- Call the number on the back of your card.\n- Check your account in your bank's official app.\nDONT:\n- Don't use any number or link from the message.",
                "VERDICT: LIKELY_SCAM\nWHY: Banks don't ask customers to send one-time codes by text. Consumer guidance lists a request for a code as a common sign of fraud.\nDO:\n- Report the message to your bank.\nDONT:\n- Don't reply with any code.\n- Don't share the code with anyone who calls.",
            ]),
        ProofSample(
            id: "parcel", label: String(localized: "A parcel fee"),
            message:
                "Swiftpost: your parcel is on hold because of an unpaid customs fee of 1.99. Pay now at bit.ly/3Fk9xQz or it will be returned to the sender.",
            tactics: [("urgency", "Pay now"), ("fear", "or it will be returned to the sender")],
            claims: ["A parcel is being held until a small customs fee is paid", "The fee can be paid through a link in the text"],
            cloud: [
                "VERDICT: LIKELY_SCAM\nWHY: Small “customs fee” texts are a widely reported delivery scam. Couriers tell customers to check the official tracking page instead.\nDO:\n- Check the tracking number on the courier's official website.\nDONT:\n- Don't pay a fee you weren't expecting.",
                "VERDICT: LIKELY_SCAM\nWHY: Short links hide where they lead, and fake payment pages are used to collect card details.\nDO:\n- Report the text to your mobile provider.\nDONT:\n- Don't pay through the link.\n- Don't enter card details.",
            ]),
        ProofSample(
            id: "dentist", label: String(localized: "A dentist reminder"),
            message: "Reminder from Bright Smile Dental: your check-up is on Tuesday at 3:30pm. Reply C to confirm or call the practice to rebook.",
            tactics: [], claims: ["The reader has a dental check-up booked"],
            cloud: [
                "VERDICT: LIKELY_LEGIT\nWHY: Appointment reminders that only ask you to confirm are normal. This one doesn't ask for money, codes or personal details.\nDO:\n- Call the practice on its usual number if you're unsure.\nDONT:\n- Don't reply with personal details."
            ]),
    ]

    private static func json(_ value: Any) -> String {
        (try? JSONSerialization.data(withJSONObject: value)).map { String(decoding: $0, as: UTF8.self) } ?? "{}"
    }

    /// Demo `tactics.v1`: the sample's scripted answer, or the pattern findings for any other text.
    static func demoTactics(for message: String) -> String {
        let text = message.trimmingCharacters(in: .whitespacesAndNewlines)
        if let s = all.first(where: { $0.message == text }) {
            return json(["tactics": s.tactics.map { ["tactic": $0.tactic, "evidence": $0.evidence] }, "claims": s.claims])
        }
        let found = TacticRules.patternTactics(in: text).map { ["tactic": $0.tactic.rawValue, "evidence": $0.evidence ?? ""] }
        return json(["tactics": found, "claims": ["The message asks the reader to act on what it says"]])
    }

    /// A neutral stand-in for Google's Search Suggestions in demo mode (live mode shows Google's own snippet).
    static let demoEntryPoint =
        "<style>.d{font:13px/1.4 system-ui,sans-serif;border:1px dashed #8a94a6;border-radius:12px;padding:8px 12px;color:#4a5568}@media(prefers-color-scheme:dark){.d{color:#a3aec2}}</style><div class=\"d\">Demo mode · in live mode, Google Search suggestions for this check appear here.</div>"

    /// Demo `claimcheck.v1`: matches the sealed claim to a sample, else answers from the tactics named in the task.
    static func demoClaimCheck(sealed: SealedText, task: TaskSpec) -> GroundedResult {
        var scripted: String?
        for s in all {
            if let i = s.claims.firstIndex(of: sealed.value), i < s.cloud.count { scripted = s.cloud[i] }
        }
        let strong =
            task.instruction.contains(TacticID.credentialRequest.promptName) || task.instruction.contains(TacticID.unusualPayment.promptName)
        let text =
            scripted
            ?? (strong
                ? "VERDICT: LIKELY_SCAM\nWHY: Messages that ask for codes or unusual payments match common scam warnings.\nDO:\n- Contact the organisation using a number from its official website.\nDONT:\n- Don't send money or codes."
                : "VERDICT: UNCLEAR\nWHY: The demo can't check this message against the web.\nDO:\n- Contact the sender through a channel you already trust.\nDONT:\n- Don't click links you weren't expecting.")
        let why = text.components(separatedBy: "\n").first { $0.hasPrefix("WHY: ") }.map { String($0.dropFirst(5)) } ?? ""
        let first = why.components(separatedBy: ". ").first ?? ""
        return GroundedResult(
            result: EngineResult(text: text, modelVersion: "gemini-demo-search", latency: .milliseconds(900)),
            sources: [
                GroundingSource(title: "consumer-advice.example (demo source)", uri: "https://consumer-advice.example/scam-texts", chunkIndex: 0),
                GroundingSource(title: "fraud-help.example (demo source)", uri: "https://fraud-help.example/check-a-message", chunkIndex: 1),
            ],
            supports: first.isEmpty ? [] : [GroundingSupport(text: first, chunkIndices: [0, 1])], searchQueries: [],
            searchEntryPointHTML: demoEntryPoint)
    }
}
