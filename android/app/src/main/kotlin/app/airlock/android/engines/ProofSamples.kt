// Fictional sample messages for Proof ("Try a sample") and the scripted demo engines (port of web/src/app/proofSamples.ts).
// Every name, company, domain, amount and code here is made up.
package app.airlock.android.engines

import app.airlock.core.ClaimContext
import app.airlock.core.GroundedResult
import app.airlock.core.GroundingSource
import app.airlock.core.GroundingSupportRef
import app.airlock.core.Js
import app.airlock.core.Proof
import app.airlock.core.TacticId

/** One sample: the message, what the demo "on-device model" answers to `tactics.v1`, and the demo claim checks (one per claim). */
class ProofSample(val message: String, val tactics: List<Pair<String, String>>, val claims: List<String>, val cloud: List<String>)

object ProofSamples {
    /** In the order of the sample pills on the Proof screen (bank text, parcel fee, dentist reminder). */
    val ALL: List<ProofSample> = listOf(
        ProofSample(
            "Lakeview Bank: we noticed a suspicious payment of £740 on your card. Your account has been frozen. To unlock it, reply with the 6-digit code we just sent you within 2 hours. Do not share this message with anyone.",
            listOf("secrecy" to "Do not share this message with anyone", "authority" to "Lakeview Bank"),
            listOf("A bank has frozen the account because of a suspicious payment", "The account can be unlocked by replying with a one-time code"),
            listOf(
                "VERDICT: LIKELY_SCAM\nWHY: Texts saying an account is frozen after a \"suspicious payment\" are a widely reported bank-impersonation scam. Banks say they'll ask you to call the number on your card instead.\nDO:\n- Call the number on the back of your card.\n- Check your account in your bank's official app.\nDONT:\n- Don't use any number or link from the message.",
                "VERDICT: LIKELY_SCAM\nWHY: Banks don't ask customers to send one-time codes by text. Consumer guidance lists a request for a code as a common sign of fraud.\nDO:\n- Report the message to your bank.\nDONT:\n- Don't reply with any code.\n- Don't share the code with anyone who calls.",
            ),
        ),
        ProofSample(
            "Swiftpost: your parcel is on hold because of an unpaid customs fee of 1.99. Pay now at bit.ly/3Fk9xQz or it will be returned to the sender.",
            listOf("urgency" to "Pay now", "fear" to "or it will be returned to the sender"),
            listOf("A parcel is being held until a small customs fee is paid", "The fee can be paid through a link in the text"),
            listOf(
                "VERDICT: LIKELY_SCAM\nWHY: Small “customs fee” texts are a widely reported delivery scam. Couriers tell customers to check the official tracking page instead.\nDO:\n- Check the tracking number on the courier's official website.\nDONT:\n- Don't pay a fee you weren't expecting.",
                "VERDICT: LIKELY_SCAM\nWHY: Short links hide where they lead, and fake payment pages are used to collect card details.\nDO:\n- Report the text to your mobile provider.\nDONT:\n- Don't pay through the link.\n- Don't enter card details.",
            ),
        ),
        ProofSample(
            "Reminder from Bright Smile Dental: your check-up is on Tuesday at 3:30pm. Reply C to confirm or call the practice to rebook.",
            emptyList(),
            listOf("The reader has a dental check-up booked"),
            listOf("VERDICT: LIKELY_LEGIT\nWHY: Appointment reminders that only ask you to confirm are normal. This one doesn't ask for money, codes or personal details.\nDO:\n- Call the practice on its usual number if you're unsure.\nDONT:\n- Don't reply with personal details."),
        ),
    )

    private fun json(tactics: List<Pair<String, String>>, claims: List<String>): String =
        "{\"tactics\":[" + tactics.joinToString(",") { "{\"tactic\":${Js.quote(it.first)},\"evidence\":${Js.quote(it.second)}}" } + "],\"claims\":[" + claims.joinToString(",") { Js.quote(it) } + "]}"

    /** Demo `tactics.v1`: the sample's scripted answer, or the pattern findings for any other text. */
    fun demoTactics(message: String): String {
        ALL.firstOrNull { it.message.trim() == message.trim() }?.let { return json(it.tactics, it.claims) }
        return json(Proof.patternTactics(message).map { it.tactic.wire to (it.evidence ?: "") }, listOf("The message asks the reader to act on what it says"))
    }

    private val SOURCES = listOf(
        GroundingSource(0, "consumer-advice.example (demo source)", "https://consumer-advice.example/scam-texts"),
        GroundingSource(1, "fraud-help.example (demo source)", "https://fraud-help.example/check-a-message"),
    )

    /** Demo `claimcheck.v1`: matches the sealed claim to a sample, else answers from the tactics found. No search snippet: the UI says so. */
    fun demoClaimCheck(sealedValue: String, ctx: ClaimContext): GroundedResult {
        val sample = ALL.firstOrNull { sealedValue in it.claims }
        val strong = ctx.tactics.any { it == TacticId.CREDENTIAL_REQUEST || it == TacticId.UNUSUAL_PAYMENT }
        val text = sample?.cloud?.getOrNull(sample.claims.indexOf(sealedValue)) ?: if (strong) {
            "VERDICT: LIKELY_SCAM\nWHY: Messages that ask for codes or unusual payments match common scam warnings.\nDO:\n- Contact the organisation using a number from its official website.\nDONT:\n- Don't send money or codes."
        } else {
            "VERDICT: UNCLEAR\nWHY: The demo can't check this message against the web.\nDO:\n- Contact the sender through a channel you already trust.\nDONT:\n- Don't click links you weren't expecting."
        }
        val first = text.substringAfter("WHY: ", "").substringBefore("\n").split(". ")[0]
        return GroundedResult(text, "gemini-demo-search", 900.0, SOURCES, if (first.isNotEmpty()) listOf(GroundingSupportRef(first, listOf(0, 1))) else emptyList(), null, emptyList())
    }
}
