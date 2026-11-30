package app.airlock.core

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Port of web/tests/proof.test.ts. Reads the same fixture file as the web: web/tests/fixtures/proof/messages.json. */
class ProofTest {
    private class Fx(val id: String, val scam: Boolean, val message: String, val modelJson: String, val claims: List<String>, val entities: List<Pair<String, String>>, val cloud: String, val sensitive: List<String>, val expect: List<ProofVerdict>)

    private fun verdictOf(s: String) = when (s) {
        "likelyScam" -> ProofVerdict.LIKELY_SCAM
        "looksLegit" -> ProofVerdict.LOOKS_LEGIT
        else -> ProofVerdict.UNSURE
    }

    private val fixtures: List<Fx> by lazy {
        val root: JsonElement = Fixtures.json.parseToJsonElement(Fixtures.repoFile("web/tests/fixtures/proof/messages.json").readText())
        root["messages"].list.map { f ->
            Fx(
                f["id"].str, f["kind"].str == "scam", f["message"].str, f["model"].toString(), f["model"]["claims"].strings,
                f["entities"].list.map { it["text"].str to it["type"].str }, f["cloud"].str, f["sensitive"].strings, f["expect"].strings.map(::verdictOf),
            )
        }
    }

    private val prompts = PromptLibrary()
    private val patterns = PatternDetector()
    private val vault = listOf(VaultEntry("me", "Maya Chen", listOf("Maya"), PrivacyCategory.PERSON, "me", true))

    private fun inner(prompt: String): String = prompt.substringAfter("<<<\n", "").substringBefore("\n>>>")

    private fun q(s: String) = Js.quote(s)

    /** A scripted on-device model: tactics.v1 → the fixture's answer; detect.v1 → the fixture's entities found in the chunk. */
    private fun phoneFor(modelJson: String, entities: List<Pair<String, String>>, avail: PhoneAvailability = PhoneAvailability.AVAILABLE) = MockPhoneEngine(avail) { id, text ->
        when (id) {
            "tactics.v1" -> modelJson
            "detect.v1" -> {
                val chunk = inner(text)
                "{\"items\":[" + entities.filter { chunk.contains(it.first) }.joinToString(",") { "{\"text\":${q(it.first)},\"type\":${q(it.second)}}" } + "]}"
            }
            "gen.v1" -> if (text.contains("bank", ignoreCase = true)) "{\"rewrite\":\"a bank\"}" else "{\"rewrite\":\"an organisation\"}"
            "attack.v1" -> "{\"guesses\":[]}"
            else -> "{}"
        }
    }

    private val sources = listOf(
        GroundingSource(0, "consumer-advice.example", "https://consumer-advice.example/scams"),
        GroundingSource(1, "bad", "javascript:alert(1)"),
        GroundingSource(2, "regulator.example", "https://regulator.example/warnings"),
    )
    private val entryPoint = "<style>.c{color:red}</style><div class=\"c\"><a href=\"https://www.google.com/search?q=scam\">scam</a></div>"

    private fun cloudFor(cloud: String) = MockClaimCheckEngine { _, _ ->
        val first = cloud.split("\n")[1].removePrefix("WHY: ").split(". ")[0]
        GroundedResult(cloud, "mock-gemini-search", 1.0, sources, listOf(GroundingSupportRef(first, listOf(0, 2))), entryPoint, listOf("text message scam"))
    }

    private class Kit(val deps: ProofDeps, val phone: MockPhoneEngine, val cloud: MockClaimCheckEngine)

    private fun kit(
        f: Fx, online: Boolean = true, avail: PhoneAvailability = PhoneAvailability.AVAILABLE, cloud: MockClaimCheckEngine? = cloudFor(f.cloud), noCloud: Boolean = false,
        enabled: Boolean = true, ledger: ReceiptLedger? = null, auto: Boolean = true,
    ): Kit {
        val phone = phoneFor(f.modelJson, f.entities, avail)
        val cc = cloud ?: cloudFor(f.cloud)
        return Kit(ProofDeps(phone, if (noCloud) null else cc, patterns, vault, prompts, proofEnabled = enabled, online = online, ledger = ledger, threadId = "proof-test", autoConfirm = auto), phone, cc)
    }

    private fun outbound(cc: MockClaimCheckEngine): List<String> = cc.received.map { Proof.claimCheckPrompt(prompts, it.sealed, it.context) }

    @Test fun hasTenScamAndFiveLegitimateFictionalMessages() {
        assertEquals(10, fixtures.count { it.scam })
        assertEquals(5, fixtures.count { !it.scam })
    }

    @Test fun everyFixtureGetsASensibleVerdictWithTheWebCheck() = runTest {
        for (f in fixtures) {
            val r = Proof.run(f.message, kit(f).deps)
            assertEquals(ProofMode.CHECKED, r.mode, f.id)
            assertTrue(r.verdict in f.expect, "${f.id}: ${r.verdict}")
            if (!f.scam) assertTrue(r.verdict != ProofVerdict.LIKELY_SCAM, f.id)
            if (f.scam) assertTrue(r.verdict != ProofVerdict.LOOKS_LEGIT, f.id)
            val checked = r.claims.filterIsInstance<ClaimOutcome.Checked>()
            assertEquals(f.claims.size, checked.size, f.id)
            for (c in checked) {
                assertTrue(c.finding.why.isNotEmpty(), f.id)
                // javascript: sources are never shown; the rest are numbered 1..n.
                assertEquals(listOf("https://consumer-advice.example/scams", "https://regulator.example/warnings"), c.finding.sources.map { it.uri }, f.id)
                assertEquals(listOf(1, 2), c.finding.why[0].cites, f.id)
                assertTrue(c.finding.searchEntryPointHtml!!.contains("google.com/search"))
            }
        }
    }

    @Test fun onlySealedGateCheckedClaimsReachTheCloudAndTheRawMessageNeverDoes() = runTest {
        for (f in fixtures) {
            val k = kit(f)
            Proof.run(f.message, k.deps)
            assertTrue(k.phone.calls.any { it.promptId == "tactics.v1" && it.text.contains(f.message) }, f.id)
            assertTrue(k.cloud.received.isNotEmpty(), f.id)
            for (call in k.cloud.received) {
                assertFalse(call.sealed.gateReport.bypassed)
                assertEquals(GateCheckId.entries.toList(), call.sealed.gateReport.checksPassed.sorted())
            }
            for (text in outbound(k.cloud)) {
                assertFalse(text.contains(f.message), f.id)
                for (s in f.sensitive) assertFalse(text.contains(s), "${f.id}: $s")
                for (e in f.entities) assertFalse(text.contains(e.first), "${f.id}: ${e.first}")
            }
        }
    }

    @Test fun offlineGivesASensibleVerdictFromOnDeviceRedFlagsAlone() = runTest {
        var strong = 0
        for (f in fixtures) {
            val k = kit(f, online = false)
            val r = Proof.run(f.message, k.deps)
            assertEquals(ProofMode.OFFLINE, r.mode, f.id)
            assertTrue(k.cloud.received.isEmpty())
            assertTrue(r.verdict != ProofVerdict.LOOKS_LEGIT, "never without a web check")
            if (!f.scam) {
                assertEquals(ProofVerdict.UNSURE, r.verdict, f.id)
                assertTrue(r.score < 2, f.id)
            }
            if (f.scam) assertTrue(r.flags.size >= 2, f.id)
            if (f.scam && r.verdict == ProofVerdict.LIKELY_SCAM) strong++
        }
        assertTrue(strong >= 7, "most scams are already 'Likely a scam' from red flags alone ($strong)")
    }

    @Test fun patternRulesAloneNeverCallTheCloud() = runTest {
        for (f in fixtures) {
            val k = kit(f, avail = PhoneAvailability.UNAVAILABLE)
            val r = Proof.run(f.message, k.deps)
            assertEquals(ProofMode.ON_DEVICE_UNAVAILABLE, r.mode, f.id)
            assertTrue(k.cloud.received.isEmpty())
            assertTrue(r.claims.isEmpty())
            if (!f.scam) assertTrue(r.verdict != ProofVerdict.LIKELY_SCAM, f.id)
        }
    }

    @Test fun nothingReachesTheCloudUntilTheUserConfirmsAndOnlyTickedClaimsGo() = runTest {
        val f = fixtures[0]
        val ledger = ReceiptLedger()
        val k = kit(f, auto = false, ledger = ledger)
        val waiting = Proof.run(f.message, k.deps)
        assertEquals(ProofMode.AWAITING_CONFIRM, waiting.mode)
        assertTrue(k.cloud.received.isEmpty(), "FX-06: nothing is sent before the user agrees")
        assertTrue(ledger.receipts.isEmpty())
        assertTrue(waiting.claims.all { it is ClaimOutcome.NotSent })
        val pending = assertNotNull(waiting.pending)
        assertEquals(f.claims.size, pending.claims.size)

        val kept = Proof.continueProof(waiting, k.deps, send = false)
        assertEquals(ProofMode.KEPT_ON_DEVICE, kept.mode)
        assertNull(kept.pending)
        assertTrue(k.cloud.received.isEmpty() && ledger.receipts.isEmpty(), "Keep it on this device sends nothing")
        assertTrue(kept.verdict != ProofVerdict.LOOKS_LEGIT)

        val none = Proof.continueProof(waiting, k.deps, send = true, keep = emptySet())
        assertEquals(ProofMode.KEPT_ON_DEVICE, none.mode)
        assertTrue(k.cloud.received.isEmpty())

        val one = pending.claims[0].claim
        val sent = Proof.continueProof(waiting, k.deps, send = true, keep = setOf(one))
        assertEquals(ProofMode.CHECKED, sent.mode)
        assertEquals(1, k.cloud.received.size)
        assertEquals(pending.claims[0].sealed, k.cloud.received[0].sealed)
        assertEquals(1, ledger.receipts.size)
        assertIs<ClaimOutcome.Checked>(sent.claims[0])
        if (sent.claims.size > 1) assertIs<ClaimOutcome.NotSent>(sent.claims[1])
        // A finished result can't be continued again.
        assertEquals(sent, Proof.continueProof(sent, k.deps, send = true))
    }

    @Test fun restoresPlaceholdersInGeminisAnswerOnTheDevice() = runTest {
        val f = fixtures.first { it.id == "scam-boss-gift-cards" }
        val r = Proof.run(f.message, kit(f).deps)
        val c = r.claims.filterIsInstance<ClaimOutcome.Checked>().first()
        assertTrue(c.claim.contains("Dana Whitfield"))
        assertTrue(c.sealed.value.contains("[[PERSON_1]]"))
        assertTrue(c.finding.doThis[0].restored.text.contains("Dana Whitfield"))
        assertTrue(c.finding.doThis[0].modelText.contains("[[PERSON_1]]"))
    }

    @Test fun writesAReceiptForEveryClaimSentWithTheOutboundHash() = runTest {
        val f = fixtures[0]
        val ledger = ReceiptLedger()
        val r = Proof.run(f.message, kit(f, ledger = ledger).deps)
        val sent = r.claims.filterIsInstance<ClaimOutcome.Checked>()
        assertEquals(sent.size, ledger.receipts.size)
        for (c in sent) assertEquals(c.sealed.gateReport.outboundSha256, ledger.receipts.first { it.id == c.receiptId }.outboundSha256)
        assertIs<ChainVerification.Valid>(ledger.verify())
        for (rc in ledger.receipts) for (s in f.sensitive) assertFalse((rc.outboundText ?: "").contains(s))
    }

    @Test fun aClaimRepeatingTheUsersVaultNameIsSealedBeforeItCanLeave() = runTest {
        val claims = listOf("Maya Chen owes a parcel fee")
        val out = Proof.sealClaims("Dear Maya Chen, pay the fee.", claims, ProofDeps(phoneFor("{}", emptyList()), null, patterns, vault, prompts))
        val s = out!!.claims[0].sealed!!
        assertFalse(Regex("Maya|Chen").containsMatchIn(s.value))
        assertFalse(Regex("Maya|Chen").containsMatchIn(s.renderedLegend()))
    }

    @Test fun detailsFoundAnywhereInTheMessageStaySealedWhenAClaimRepeatsThem() = runTest {
        val out = Proof.sealClaims(
            "Call 312-555-0147 now or your account will be closed.", listOf("The bank wants a call to 312-555-0147"),
            ProofDeps(phoneFor("{}", emptyList()), null, patterns, emptyList(), prompts),
        )
        assertFalse(out!!.claims[0].sealed!!.value.contains("312-555"))
    }

    @Test fun aClaimTheGateBlocksStaysOnTheDeviceAndNothingIsSent() = runTest {
        // Cyrillic "а" inside a Latin name: a mixed-script word the detectors don't read as a name; the gate (G6) blocks it.
        val claim = "Mаya must pay the fee today"
        val f = Fx("x", true, "Hi $claim", "{\"tactics\":[],\"claims\":[${q(claim)}]}", listOf(claim), emptyList(), "VERDICT: UNCLEAR\nWHY: x", emptyList(), listOf(ProofVerdict.UNSURE))
        val k = kit(f)
        val r = Proof.run(f.message, k.deps)
        assertEquals(ProofMode.ALL_KEPT, r.mode)
        assertIs<ClaimOutcome.Kept>(r.claims[0])
        assertTrue(k.cloud.received.isEmpty())
    }

    @Test fun noCloudEngineOrProofSwitchedOffSendsNothing() = runTest {
        val f = fixtures[0]
        assertEquals(ProofMode.NO_CLOUD, Proof.run(f.message, kit(f, noCloud = true).deps).mode)
        val k = kit(f, enabled = false)
        assertEquals(ProofMode.NO_CLOUD, Proof.run(f.message, k.deps).mode)
        assertTrue(k.cloud.received.isEmpty())
    }

    @Test fun aCloudFailureKeepsTheOnDeviceRedFlagsAndSaysWhy() = runTest {
        val f = fixtures[0]
        val r = Proof.run(f.message, kit(f, cloud = MockClaimCheckEngine { _, _ -> throw EngineError(EngineErrorCode.SERVICE_UNAVAILABLE) }).deps)
        assertEquals(ProofMode.CLOUD_FAILED, r.mode)
        assertEquals(EngineErrorCode.SERVICE_UNAVAILABLE, r.cloudError)
        assertTrue(r.flags.isNotEmpty())
        assertEquals(ProofMode.OFFLINE, Proof.run(f.message, kit(f, cloud = MockClaimCheckEngine { _, _ -> throw EngineError(EngineErrorCode.OFFLINE) }).deps).mode)
    }

    @Test fun theCloudContextIsFixedVocabularyOnly() = runTest {
        val f = fixtures[3]
        val k = kit(f)
        Proof.run(f.message, k.deps)
        val ctx = k.cloud.received[0].context
        assertEquals(SenderType.EMPLOYER, ctx.senderType)
        assertFalse(Regex("Dana|Google Play|between us").containsMatchIn(ctx.toString() + ctx.tactics.joinToString { it.promptName } + ctx.senderType.phrase))
    }

    @Test fun flagsShortenedOddLookAlikeAndMismatchedLinks() {
        assertEquals(FlagDetail.LINK_SHORTENED, Proof.linkFindings("Pay at bit.ly/3Fk9xQz", SenderType.UNKNOWN)[0].detail)
        assertEquals(3, Proof.linkFindings("see https://paypal.com-secure.xyz/login", SenderType.UNKNOWN)[0].weight)
        assertEquals(3, Proof.linkFindings("Claim at hmrc-refund-claim.top", SenderType.GOVERNMENT)[0].weight)
        assertTrue(Proof.linkFindings("Open your Lakeview card app at lakeview.secure-login.example", SenderType.UNKNOWN)[0].detail in setOf(FlagDetail.LINK_MISMATCH, FlagDetail.LINK_LOGIN_COPY))
        assertNull(Proof.linkFindings("Track it at swiftpost.co.uk/track in the Swiftpost app", SenderType.DELIVERY)[0].detail)
        assertTrue(Proof.linkFindings("Mr.Smith and St.Louis are not links", SenderType.UNKNOWN).isEmpty())
    }

    @Test fun findsGiftCardsCryptoAndCodeRequestsButNotNeverShareThisCode() {
        fun ids(s: String) = Proof.patternTactics(s).map { it.tactic }
        assertTrue(TacticId.UNUSUAL_PAYMENT in ids("Please buy two Apple gift cards"))
        assertTrue(TacticId.UNUSUAL_PAYMENT in ids("Send BTC to this wallet"))
        assertTrue(TacticId.CREDENTIAL_REQUEST in ids("Please send me the code we texted you"))
        assertFalse(TacticId.CREDENTIAL_REQUEST in ids("Never share this code with anyone"))
        assertTrue(TacticId.SECRECY in ids("Don't tell anyone about this"))
    }

    @Test fun dropsModelTacticsWhoseEvidenceIsNotInTheMessageAndUnknownTacticNames() {
        val raw = "Your parcel is waiting. Pay the fee today."
        val out = Proof.parseTacticsOutput(
            "```json\n{\"tactics\":[{\"tactic\":\"urgency\",\"evidence\":\"Pay the fee today\"},{\"tactic\":\"fear\",\"evidence\":\"you will be arrested\"},{\"tactic\":\"magic\",\"evidence\":\"parcel\"}],\"claims\":[\"A parcel is waiting\"]}\n```",
            raw,
        )!!
        assertEquals(listOf(TacticId.URGENCY), out.flags.map { it.tactic })
        assertEquals(listOf("A parcel is waiting"), out.claims)
        assertNull(Proof.parseTacticsOutput("I can't help with that.", raw))
    }

    @Test fun cleansClaimsOneLineDeduplicatedAtMostThree() {
        assertEquals(
            listOf("The bank froze the account", "Claim two is here", "Claim three is here"),
            Proof.extractClaims(listOf("- The bank froze\nthe account", "the bank froze the account", "x", "Claim two is here", "Claim three is here", "Claim four is here")),
        )
    }

    @Test fun guessesTheClaimedSenderTypeFromFixedKeywordLists() {
        assertEquals(SenderType.DELIVERY, Proof.senderTypeOf("Your parcel delivery failed"))
        assertEquals(SenderType.BANK, Proof.senderTypeOf("Your bank card was used"))
        assertEquals(SenderType.UNKNOWN, Proof.senderTypeOf("Hello there"))
    }

    @Test fun parsesMarkdownBulletsAndInlineLists() {
        val p = Proof.parseClaimCheck("**VERDICT:** LIKELY SCAM\n**WHY:** One. Two.\n**DO:**\n1. Call the bank.\n2. Check the app.\n**DON'T:** Don't click; Don't reply")
        assertEquals(ClaimVerdict.LIKELY_SCAM, p.verdict)
        assertEquals(listOf("One. Two."), p.why.map { it.text })
        assertEquals(listOf("Call the bank.", "Check the app."), p.doThis.map { it.text })
        assertEquals(listOf("Don't click", "Don't reply"), p.dont.map { it.text })
        assertEquals(ClaimVerdict.UNCLEAR, Proof.parseClaimCheck("no format at all").verdict)
        assertEquals(ClaimVerdict.LIKELY_LEGIT, Proof.parseClaimCheck("VERDICT: LIKELY_LEGIT\nWHY: fine").verdict)
    }

    @Test fun mapsGroundingSupportsOntoAnswerLinesAndNumbersSources() {
        val text = "VERDICT: LIKELY_SCAM\nWHY: Banks never ask for codes.\nDO:\n- Call the bank."
        val p = Proof.parseClaimCheck(text)
        val c = Proof.cite(text, p.why + p.doThis, sources, listOf(GroundingSupportRef("Banks never ask for codes.", listOf(2)), GroundingSupportRef("Call the bank.", listOf(0, 1))))
        assertEquals(listOf(1, 2), c.sources.map { it.n })
        assertEquals(listOf(listOf(2), listOf(1)), c.cites)
    }

    @Test fun onlyHttpSourceLinksAreAllowed() {
        assertNull(Proof.safeHttpUrl("javascript:alert(1)"))
        assertNull(Proof.safeHttpUrl("data:text/html,hi"))
        assertEquals("https://example.org/a", Proof.safeHttpUrl("https://example.org/a"))
    }

    @Test fun theCloudPromptCarriesTheSealedClaimAndLegendExactlyAsGateHashed() = runTest {
        val f = fixtures[0]
        val k = kit(f)
        Proof.run(f.message, k.deps)
        val call = k.cloud.received[0]
        val text = Proof.claimCheckPrompt(prompts, call.sealed, call.context)
        assertTrue(text.contains(call.sealed.outbound()))
        assertEquals(call.sealed.gateReport.outboundSha256, sha256Hex(call.sealed.outbound()))
        assertTrue(Regex("Pressure tactics found in the message: [a-z ,]*urgency").containsMatchIn(text))
        assertFalse(text.contains("{{"))
    }

    @Test fun neverSaysLooksLegitimateWithoutAWebCheckOrOverStrongRedFlags() {
        val strong = Proof.patternTactics("Reply with the code within 2 hours or your account will be locked. Buy gift cards.")
        assertTrue(Proof.tacticScore(strong) >= 5)
        assertEquals(ProofVerdict.LIKELY_SCAM, Proof.aggregateVerdict(strong, emptyList()))
        assertEquals(ProofVerdict.UNSURE, Proof.aggregateVerdict(emptyList(), emptyList()))
        assertEquals(ProofVerdict.UNSURE, Proof.aggregateVerdict(strong, listOf(ClaimVerdict.LIKELY_LEGIT)))
        assertEquals(ProofVerdict.LOOKS_LEGIT, Proof.aggregateVerdict(emptyList(), listOf(ClaimVerdict.LIKELY_LEGIT, ClaimVerdict.UNCLEAR)))
        assertEquals(ProofVerdict.UNSURE, Proof.aggregateVerdict(emptyList(), listOf(ClaimVerdict.UNCLEAR)))
        assertEquals(ProofVerdict.LIKELY_SCAM, Proof.aggregateVerdict(emptyList(), listOf(ClaimVerdict.UNCLEAR, ClaimVerdict.LIKELY_SCAM)))
    }

    @Test fun theShareWarningIsBuiltFromFixedPhrasesOnly() = runTest {
        for (f in fixtures) {
            val r = Proof.run(f.message, kit(f).deps)
            val text = Proof.shareWarning(r.verdict, r.flags, r.senderType)
            if (r.verdict == ProofVerdict.LOOKS_LEGIT) {
                assertNull(text)
                continue
            }
            text!!
            assertTrue(text.startsWith("Heads up: I got "))
            for (s in f.sensitive + f.entities.map { it.first }) assertFalse(text.contains(s), "${f.id}: $s")
            for (flag in r.flags) if (flag.evidence != null && flag.evidence.length > 12) assertFalse(text.contains(flag.evidence), f.id)
            assertFalse(Regex("https?:|[0-9]{3}").containsMatchIn(text))
        }
    }
}
