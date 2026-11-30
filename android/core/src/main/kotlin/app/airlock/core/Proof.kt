// Proof mode (docs/02-ARCHITECTURE.md §6.4, docs/04-PROMPTS.md §7): "Is this a scam?" — a port of web/src/engine/proof.ts.
//
//   raw message ─► TacticScanner (pattern rules + `tactics.v1`, phone only) ─► red flags + raw claims
//               ─► ClaimExtractor (cleans the claims) ─► SealPipeline (Strict) ─► EgressGate.seal ─► SealedText
//               ─► [the user confirms, FX-06] ─► ClaimCheckEngine (cloud only + Google Search) ─► restore ─► verdict
//
// The raw message only ever reaches the PhoneOnlyEngine (INV-1, INV-3). The cloud receives each claim as SealedText that
// passed the gate, plus fixed-vocabulary context (tactic ids, a sender type) — never user text. Without the on-device
// model or a connection, the result is built from on-device findings only (INV-9).
package app.airlock.core

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.regex.Pattern
import kotlin.coroutines.cancellation.CancellationException

// MARK: Vocabularies (fixed — the only non-sealed words that may reach the cloud)

/**
 * A pressure tactic. `promptName` is the plain English name sent to the cloud in `{{tactics}}` (a fixed string, no user
 * content); `weight` is how strongly it suggests a scam; `sharePhrase` is the fixed wording of the family warning.
 */
enum class TacticId(val wire: String, val promptName: String, val weight: Int, val sharePhrase: String) {
    URGENCY("urgency", "urgency", 1, "rushes you to act"),
    SECRECY("secrecy", "secrecy", 2, "asks you to keep it secret"),
    AUTHORITY("authority", "authority", 1, "claims to be from an official organisation"),
    FEAR("fear", "fear", 2, "threatens you with a locked account, a fine or the police"),
    UNUSUAL_PAYMENT("unusual_payment", "unusual payment", 3, "asks for an unusual payment, like gift cards or crypto"),
    CREDENTIAL_REQUEST("credential_request", "credential request", 3, "asks for a code, PIN or password"),
    LINK("link", "link to click or app to install", 1, "pushes you to click a link or install something"),
    TOO_GOOD("too_good", "too good to be true", 2, "promises a prize, refund or easy money"),
    EMOTIONAL("emotional", "emotional pressure", 1, "plays on your feelings");

    companion object {
        fun fromWire(s: String): TacticId? = entries.firstOrNull { it.wire == s }
    }
}

/** Who the message claims to come from: a fixed phrase, safe to send. */
enum class SenderType(val phrase: String) {
    BANK("a bank or payment service"), DELIVERY("a delivery company"), GOVERNMENT("a government agency"), TECH_SUPPORT("tech support"),
    UTILITY("a phone or utility company"), SHOP("an online shop or service"), EMPLOYER("an employer or boss"), FAMILY("a family member or friend"),
    UNKNOWN("unknown"),
}

/** A fixed explanation from the pattern rules (`text` is the reference wording; apps show their own localised string). */
enum class FlagDetail(val text: String) {
    GIFT_CARDS("Asks for gift cards — real organisations don't take payment this way"),
    CRYPTO("Asks for cryptocurrency — payments that can't be reversed"),
    HARD_TO_REVERSE("Asks for a payment that's hard to get back"),
    CODE_REQUEST("Real organisations don't ask you to send codes or passwords"),
    REMOTE_ACCESS("Asks you to install something or give remote access"),
    DEADLINE("A deadline that leaves no time to check"),
    THREATS("Threats of a loss, a fine or the police"),
    KEEP_QUIET("Being told to keep quiet is a common warning sign"),
    PRIZE("A prize, refund or easy money you didn't expect"),
    EMERGENCY("A sudden personal emergency or new number"),
    OFFICIAL("Says it's from an official body — check that yourself"),
    LINK_SHORTENED("Shortened link — you can't see where it really goes"),
    LINK_ODD_ENDING("Unusual web address ending"),
    LINK_BARE_NUMBER("Link to a bare number address, not a named website"),
    LINK_LOGIN_COPY("Link looks like a copy of a login page"),
    LINK_MISMATCH("The link doesn't match who the message claims to be from"),
    LINK_NOT_GOVERNMENT("Claims to be official, but the link isn't a government website"),
}

enum class FlagSource { PATTERN, MODEL }

/** One red flag. `evidence` is a quote from the message — shown on this device only, never sent. */
data class TacticFlag(val tactic: TacticId, val evidence: String?, val source: FlagSource, val detail: FlagDetail?, val weight: Int)

/** A link in the message with its most worrying property (`detail` null = nothing odd about the address itself). */
data class LinkFinding(val url: String, val host: String, val detail: FlagDetail?, val weight: Int)

// MARK: Cloud contract

/** One web page the cloud model used to ground its answer. `chunkIndex` is what the supports refer to. */
data class GroundingSource(val chunkIndex: Int, val title: String, val uri: String)

/** A piece of the answer text and the chunks that support it. */
data class GroundingSupportRef(val text: String, val chunkIndices: List<Int>)

/**
 * A Google Search–grounded answer. `searchEntryPointHtml` is Google's Search Suggestions snippet — it must be displayed,
 * unmodified, with the answer.
 */
data class GroundedResult(
    val text: String,
    val modelVersion: String,
    val latencyMs: Double,
    val sources: List<GroundingSource> = emptyList(),
    val supports: List<GroundingSupportRef> = emptyList(),
    val searchEntryPointHtml: String? = null,
    val webSearchQueries: List<String> = emptyList(),
) {
    override fun toString(): String = "GroundedResult($modelVersion, ${sources.size} sources)"
}

/** What the claim check may know besides the sealed claim: fixed vocabularies only, never user text. */
data class ClaimContext(val tactics: List<TacticId>, val senderType: SenderType)

/**
 * Proof mode's cloud check (`claimcheck.v1`): cloud-only Gemini with Google Search grounding. Accepts ONLY [SealedText]
 * plus fixed-vocabulary context (INV-1); never runs on device.
 */
interface ClaimCheckEngine {
    suspend fun check(sealedClaim: SealedText, context: ClaimContext): GroundedResult
}

// MARK: Results

enum class ClaimVerdict { LIKELY_SCAM, UNCLEAR, LIKELY_LEGIT }

/** One line of the answer, with where it sits in the model text (for inline grounding citations). */
data class AnswerItem(val text: String, val start: Int, val end: Int)

data class ParsedCheck(val verdict: ClaimVerdict, val why: List<AnswerItem>, val doThis: List<AnswerItem>, val dont: List<AnswerItem>)

/** A grounding source as shown: numbered in the order Gemini cited them. */
data class NumberedSource(val n: Int, val title: String, val uri: String)

/** `modelText` has placeholders; `restored` is for display on this device; `cites` are source numbers. */
data class CitedItem(val modelText: String, val restored: RestoreResult, val cites: List<Int>)

data class ClaimFinding(
    val verdict: ClaimVerdict,
    val why: List<CitedItem>,
    val doThis: List<CitedItem>,
    val dont: List<CitedItem>,
    val sources: List<NumberedSource>,
    /** Google's Search Suggestions snippet; must be shown with this finding, unmodified. */
    val searchEntryPointHtml: String?,
    val webSearchQueries: List<String>,
    val modelVersion: String,
    val latencyMs: Double,
)

/** A claim and its gate-checked sealed form; `sealed` is null when the gate blocked it (it stays on the device). */
data class SealedClaim(val claim: String, val sealed: SealedText?)

sealed interface ClaimOutcome {
    val claim: String

    data class Checked(override val claim: String, val sealed: SealedText, val finding: ClaimFinding, val receiptId: String?) : ClaimOutcome

    /** The gate blocked it: the claim still looked private, so it stayed on this device. */
    data class Kept(override val claim: String) : ClaimOutcome
    data class Failed(override val claim: String, val sealed: SealedText, val error: EngineErrorCode) : ClaimOutcome

    /** Sealed, but not sent (offline, no cloud, not confirmed, or not chosen). */
    data class NotSent(override val claim: String, val sealed: SealedText?) : ClaimOutcome
}

enum class ProofVerdict { LIKELY_SCAM, UNSURE, LOOKS_LEGIT }

enum class ProofMode {
    /** At least one claim was checked against the web. */
    CHECKED,
    OFFLINE,

    /** The on-device model is unavailable or failed — rules only, nothing sent (INV-9). */
    ON_DEVICE_UNAVAILABLE,

    /** No checkable claims. */
    NO_CLAIMS,

    /** Every claim still looked private after sealing — nothing sent. */
    ALL_KEPT,
    CLOUD_FAILED,

    /** No cloud engine (no Firebase config) or Proof switched off in Remote Config. */
    NO_CLOUD,

    /** Sealed claims are ready; nothing is sent until the user confirms (FX-06). Continue with [Proof.continueProof]. */
    AWAITING_CONFIRM,

    /** The user chose not to check on the web. */
    KEPT_ON_DEVICE,
}

enum class ProofStage { SCANNING, SEALING, CHECKING, DONE }

data class ProofResult(
    val mode: ProofMode,
    val verdict: ProofVerdict,
    val score: Int,
    val flags: List<TacticFlag>,
    val senderType: SenderType,
    val claims: List<ClaimOutcome>,
    /** Placeholder → real value for the claims (local only, used to restore answers). */
    val entities: EntityMap,
    /** The cloud error behind `CLOUD_FAILED` (a code, never content). */
    val cloudError: EngineErrorCode?,
    val elapsedMs: Double,
    /** Present only while `AWAITING_CONFIRM`: the sealed claims and context [Proof.continueProof] needs. Local only. */
    val pending: Pending? = null,
) {
    data class Pending(val claims: List<SealedClaim>, val tactics: List<TacticId>, val sealMs: Double)

    override fun toString(): String = "ProofResult($mode, $verdict, ${claims.size} claims)"
}

/** What the on-device scan found. `claims` come from the message, so they must be sealed before leaving. */
data class TacticScan(val flags: List<TacticFlag>, val claims: List<String>, val senderType: SenderType, val modelStatus: Status) {
    enum class Status { OK, UNAVAILABLE, FAILED }
}

/** Everything Proof needs. `settings` are the app's seal settings; Proof always seals in Strict. */
data class ProofDeps(
    val phone: PhoneOnlyEngine,
    val claimCheck: ClaimCheckEngine?,
    val patterns: PatternDetector,
    val vault: List<VaultEntry>,
    val prompts: PromptLibrary,
    val settings: SealSettings = SealSettings(),
    /** Remote Config `feature_proof`. */
    val proofEnabled: Boolean = true,
    val armorExpected: Boolean = false,
    val online: Boolean = true,
    /** Each claim that reaches Gemini gets a receipt in the local chain. */
    val ledger: ReceiptLedger? = null,
    val threadId: String = "proof",
    /**
     * FX-06: only when true does [Proof.run] go on to the web check by itself. Otherwise it stops at `AWAITING_CONFIRM` and
     * the caller sends the claims with [Proof.continueProof] once the user agrees.
     */
    val autoConfirm: Boolean = false,
    /** Longest message `tactics.v1` reads (the on-device window, with room for output). The pattern rules read it all. */
    val maxTacticsInput: Int = Proof.MAX_TACTICS_INPUT,
)

object Proof {
    const val MAX_TACTICS_INPUT = 8000
    const val MAX_CLAIMS = 3

    /** At or above this, the red flags alone make a message look like a scam. */
    const val STRONG_SCORE = 5

    // MARK: Pattern pre-checks (deterministic, run first)

    private val SHORTENERS = setOf("bit.ly", "tinyurl.com", "t.co", "goo.gl", "ow.ly", "is.gd", "buff.ly", "cutt.ly", "rebrand.ly", "shorturl.at", "tiny.cc", "rb.gy", "t.ly", "s.id", "bl.ink", "shorturl.ca", "v.gd", "qrco.de")
    private val ODD_TLDS = setOf("xyz", "top", "click", "live", "icu", "online", "site", "link", "support", "tk", "ml", "ga", "cf", "gq", "vip", "club", "win", "loan", "zip", "mov", "rest", "bar", "buzz", "monster", "sbs", "cfd", "cyou", "quest", "info")
    private const val BARE_TLDS = "com|net|org|info|biz|io|co|uk|us|ca|au|in|de|fr|ie|nz|ly|me|xyz|top|click|live|icu|online|site|shop|app|link|support|help|gov|edu|ru|cn|tk|ml|ga|cf|gq|cc|ws|vip|club|win|loan|zip|mov|rest|bar|buzz|monster|sbs|cfd|cyou|quest|example"
    private val URL_RE = Js.pattern(
        """\b(?:https?://[^\s<>"'()\]]+|www\.[^\s<>"'()\]]+|(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+(?:$BARE_TLDS)\b(?:/[^\s<>"'()\]]*)?)""", ignoreCase = true,
    )
    private val LOGIN_WORDS = Js.pattern("(?:^|[.-])(?:login|log-in|signin|secure|verify|verification|account|update|support|billing|confirm|auth|wallet|refund|unlock|recover|helpdesk|service)(?:[.-]|$)")
    private val GOV_SUFFIX = Js.pattern("\\.(?:gov|mil)(?:\\.[a-z]{2})?$|\\.gc\\.ca$|\\.europa\\.eu$|\\.nhs\\.uk$")
    private val IMPERSONATED = listOf("paypal", "amazon", "apple", "icloud", "netflix", "microsoft", "google", "usps", "fedex", "dhl", "royalmail", "evri", "hmrc", "irs", "chase", "wellsfargo", "barclays", "hsbc", "santander", "coinbase", "binance", "whatsapp", "facebook", "instagram")
    private val BRAND_WORD = Js.pattern("""(?<=[a-z,] )[A-Z][A-Za-z]{3,}\b""")
    private val SCHEME = Js.pattern("^https?://", ignoreCase = true)
    private val HOST_END = Regex("[/?#:]")
    private val TRAILING_DOTS = Regex("\\.+$")
    private val TRAILING_PUNCT = Regex("[.,;:!?]+$")
    private val BARE_IP = Regex("^[0-9]{1,3}(?:\\.[0-9]{1,3}){3}$")
    private val SECOND_LEVELS = setOf("co", "com", "org", "gov", "ac", "net", "gc", "nhs", "ltd")

    private fun Pattern.matches(s: String): Sequence<java.util.regex.MatchResult> = sequence {
        val m = matcher(s)
        while (m.find()) yield(m.toMatchResult())
    }

    /** Host of a matched link, lowercase, without `www.`. */
    fun linkHost(url: String): String =
        SCHEME.matcher(url).replaceFirst("").split(HOST_END)[0].lowercase().replace(TRAILING_DOTS, "").removePrefix("www.")

    /** Registrable domain: last two labels, or three for `co.uk`-style second levels. */
    fun registrableDomain(host: String): String {
        val labels = host.split(".")
        if (labels.size <= 2) return host
        val sld = labels[labels.size - 2]
        val tld = labels[labels.size - 1]
        val n = if (tld.length == 2 && sld in SECOND_LEVELS) 3 else 2
        return labels.takeLast(n).joinToString(".")
    }

    /** Every link in the message with its most worrying property. */
    fun linkFindings(raw: String, senderType: SenderType): List<LinkFinding> {
        // Brand-like words: the usual impersonated names, plus capitalised words mid-sentence ("your Examplebank card").
        val brands = LinkedHashSet(IMPERSONATED)
        for (m in BRAND_WORD.matches(raw)) brands.add(m.group().lowercase())
        val out = ArrayList<LinkFinding>()
        for (m in URL_RE.matches(raw)) {
            val url = m.group().replace(TRAILING_PUNCT, "")
            val host = linkHost(url)
            if (!host.contains(".")) continue
            val reg = registrableDomain(host)
            val main = reg.split(".")[0]
            val tld = host.split(".").last()
            var detail: FlagDetail? = null
            var weight = 1
            fun worse(d: FlagDetail, w: Int) {
                if (w > weight || detail == null) {
                    detail = d
                    weight = maxOf(weight, w)
                }
            }
            if (host in SHORTENERS) worse(FlagDetail.LINK_SHORTENED, 2)
            if (tld in ODD_TLDS) worse(FlagDetail.LINK_ODD_ENDING, 2)
            if (BARE_IP.matches(host)) worse(FlagDetail.LINK_BARE_NUMBER, 3)
            val prefix = host.substring(0, maxOf(0, host.length - reg.length))
            if (LOGIN_WORDS.matcher(".$prefix$main.").find() && main.contains("-")) worse(FlagDetail.LINK_LOGIN_COPY, 3)
            val labels = host.split(".").dropLast(1)
            val borrowed = brands.any { b -> (b in labels && main != b) || (b in IMPERSONATED && main.contains("-") && b in main.split("-")) }
            if (borrowed) worse(FlagDetail.LINK_MISMATCH, 3)
            if (senderType == SenderType.GOVERNMENT && !GOV_SUFFIX.matcher(host).find()) worse(FlagDetail.LINK_NOT_GOVERNMENT, 3)
            out.add(LinkFinding(url, host, detail, weight))
        }
        return out
    }

    /** `negatable`: a match preceded by "never", "don't" … is a warning, not a request ("never share this code"). */
    private class Rule(val tactic: TacticId, src: String, val detail: FlagDetail, val weight: Int = tactic.weight, val negatable: Boolean = false) {
        val re: Pattern = Js.pattern(src, ignoreCase = true)
    }

    private val RULES = listOf(
        Rule(TacticId.UNUSUAL_PAYMENT, """\b(?:gift ?cards?|itunes cards?|google play cards?|steam cards?|apple gift|amazon gift|vanilla (?:visa|card)|voucher codes?)\b""", FlagDetail.GIFT_CARDS),
        Rule(TacticId.UNUSUAL_PAYMENT, """\b(?:bitcoin|btc|ethereum|usdt|tether|crypto(?:currency)? wallet|bc1[a-z0-9]{25,59}|0x[a-f0-9]{40})\b""", FlagDetail.CRYPTO),
        Rule(TacticId.UNUSUAL_PAYMENT, """\b(?:western union|moneygram|wire (?:the )?(?:money|transfer|funds)|zelle|venmo|cash ?app|friends and family)\b""", FlagDetail.HARD_TO_REVERSE, weight = 2),
        Rule(
            TacticId.CREDENTIAL_REQUEST,
            """\b(?:send|share|reply with|text (?:me|us|back)|tell (?:me|us)|give (?:me|us)|read (?:me|us|it|out)|forward|provide)\b[^.!?\n]{0,30}\b(?:code|pin|password|passcode|otp|one[- ]time|login details|security (?:number|question)s?|card details)\b""",
            FlagDetail.CODE_REQUEST, negatable = true,
        ),
        Rule(TacticId.LINK, """\b(?:anydesk|teamviewer|quick ?support|remote access|install (?:this|the|our) app|download (?:this|the|our) app|\.apk\b)""", FlagDetail.REMOTE_ACCESS, weight = 3),
        Rule(TacticId.URGENCY, """\b(?:within (?:the next )?\d+ ?(?:minutes?|mins?|hours?|hrs?)|immediately|act now|right away|final (?:notice|warning|reminder)|last chance|urgent(?:ly)?|today only|before midnight|expires? today)\b""", FlagDetail.DEADLINE),
        Rule(TacticId.FEAR, """\b(?:(?:account|card|access|number)\s+(?:has been|is|will be|was)\s+(?:locked|suspended|frozen|closed|blocked|disabled|restricted)|arrest(?:ed)?|warrant|legal action|lawsuit|prosecut\w*|penalt(?:y|ies)|deport\w*)\b""", FlagDetail.THREATS),
        Rule(TacticId.SECRECY, """\b(?:don'?t tell|do not tell|keep (?:this|it) (?:between us|secret|quiet|confidential|to yourself)|tell no ?one|don'?t mention)\b""", FlagDetail.KEEP_QUIET),
        Rule(TacticId.TOO_GOOD, """\b(?:you(?:'ve| have) (?:won|been selected)|claim your (?:prize|reward|refund|gift)|lottery|jackpot|guaranteed (?:returns?|profits?)|double your money|risk[- ]free (?:returns?|investment))\b""", FlagDetail.PRIZE),
        Rule(TacticId.EMOTIONAL, """\b(?:hi (?:mum|mom|dad)\b|new number|lost my phone|broke my phone|family emergency|i'?m in (?:trouble|hospital|jail))""", FlagDetail.EMERGENCY),
        Rule(TacticId.AUTHORITY, """\b(?:police|irs|hmrc|tax office|social security|federal|fraud (?:team|department)|security team|tech support|microsoft support|apple support)\b""", FlagDetail.OFFICIAL),
    )

    private val NEGATION = Js.pattern("\\b(?:never|don'?t|do not|won'?t|will not|no one should|nobody will)\\b[^.!?]*$")

    private fun negated(text: String, at: Int): Boolean = NEGATION.matcher(text.substring(maxOf(0, at - 24), at).lowercase()).find()

    /** Deterministic red flags: link mismatch, shortened URLs, gift cards, crypto, code requests … */
    fun patternTactics(raw: String, senderType: SenderType = senderTypeOf(raw)): List<TacticFlag> {
        val flags = ArrayList<TacticFlag>()
        for (rule in RULES) {
            for (m in rule.re.matches(raw)) {
                if (rule.negatable && negated(raw, m.start())) continue
                flags.add(TacticFlag(rule.tactic, Js.trim(m.group()), FlagSource.PATTERN, rule.detail, rule.weight))
                break
            }
        }
        for (l in linkFindings(raw, senderType)) {
            if (l.detail != null) flags.add(TacticFlag(TacticId.LINK, l.url, FlagSource.PATTERN, l.detail, l.weight))
        }
        return flags
    }

    // MARK: Sender type (rules, on device)

    /** Keyword lists per sender type; on a tie the earlier type wins (a "customs fee" on a parcel is a delivery text). */
    private val SENDER_WORDS: List<Pair<SenderType, Pattern>> = listOf(
        SenderType.DELIVERY to """\b(?:parcel|package|delivery|deliver|courier|shipment|shipping|usps|ups|fedex|dhl|royal mail|evri|redelivery|tracking)\b""",
        SenderType.BANK to """\b(?:bank(?! holiday)|banking|card|credit union|debit|visa|mastercard|paypal|account number|overdraft|statement|transfer|payee)\b""",
        SenderType.GOVERNMENT to """\b(?:tax|irs|hmrc|revenue|government|police|court|fine|social security|dmv|council|immigration|visa application|customs|benefits?|refund from|federal)\b""",
        SenderType.TECH_SUPPORT to """\b(?:tech support|microsoft|windows|virus|malware|your computer|icloud|apple id|antivirus|hacked)\b""",
        SenderType.UTILITY to """\b(?:electricity|energy|gas bill|water bill|broadband|phone bill|mobile plan|carrier|utility|meter)\b""",
        SenderType.SHOP to """\b(?:order|subscription|netflix|amazon|prime|membership|purchase|prize|reward|voucher|store)\b""",
        SenderType.EMPLOYER to """\b(?:boss|ceo|manager|hr department|payroll|the team|my meeting|in a meeting|colleague|job offer|recruit\w*)\b""",
        SenderType.FAMILY to """\b(?:mum|mom|dad|grandma|grandpa|son|daughter|it'?s me|new number|lost my phone|love you|darling|sweetheart)\b""",
    ).map { (t, src) -> t to Js.pattern(src, ignoreCase = true) }

    fun senderTypeOf(raw: String): SenderType {
        var best = SenderType.UNKNOWN
        var bestCount = 0
        for ((type, re) in SENDER_WORDS) {
            val count = re.matches(raw).count()
            if (count > bestCount) {
                best = type
                bestCount = count
            }
        }
        return best
    }

    // MARK: TacticScanner (`tactics.v1`, phone only)

    private val QUOTE_EDGES = Regex("^[\"'“”‘’]+|[\"'“”‘’]+$")
    private val NON_WORD = Regex("[^\\p{L}\\p{N}]+")
    private val SPACE_OR_DASH = Js.pattern("[\\s-]+")

    /** Model evidence that is really in the message. `quote` is null when it only matches loosely (shown without a quote). */
    private class Evidence(val quote: String?)

    /** Keeps a model-reported tactic only if its evidence is really in the message (drops hallucinations). */
    private fun verifiedEvidence(evidence: String, raw: String): Evidence? {
        val e = Js.trim(evidence).replace(QUOTE_EDGES, "")
        if (e.isEmpty()) return null
        if (FoldedSearch.contains(e, raw)) return Evidence(if (e.length > 140) e.substring(0, 137) + "…" else e)
        val words = FoldedSearch.fold(e).split(NON_WORD).filter { it.length >= 3 }
        if (words.isEmpty()) return null
        val hay = FoldedSearch.fold(raw)
        val found = words.count { hay.contains(it) }
        return if (found.toDouble() / words.size >= 0.67) Evidence(null) else null
    }

    private fun jsString(v: Any?): String = when (v) {
        null -> ""
        is String -> v
        else -> v.toString()
    }

    data class TacticsOutput(val flags: List<TacticFlag>, val claims: List<String>)

    /** Parses `tactics.v1` output. Returns null if it isn't the expected JSON. */
    fun parseTacticsOutput(output: String, raw: String): TacticsOutput? {
        val o = ModelJson.firstObject(output) ?: return null
        val flags = ArrayList<TacticFlag>()
        for (t in (o["tactics"] as? List<*>).orEmpty()) {
            val item = t as? Map<*, *> ?: continue
            val id = TacticId.fromWire(SPACE_OR_DASH.matcher(Js.trim(jsString(item["tactic"])).lowercase()).replaceAll("_")) ?: continue
            val ev = verifiedEvidence(jsString(item["evidence"]), raw) ?: continue
            flags.add(TacticFlag(id, ev.quote, FlagSource.MODEL, null, id.weight))
        }
        return TacticsOutput(flags, (o["claims"] as? List<*>).orEmpty().filterIsInstance<String>())
    }

    /** Pattern flags first, then model flags for tactics the patterns didn't find. */
    fun mergeFlags(pattern: List<TacticFlag>, model: List<TacticFlag>): List<TacticFlag> {
        val out = ArrayList(pattern)
        for (f in model) if (out.none { it.tactic == f.tactic }) out.add(f)
        return out
    }

    /** Pattern rules on the whole message, then `tactics.v1` on the phone-only engine (INV-3). */
    suspend fun scan(phone: PhoneOnlyEngine, prompts: PromptLibrary, raw: String, maxInput: Int = MAX_TACTICS_INPUT): TacticScan {
        val senderType = senderTypeOf(raw)
        val pattern = patternTactics(raw, senderType)
        var status = TacticScan.Status.OK
        var model: TacticsOutput? = null
        if (phone.availability() != PhoneAvailability.AVAILABLE) status = TacticScan.Status.UNAVAILABLE
        else {
            try {
                val prompt = prompts.render("tactics.v1", mapOf("message" to raw.take(maxInput)))
                model = parseTacticsOutput(phone.respond(PhonePrompt("tactics.v1", prompt), ANALYSIS_OPTIONS).text, raw)
                if (model == null) status = TacticScan.Status.FAILED
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status = if (e is EngineError && e.code == EngineErrorCode.UNAVAILABLE) TacticScan.Status.UNAVAILABLE else TacticScan.Status.FAILED
            }
        }
        return TacticScan(mergeFlags(pattern, model?.flags.orEmpty()), extractClaims(model?.claims.orEmpty()), senderType, status)
    }

    // MARK: ClaimExtractor

    private val NEWLINES = Regex("[\\r\\n]+")
    private val LIST_PREFIX = Js.pattern("^[-*•\\d.)\\s]+")
    private val HAS_LETTER = Regex("\\p{L}")

    /** Cleans the model's claims: one line each, sensible length, no duplicates, at most [MAX_CLAIMS]. */
    fun extractClaims(claims: List<String>): List<String> {
        val out = ArrayList<String>()
        val seen = HashSet<String>()
        for (c in claims) {
            val line = Js.trim(LIST_PREFIX.matcher(Js.trim(Normaliser.normalise(c.replace(NEWLINES, " ")).text)).replaceFirst(""))
            if (line.length < 8 || !HAS_LETTER.containsMatchIn(line)) continue
            val clipped = if (line.length > 240) Js.trim(line.substring(0, 237)) + "…" else line
            if (!seen.add(FoldedSearch.fold(clipped))) continue
            out.add(clipped)
            if (out.size == MAX_CLAIMS) break
        }
        return out
    }

    // MARK: Sealing claims

    data class SealedClaims(val claims: List<SealedClaim>, val result: SealResult)

    private val CANONICAL_TOKEN = Regex("\\[\\[([A-Z]+_(?:[0-9]+|ME))]]")
    private val MANY_NEWLINES = Regex("\\n+")

    /**
     * Seals the claims on the device: the full pipeline (Strict) over all claims at once, plus every Vault name and
     * rule-detected detail from the *whole message* protected wherever it reappears; then each claim line goes through
     * [EgressGate.seal] on its own. A claim the gate blocks stays on the device (`sealed = null`). Returns null if the
     * on-device model couldn't read the claims (INV-9: nothing is sent).
     */
    suspend fun sealClaims(raw: String, claims: List<String>, deps: ProofDeps): SealedClaims? {
        val settings = deps.settings.copy(dial = DialPreset.STRICT, taskSummary = "checking whether a message they received is a scam")
        val pipeline = SealPipeline(deps.phone, deps.patterns, deps.vault, deps.prompts, settings)
        var result = try {
            pipeline.run(claims.joinToString("\n"))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        if (result.reasons.any { it is ReviewReason.PhoneUnavailable || it is ReviewReason.LlmFailed || it is ReviewReason.Refused }) return null
        // Details found anywhere in the message (Vault names, contacts, IDs, codes, addresses) stay sealed in the claims too.
        val fromMessage = (VaultMatcher(deps.vault).detect(raw) + deps.patterns.detect(raw)).filter { it.category != PrivacyCategory.DATE && it.category != PrivacyCategory.QUASI }
        var overrides: Map<PlaceholderId, UserOverride> = emptyMap()
        for (c in fromMessage) {
            if (!FoldedSearch.contains(c.text, result.normalised.text)) continue
            val p = pipeline.protect(result, c.text, c.category, overrides, result.acceptedRisks)
            result = p.result
            overrides = p.overrides
        }
        val gate = EgressGate(deps.patterns, deps.vault)
        val lines = result.draft.text.split("\n")
        val units = if (lines.size == claims.size) lines.mapIndexed { i, l -> claims[i] to Js.trim(l) }
        else listOf(claims.joinToString(" ") to Js.trim(result.draft.text.replace(MANY_NEWLINES, " ")))
        val sealed = units.map { (claim, line) ->
            val used = CANONICAL_TOKEN.findAll(line).mapTo(HashSet()) { it.groupValues[1] }
            val draft = result.draft.copy(text = line, legend = result.draft.legend.filter { it.placeholder in used }, replacements = emptyList())
            try {
                SealedClaim(claim, gate.seal(draft))
            } catch (_: GateBlocked) {
                SealedClaim(claim, null)
            }
        }
        return SealedClaims(sealed, result)
    }

    // MARK: claimcheck.v1

    /** Renders `claimcheck.v1`. `{{sealed_claims}}` is exactly the gate-checked outbound text (value + legend). */
    fun claimCheckPrompt(prompts: PromptLibrary, sealed: SealedText, ctx: ClaimContext): String {
        val tactics = if (ctx.tactics.isEmpty()) "none found" else ctx.tactics.distinct().joinToString(", ") { it.promptName }
        return prompts.render("claimcheck.v1", mapOf("sealed_claims" to sealed.outbound(), "tactics" to tactics, "sender_type" to ctx.senderType.phrase))
    }

    private val HEADER = Js.pattern("^[\\s>#*_-]*(VERDICT|WHY|DON['’]?T|DO NOT|DO)\\b[\\s*_]*[:：–-][\\s*_]*", ignoreCase = true)
    private val BULLET = Js.pattern("^[\\s>*_-]*(?:[-*•·]|\\d+[.)])?\\s*")
    private val BOLD = Regex("\\*\\*|__")
    private val VERDICT_WORD = Js.pattern("LIKELY[\\s_]*SCAM|LIKELY[\\s_]*LEGIT|UNCLEAR", ignoreCase = true)
    private val SEMI = Js.pattern(";\\s")
    private val SEMI_SPLIT = Js.pattern(";\\s+")
    private val SPACES = Js.pattern("\\s+")

    private class Piece(val text: String, val start: Int)

    private fun splitInline(body: String, start: Int): List<Piece> {
        if (!SEMI.matcher(body).find()) return listOf(Piece(body, start))
        val out = ArrayList<Piece>()
        var at = 0
        // JavaScript's split keeps trailing empty strings; a limit of -1 does the same here.
        for (piece in SEMI_SPLIT.split(body, -1)) {
            val idx = body.indexOf(piece, at)
            out.add(Piece(piece, start + idx))
            at = idx + piece.length
        }
        return out
    }

    private enum class Section { VERDICT, WHY, DO, DONT }

    /** Parses the VERDICT / WHY / DO / DONT format. Tolerates markdown, bullets and inline lists. */
    fun parseClaimCheck(text: String): ParsedCheck {
        val sections = Section.entries.associateWith { ArrayList<AnswerItem>() }
        var current: Section? = null
        var offset = 0
        for (line in text.split("\n")) {
            val lineStart = offset
            offset += line.length + 1
            var body = line
            var bodyStart = lineStart
            val h = HEADER.matcher(line)
            if (h.find()) {
                val name = h.group(1).uppercase().replace("'", "").replace("’", "")
                current = if (name == "DO NOT") Section.DONT else Section.valueOf(name)
                body = line.substring(h.end())
                bodyStart = lineStart + h.end()
            }
            val section = current ?: continue
            val parts = if (section == Section.DO || section == Section.DONT) splitInline(body, bodyStart) else listOf(Piece(body, bodyStart))
            for (part in parts) {
                val b = BULLET.matcher(part.text)
                val bullet = if (b.find()) b.group() else ""
                val clean = Js.trim(part.text.substring(bullet.length).replace(BOLD, ""))
                if (clean.isNotEmpty()) sections.getValue(section).add(AnswerItem(clean, part.start + bullet.length, part.start + part.text.length))
            }
        }
        val verdictText = sections.getValue(Section.VERDICT).joinToString(" ") { it.text }.ifEmpty { text }
        val m = VERDICT_WORD.matcher(verdictText)
        val v = if (m.find()) SPACES.matcher(m.group().uppercase()).replaceAll("_") else ""
        val verdict = when (v) {
            "LIKELY_SCAM" -> ClaimVerdict.LIKELY_SCAM
            "LIKELY_LEGIT" -> ClaimVerdict.LIKELY_LEGIT
            else -> ClaimVerdict.UNCLEAR
        }
        return ParsedCheck(verdict, sections.getValue(Section.WHY), sections.getValue(Section.DO).take(4), sections.getValue(Section.DONT).take(3))
    }

    // MARK: Grounding display

    /** Only http(s) links are shown (a source can never become `javascript:`). */
    fun safeHttpUrl(uri: String): String? = try {
        val u = java.net.URI(Js.trim(uri))
        val scheme = u.scheme?.lowercase()
        if ((scheme == "https" || scheme == "http") && !u.host.isNullOrEmpty()) u.toString() else null
    } catch (_: Exception) {
        null
    }

    data class Citations(val sources: List<NumberedSource>, val cites: List<List<Int>>)

    /** Numbers the usable sources and attaches inline citations to each answer line that a support overlaps. */
    fun cite(modelText: String, items: List<AnswerItem>, sources: List<GroundingSource>, supports: List<GroundingSupportRef>): Citations {
        val byChunk = HashMap<Int, Int>()
        val numbered = ArrayList<NumberedSource>()
        val byUri = HashMap<String, Int>()
        for (s in sources.sortedBy { it.chunkIndex }) {
            val uri = safeHttpUrl(s.uri) ?: continue
            val n = byUri.getOrPut(uri) {
                numbered.add(NumberedSource(numbered.size + 1, Js.trim(s.title).ifEmpty { java.net.URI(uri).host }, uri))
                numbered.size
            }
            byChunk[s.chunkIndex] = n
        }
        val cites = items.map { java.util.TreeSet<Int>() }
        for (sup in supports) {
            val t = Js.trim(sup.text)
            if (t.isEmpty()) continue
            val at = modelText.indexOf(t)
            if (at < 0) continue
            val end = at + t.length
            items.forEachIndexed { i, it ->
                if (it.start < end && at < it.end) for (c in sup.chunkIndices) byChunk[c]?.let { n -> cites[i].add(n) }
            }
        }
        return Citations(numbered, cites.map { it.toList() })
    }

    // MARK: Verdict

    /** Sum of the strongest flag per tactic. */
    fun tacticScore(flags: List<TacticFlag>): Int = flags.groupBy { it.tactic }.values.sumOf { fs -> fs.maxOf { it.weight } }

    /**
     * Combines on-device red flags with the web check. Never "Looks legitimate" without a web check, and never over strong
     * red flags. Copy built on this must still say Airlock can't be sure.
     */
    fun aggregateVerdict(flags: List<TacticFlag>, findings: List<ClaimVerdict>): ProofVerdict {
        val score = tacticScore(flags)
        if (findings.isEmpty()) return if (score >= STRONG_SCORE) ProofVerdict.LIKELY_SCAM else ProofVerdict.UNSURE
        if (ClaimVerdict.LIKELY_SCAM in findings) return ProofVerdict.LIKELY_SCAM
        val allLegit = findings.all { it == ClaimVerdict.LIKELY_LEGIT }
        if (score >= STRONG_SCORE) return if (allLegit) ProofVerdict.UNSURE else ProofVerdict.LIKELY_SCAM
        if (allLegit) return ProofVerdict.LOOKS_LEGIT
        if (score == 0 && ClaimVerdict.LIKELY_LEGIT in findings) return ProofVerdict.LOOKS_LEGIT
        return ProofVerdict.UNSURE
    }

    private fun toFinding(g: GroundedResult, entities: EntityMap): ClaimFinding {
        val parsed = parseClaimCheck(g.text)
        val items = parsed.why + parsed.doThis + parsed.dont
        val c = cite(g.text, items, g.sources, g.supports)
        val ctx = RestoreContext(entities)
        var k = 0
        fun wrap(xs: List<AnswerItem>) = xs.map { CitedItem(it.text, Restorer.restore(it.text, ctx), c.cites.getOrElse(k++) { emptyList() }) }
        return ClaimFinding(parsed.verdict, wrap(parsed.why), wrap(parsed.doThis), wrap(parsed.dont), c.sources, g.searchEntryPointHtml, g.webSearchQueries, g.modelVersion, g.latencyMs)
    }

    private fun now(): Double = System.nanoTime() / 1e6

    private fun unsent(claims: List<SealedClaim>): List<ClaimOutcome> = claims.map { if (it.sealed != null) ClaimOutcome.NotSent(it.claim, it.sealed) else ClaimOutcome.Kept(it.claim) }

    private fun findings(claims: List<ClaimOutcome>): List<ClaimVerdict> = claims.mapNotNull { (it as? ClaimOutcome.Checked)?.finding?.verdict }

    /**
     * The first half of Proof, and with `autoConfirm` the whole flow. Nothing reaches the cloud unless `autoConfirm` is set;
     * otherwise the result is `AWAITING_CONFIRM` (or a mode that explains why nothing can be sent).
     */
    suspend fun run(raw: String, deps: ProofDeps, onStage: (ProofStage) -> Unit = {}): ProofResult {
        val t0 = now()
        val message = Js.trim(Normaliser.normalise(raw).text)
        onStage(ProofStage.SCANNING)
        val scan = scan(deps.phone, deps.prompts, message, deps.maxTacticsInput)
        val tactics = scan.flags.map { it.tactic }.distinct()
        fun done(mode: ProofMode, claims: List<ClaimOutcome>, entities: EntityMap = EntityMap(), cloudError: EngineErrorCode? = null, pending: ProofResult.Pending? = null): ProofResult {
            onStage(ProofStage.DONE)
            return ProofResult(mode, aggregateVerdict(scan.flags, findings(claims)), tacticScore(scan.flags), scan.flags, scan.senderType, claims, entities, cloudError, now() - t0, pending)
        }
        if (scan.modelStatus != TacticScan.Status.OK) return done(ProofMode.ON_DEVICE_UNAVAILABLE, emptyList())
        if (scan.claims.isEmpty()) return done(ProofMode.NO_CLAIMS, emptyList())

        onStage(ProofStage.SEALING)
        val sealedClaims = sealClaims(message, scan.claims, deps) ?: return done(ProofMode.ON_DEVICE_UNAVAILABLE, emptyList())
        val entities = sealedClaims.result.draft.entities
        val notSent = unsent(sealedClaims.claims)
        if (sealedClaims.claims.none { it.sealed != null }) return done(ProofMode.ALL_KEPT, notSent, entities)
        if (deps.claimCheck == null || !deps.proofEnabled) return done(ProofMode.NO_CLOUD, notSent, entities)
        if (!deps.online) return done(ProofMode.OFFLINE, notSent, entities)

        val sealMs = now() - t0
        if (!deps.autoConfirm) return done(ProofMode.AWAITING_CONFIRM, notSent, entities, pending = ProofResult.Pending(sealedClaims.claims, tactics, sealMs))
        onStage(ProofStage.CHECKING)
        val checked = checkSealedClaims(sealedClaims.claims, ClaimContext(tactics, scan.senderType), entities, sealMs, deps.claimCheck, deps)
        return done(checked.mode, checked.outcomes, entities, checked.cloudError)
    }

    private class Checked(val mode: ProofMode, val outcomes: List<ClaimOutcome>, val cloudError: EngineErrorCode?)

    /** Sends the sealed claims (and only those) to the claim check, in parallel, with a receipt for each one sent. */
    private suspend fun checkSealedClaims(claims: List<SealedClaim>, ctx: ClaimContext, entities: EntityMap, sealMs: Double, engine: ClaimCheckEngine, deps: ProofDeps): Checked {
        val armor = if (deps.armorExpected) ArmorStatus.PASS else ArmorStatus.NOT_CONFIGURED
        val outcomes = coroutineScope {
            claims.map { c ->
                async {
                    val sealed = c.sealed ?: return@async ClaimOutcome.Kept(c.claim)
                    val started = now()
                    try {
                        val g = engine.check(sealed, ctx)
                        val receipt = deps.ledger?.append(sealed, deps.threadId, Route.CLOUD_ONLY, g.modelVersion, armor, sealMs, g.latencyMs)
                        ClaimOutcome.Checked(c.claim, sealed, toFinding(g, entities), receipt?.id)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val code = (e as? EngineError)?.code ?: EngineErrorCode.OTHER
                        if (code == EngineErrorCode.ARMOR_BLOCKED) deps.ledger?.append(sealed, deps.threadId, Route.CLOUD_ONLY, "blocked", ArmorStatus.BLOCKED, sealMs, now() - started)
                        ClaimOutcome.Failed(c.claim, sealed, code)
                    }
                }
            }.awaitAll()
        }
        if (outcomes.any { it is ClaimOutcome.Checked }) return Checked(ProofMode.CHECKED, outcomes, null)
        val errors = outcomes.mapNotNull { (it as? ClaimOutcome.Failed)?.error }
        if (EngineErrorCode.OFFLINE in errors) return Checked(ProofMode.OFFLINE, outcomes, null)
        return Checked(ProofMode.CLOUD_FAILED, outcomes, errors.firstOrNull() ?: EngineErrorCode.OTHER)
    }

    /**
     * FX-06 — the second half of Proof, run only after the user has seen the sealed claims and agreed. `keep` lists the
     * claims (by their original text) the user wants checked; the rest stay on the device. With `send = false` nothing is
     * sent at all.
     */
    suspend fun continueProof(prior: ProofResult, deps: ProofDeps, send: Boolean, keep: Set<String>? = null, onStage: (ProofStage) -> Unit = {}): ProofResult {
        val pending = prior.pending
        if (prior.mode != ProofMode.AWAITING_CONFIRM || pending == null) return prior
        val t0 = now()
        fun finish(mode: ProofMode, claims: List<ClaimOutcome>, cloudError: EngineErrorCode? = null): ProofResult {
            onStage(ProofStage.DONE)
            return prior.copy(mode = mode, claims = claims, cloudError = cloudError, verdict = aggregateVerdict(prior.flags, findings(claims)), elapsedMs = prior.elapsedMs + (now() - t0), pending = null)
        }
        val chosen = pending.claims.map { if (keep != null && it.claim !in keep) it.copy(sealed = null) else it }
        if (!send || chosen.none { it.sealed != null }) return finish(ProofMode.KEPT_ON_DEVICE, unsent(pending.claims))
        val engine = deps.claimCheck ?: return finish(ProofMode.NO_CLOUD, unsent(pending.claims))
        if (!deps.online) return finish(ProofMode.OFFLINE, unsent(pending.claims))
        onStage(ProofStage.CHECKING)
        val checked = checkSealedClaims(chosen, ClaimContext(pending.tactics, prior.senderType), prior.entities, pending.sealMs, engine, deps)
        // A claim the user left unticked was sealed but not sent: say so, rather than "looked private".
        val outcomes = checked.outcomes.mapIndexed { i, o -> if (o is ClaimOutcome.Kept && pending.claims[i].sealed != null) ClaimOutcome.NotSent(o.claim, pending.claims[i].sealed) else o }
        return finish(checked.mode, outcomes, checked.cloudError)
    }

    // MARK: Share warning

    /**
     * A friendly heads-up for family, built only from fixed phrases (tactics and sender type) — no names, links, numbers
     * or quotes from the message, and none of Gemini's grounded text. Null for "Looks legitimate".
     */
    fun shareWarning(verdict: ProofVerdict, flags: List<TacticFlag>, senderType: SenderType): String? {
        if (verdict == ProofVerdict.LOOKS_LEGIT) return null
        val kind = if (verdict == ProofVerdict.LIKELY_SCAM) "a message that looks like a scam" else "a suspicious message"
        val from = if (senderType == SenderType.UNKNOWN) "" else " It claimed to be from ${senderType.phrase}."
        val phrases = flags.map { it.tactic }.distinct().map { it.sharePhrase }
        val list = when (phrases.size) {
            0 -> ""
            1 -> " It ${phrases[0]}."
            else -> " It ${phrases.dropLast(1).joinToString(", ")} and ${phrases.last()}."
        }
        return "Heads up: I got $kind.$from$list If you get one like it, don't reply, click links or share codes. Contact the organisation using a number from their official website, not the message."
    }
}
