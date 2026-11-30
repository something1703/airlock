package app.airlock.android.session

import app.airlock.android.engines.DemoEngines
import app.airlock.android.session.Harness.RAW
import app.airlock.android.session.Harness.SAMPLE
import app.airlock.core.AnswerPreference
import app.airlock.core.AnswerQuality
import app.airlock.core.ChainVerification
import app.airlock.core.Confidence
import app.airlock.core.DialPreset
import app.airlock.core.EngineError
import app.airlock.core.EngineErrorCode
import app.airlock.core.EngineProvider
import app.airlock.core.MockPhoneEngine
import app.airlock.core.MockSealedEngine
import app.airlock.core.PhoneAvailability
import app.airlock.core.Route
import app.airlock.core.SealedEngine
import app.airlock.core.TaskKind
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Port of web/tests/infer-scrub.test.ts (session parts), plus the Android-only rules. */
class InferScrubTest {
    @Test fun guessesResendExactlyTheSealedTextThatAlreadyLeftAndWriteAReceipt() = runTest {
        val s = Harness.session(Harness.services(), backgroundScope)
        s.startReview(SAMPLE, TaskKind.Help)
        assertTrue(s.send())
        val id = s.current.currentThreadId!!
        val first = s.ledger.receipts.last()
        assertTrue(s.canInferGuesses(s.current.threads.single()))
        val r = assertNotNull(s.inferGuesses(id))
        assertTrue(r.inferences.isNotEmpty())
        assertEquals(Confidence.HIGH, r.inferences[0].confidence)
        val second = s.ledger.receipts.last()
        assertEquals(first.seq + 1, second.seq)
        assertEquals(first.outboundSha256, second.outboundSha256, "identical outbound text: nothing new left")
        assertEquals(Route.CLOUD_ONLY, second.route)
        for (raw in RAW) assertFalse(second.outboundText!!.contains(raw), raw)
        assertIs<ChainVerification.Valid>(s.verifyChain())
        val state = assertIs<GuessState.Done>(s.current.guesses[id])
        assertEquals(second.id, state.receiptId)
        assertEquals(s.ledger.receipts, s.current.receipts)
    }

    @Test fun guessesAreNotOfferedForTextThatNeverLeftThePhone() = runTest {
        // "This phone only": the sealed turn is answered on the device, so there is no receipt and nothing to re-send.
        val svc = Harness.services(prefs = Prefs(DialPreset.BALANCED, AnswerPreference.PHONE_ONLY, onboarded = true))
        val s = Harness.session(svc, backgroundScope)
        s.startReview(SAMPLE, TaskKind.Help)
        assertTrue(s.send())
        val t = s.current.threads.single()
        assertNull((t.turns.last() as Turn.Assistant).outcome?.receipt)
        assertFalse(s.canInferGuesses(t))
        assertNull(s.inferGuesses(t.id))
        assertTrue(s.ledger.receipts.isEmpty())
    }

    @Test fun aFailedGuessIsReportedAsACodeAndCanBeTriedAgain() = runTest {
        var fail = true
        val demo = DemoEngines.provider(pace = false)
        val engines = object : EngineProvider {
            override val phone = demo.phone
            override fun sealed(route: Route, quality: AnswerQuality): SealedEngine =
                if (route != Route.CLOUD_ONLY) demo.sealed(route, quality)
                else MockSealedEngine(route, "gemini-demo") { _, _ -> if (fail) throw EngineError(EngineErrorCode.SERVICE_UNAVAILABLE) else DemoEngines.INFERENCES }
        }
        val s = Harness.session(Harness.services(engines), backgroundScope)
        s.startReview(SAMPLE, TaskKind.Help)
        assertTrue(s.send())
        val id = s.current.currentThreadId!!
        val before = s.ledger.receipts.size
        assertNull(s.inferGuesses(id))
        assertEquals(GuessState.Failed(EngineErrorCode.SERVICE_UNAVAILABLE), s.current.guesses[id])
        assertEquals(before, s.ledger.receipts.size, "no receipt for a request that failed")
        fail = false
        assertNotNull(s.inferGuesses(id))
        assertIs<GuessState.Done>(s.current.guesses[id])
        assertEquals(before + 1, s.ledger.receipts.size)
    }

    @Test fun scrubCopiesOnlyGateSealedTextSendsNothingAndRestoresAPastedAnswerAlsoAfterReload() = runTest {
        val svc = Harness.services()
        val s = Harness.session(svc, backgroundScope)
        s.startReview(SAMPLE, TaskKind.Reply("firm"))
        val copied = assertNotNull(s.scrubAndCopy())
        for (raw in RAW) assertFalse(copied.contains(raw), raw)
        assertTrue(copied.contains("[[PERSON_1]]"))
        assertTrue(copied.contains("\n[[PERSON_1]] — "), "the legend is copied with the text")
        assertTrue(s.ledger.receipts.isEmpty(), "Airlock sent nothing, so there is no receipt")
        val t = s.current.threads.first()
        assertTrue(t.scrub)
        assertEquals(Screen.THREAD, s.current.screen)
        assertFalse(s.canInferGuesses(t))

        s.restorePasted(t.id, "Dear [[PERSON_1]], please fix the heater at [[LOC_1]]. Regards, [[PERSON_ME]]")
        val answer = s.current.threads.first().turns.last() as Turn.Assistant
        assertTrue(answer.text.contains("14 Elm St") && answer.text.contains("Raj"))
        assertNull(answer.outcome)

        val again = Harness.session(svc, backgroundScope)
        val t2 = again.current.threads.first { it.id == t.id }
        assertTrue(t2.scrub)
        val a2 = t2.turns.last() as Turn.Assistant
        assertTrue(a2.pasted!!.contains("[[LOC_1]]"))
        assertTrue(a2.text.contains("14 Elm St"))
        assertTrue(again.ledger.receipts.isEmpty())
    }

    @Test fun scrubRespectsAnExplicitRevealExactlyLikeSending() = runTest {
        val s = Harness.session(Harness.services(), backgroundScope)
        s.startReview(SAMPLE, TaskKind.Help)
        val raj = s.current.review!!.result!!.draft.entities.sorted().first { it.canonical == "Raj Patel" }
        s.toggleEntity(raj.id)
        assertTrue(s.scrubAndCopy()!!.contains("Raj"))
    }

    @Test fun inRulesOnlyModeCopyWaitsForTheSameTickAsSending() = runTest {
        val phone = MockPhoneEngine.answering("{}", PhoneAvailability.UNAVAILABLE)
        val demo = DemoEngines.provider(pace = false)
        val engines = object : EngineProvider {
            override val phone = phone
            override fun sealed(route: Route, quality: AnswerQuality): SealedEngine = demo.sealed(route, quality)
        }
        val s = Harness.session(Harness.services(engines, availability = PhoneAvailability.UNAVAILABLE), backgroundScope)
        s.startReview(SAMPLE, TaskKind.Help)
        assertTrue(s.current.review!!.rulesOnly)
        assertNull(s.scrubAndCopy(), "not before the user confirms they read it")
        assertTrue(s.current.threads.isEmpty())
        s.acknowledgeRulesOnly(true)
        assertNotNull(s.scrubAndCopy())
    }

    @Test fun copyIsNotOfferedForAFollowUpOrWhileTheCheckIsRunning() = runTest {
        val s = Harness.session(Harness.services(), backgroundScope)
        s.startReview(SAMPLE, TaskKind.Help)
        assertTrue(s.send())
        val id = s.current.currentThreadId!!
        s.startReview("And what about Raj?", TaskKind.Help, id)
        assertNull(s.scrubAndCopy())
        assertEquals(1, s.current.threads.size)
    }
}
