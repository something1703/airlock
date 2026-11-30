package app.airlock.android.session

import app.airlock.android.AppConfig
import app.airlock.android.engines.DemoEngines
import app.airlock.android.engines.EngineMode
import app.airlock.android.engines.GroundedPiece
import app.airlock.android.engines.HybridClaimCheckEngine
import app.airlock.android.engines.ModelCaller
import app.airlock.android.engines.Piece
import app.airlock.android.engines.ProofSamples
import app.airlock.core.AnswerQuality
import app.airlock.core.ChainVerification
import app.airlock.core.ClaimCheckEngine
import app.airlock.core.ClaimContext
import app.airlock.core.ClaimOutcome
import app.airlock.core.EgressGate
import app.airlock.core.EngineError
import app.airlock.core.EngineErrorCode
import app.airlock.core.EngineProvider
import app.airlock.core.EntityMap
import app.airlock.core.GroundingSource
import app.airlock.core.MockClaimCheckEngine
import app.airlock.core.PatternDetector
import app.airlock.core.PhoneAvailability
import app.airlock.core.PhoneOptions
import app.airlock.core.PromptLibrary
import app.airlock.core.ProofMode
import app.airlock.core.ProofStage
import app.airlock.core.ProofVerdict
import app.airlock.core.Route
import app.airlock.core.SealDraft
import app.airlock.core.SealedEngine
import app.airlock.core.SenderType
import app.airlock.core.TacticId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Proof in the session (FX-06): nothing reaches the claim check until the user confirms; demo engines cover the flow. */
class ProofSessionTest {
    private class Rig(val services: Services, val cloud: MockClaimCheckEngine)

    private fun rig(online: Boolean = true, config: AppConfig = AppConfig()): Rig {
        val demo = DemoEngines.provider(pace = false)
        val cloud = MockClaimCheckEngine { sealed, ctx -> ProofSamples.demoClaimCheck(sealed.value, ctx) }
        val engines = object : EngineProvider {
            override val phone = demo.phone
            override fun sealed(route: Route, quality: AnswerQuality): SealedEngine = demo.sealed(route, quality)
            override val claimCheck: ClaimCheckEngine = cloud
        }
        val base = Harness.services(engines, config = config)
        val svc = Services(base.config, base.prompts, base.patterns, base.engines, base.stores, base.prefs, base.mode, base.demoReason, base.availability, online = { online })
        return Rig(svc, cloud)
    }

    private val bank = ProofSamples.ALL[0]

    @Test fun theCheckStopsBeforeTheCloudAndCheckOnTheWebSendsOnlyTickedSealedClaims() = runTest {
        val r = rig()
        val s = Harness.session(r.services, backgroundScope)
        s.startProof(bank.message)
        val p = assertNotNull(s.current.proof)
        assertEquals(Screen.PROOF, s.current.screen)
        assertEquals(ProofStage.DONE, p.stage)
        val waiting = assertNotNull(p.result)
        assertEquals(ProofMode.AWAITING_CONFIRM, waiting.mode)
        assertTrue(r.cloud.received.isEmpty(), "nothing reaches the cloud before the user agrees")
        assertTrue(s.ledger.receipts.isEmpty())
        assertTrue(waiting.flags.isNotEmpty())

        val first = waiting.pending!!.claims[0]
        s.confirmProof(true, setOf(first.claim))
        val done = s.current.proof!!.result!!
        assertEquals(ProofMode.CHECKED, done.mode)
        assertEquals(ProofVerdict.LIKELY_SCAM, done.verdict)
        assertEquals(listOf(first.sealed), r.cloud.received.map { it.sealed })
        assertIs<ClaimOutcome.Checked>(done.claims[0])
        assertIs<ClaimOutcome.NotSent>(done.claims[1])
        assertEquals(1, s.ledger.receipts.size)
        assertEquals(s.ledger.receipts, s.current.receipts)
        val sent = s.ledger.receipts.single().outboundText!!
        for (raw in listOf("Lakeview", "740", "6-digit")) assertFalse(sent.contains(raw), raw)
        assertIs<ChainVerification.Valid>(s.verifyChain())
        assertTrue(s.proofShareText()!!.startsWith("Heads up: I got a message that looks like a scam."))
    }

    @Test fun keepItOnThisDeviceSendsNothing() = runTest {
        val r = rig()
        val s = Harness.session(r.services, backgroundScope)
        s.startProof(bank.message)
        s.confirmProof(false)
        val done = s.current.proof!!.result!!
        assertEquals(ProofMode.KEPT_ON_DEVICE, done.mode)
        assertTrue(r.cloud.received.isEmpty())
        assertTrue(s.ledger.receipts.isEmpty())
        assertTrue(done.verdict != ProofVerdict.LOOKS_LEGIT)
        // A second press does nothing: the result is no longer waiting.
        s.confirmProof(true)
        assertTrue(r.cloud.received.isEmpty())
    }

    @Test fun offlineOrSwitchedOffNeverOffersTheWebCheck() = runTest {
        val off = rig(online = false)
        val s = Harness.session(off.services, backgroundScope)
        s.startProof(bank.message)
        assertEquals(ProofMode.OFFLINE, s.current.proof!!.result!!.mode)
        s.confirmProof(true)
        assertTrue(off.cloud.received.isEmpty())

        val disabled = rig(config = AppConfig(mapOf("feature_proof" to "false")))
        val s2 = Harness.session(disabled.services, backgroundScope)
        s2.startProof(bank.message)
        assertEquals(ProofMode.NO_CLOUD, s2.current.proof!!.result!!.mode)
        assertTrue(disabled.cloud.received.isEmpty())
    }

    @Test fun proofIsNeverSavedAndResetDiscardsIt() = runTest {
        val r = rig()
        val s = Harness.session(r.services, backgroundScope)
        s.startProof(bank.message)
        s.confirmProof(true)
        assertTrue(r.services.stores.captures().isEmpty(), "the checked message is not kept as a capture")
        assertTrue(r.services.stores.threads().isEmpty())
        s.resetProof()
        assertNull(s.current.proof)
        val again = Harness.session(r.services, backgroundScope)
        assertNull(again.current.proof)
    }

    @Test fun theDemoEnginesCoverEverySampleEndToEnd() = runTest {
        val s = Harness.session(Harness.services(), backgroundScope)
        val verdicts = ProofSamples.ALL.map { sample ->
            s.startProof(sample.message)
            assertEquals(ProofMode.AWAITING_CONFIRM, s.current.proof!!.result!!.mode)
            s.confirmProof(true)
            val r = s.current.proof!!.result!!
            assertEquals(ProofMode.CHECKED, r.mode)
            r.verdict
        }
        assertEquals(listOf(ProofVerdict.LIKELY_SCAM, ProofVerdict.LIKELY_SCAM, ProofVerdict.LOOKS_LEGIT), verdicts)
    }

    // MARK: The claim-check engine over the SDK seam

    private class GroundedCaller(val answer: (model: String) -> GroundedPiece) : ModelCaller {
        val calls = ArrayList<Pair<String, String>>()
        override suspend fun status() = PhoneAvailability.UNAVAILABLE
        override suspend fun onDevice(text: String, options: PhoneOptions): Piece = error("the claim check never runs on device")
        override suspend fun once(mode: EngineMode, model: String, text: String, system: String?, maxOutputTokens: Int?): Piece = error("not grounded")
        override fun stream(mode: EngineMode, model: String, text: String, system: String?, maxOutputTokens: Int?): Flow<Piece> = emptyFlow()
        override suspend fun grounded(model: String, text: String, maxOutputTokens: Int?): GroundedPiece {
            calls.add(model to text)
            return answer(model)
        }
    }

    private val sealedClaim = EgressGate(PatternDetector(), emptyList()).seal(SealDraft("A bank has frozen the account", emptyList(), emptyList(), EntityMap(), emptyList(), emptySet(), emptySet()))
    private val ctx = ClaimContext(listOf(TacticId.FEAR), SenderType.BANK)

    @Test fun theClaimCheckSendsOnlyTheRenderedSealedPromptAndFallsBackOnceOnABusyModel() = runTest {
        val config = AppConfig()
        val caller = GroundedCaller { model ->
            if (model == config.modelCloudProof && model != config.modelCloudFallback) throw IOException("503")
            GroundedPiece("VERDICT: UNCLEAR", false, listOf(GroundingSource(0, "t", "https://example.org/")), emptyList(), " ", listOf("q"))
        }
        val g = HybridClaimCheckEngine(caller, config, PromptLibrary(), { true }, retryDelayMs = 0).check(sealedClaim, ctx)
        assertEquals(config.modelCloudFallback, g.modelVersion)
        assertNull(g.searchEntryPointHtml, "a blank snippet is no snippet")
        assertEquals(1, g.sources.size)
        // Two tries on the proof model (one retry), then the fallback.
        assertEquals(listOf(config.modelCloudProof, config.modelCloudProof, config.modelCloudFallback), caller.calls.map { it.first })
        for ((_, text) in caller.calls) {
            assertTrue(text.contains(sealedClaim.outbound()))
            assertTrue(text.contains("Claimed sender type: a bank or payment service"))
        }
    }

    @Test fun anAnswerThatDidNotComeFromTheCloudIsRejectedAndErrorsCarryNoContent() = runTest {
        val onDevice = HybridClaimCheckEngine(GroundedCaller { GroundedPiece("x", true) }, AppConfig(), PromptLibrary(), { true }, retryDelayMs = 0)
        assertEquals(EngineErrorCode.OTHER, assertFailsWith<EngineError> { onDevice.check(sealedClaim, ctx) }.code)
        val offline = HybridClaimCheckEngine(GroundedCaller { throw IOException("secret text") }, AppConfig(), PromptLibrary(), { false }, retryDelayMs = 0)
        val e = assertFailsWith<EngineError> { offline.check(sealedClaim, ctx) }
        assertEquals(EngineErrorCode.OFFLINE, e.code)
        assertFalse(e.message!!.contains("secret"))
    }
}
