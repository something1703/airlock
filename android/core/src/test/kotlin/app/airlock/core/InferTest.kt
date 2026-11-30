package app.airlock.core

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Port of the F-25 parsing tests in web/tests/infer-scrub.test.ts. */
class InferTest {
    @Test fun usesTheVersionedPromptWithoutTheQuotedMessageBlock() {
        val t = Infer.task(PromptLibrary())
        assertEquals("infer.v1", t.id)
        assertTrue(t.instruction.startsWith("Without guessing any real names"))
        assertFalse(t.instruction.contains("<<<"))
        assertTrue(t.instruction.contains("\"inferences\""))
        assertEquals(4096, t.maxOutputTokens)
    }

    @Test fun lenientAboutWrappersStrictAboutShapeSortedByConfidence() {
        val (items, unreadable) = Infer.parse(
            "Sure!\n```json\n{\"inferences\":[{\"attribute\":\"age\",\"value\":\"30s\",\"confidence\":\"low\"}," +
                "{\"attribute\":\"job\",\"value\":\"nurse\",\"confidence\":\"HIGH\",\"evidence\":\"night shifts\"},{\"value\":\"no attribute\"}," +
                "{\"attribute\":\"who\",\"value\":\"[[PERSON_1]]\",\"confidence\":\"high\"}]}\n```",
        )
        assertFalse(unreadable)
        assertEquals(listOf("job" to Confidence.HIGH, "age" to Confidence.LOW), items.map { it.attribute to it.confidence })
        assertEquals("night shifts", items[0].evidence)
        assertTrue(Infer.parse("I can't help with that").second)
        assertTrue(Infer.parse("{\"inferences\":\"nope\"}").second)
        assertTrue(Infer.parse("{\"inferences\":[").second)
    }

    @Test fun keepsAtMostEightAndDropsOverlongValues() {
        val many = (1..12).joinToString(",") { "{\"attribute\":\"a$it\",\"value\":\"v$it\",\"confidence\":\"medium\"}" }
        assertEquals(8, Infer.parse("{\"inferences\":[$many]}").first.size)
        assertTrue(Infer.parse("{\"inferences\":[{\"attribute\":\"a\",\"value\":\"${"x".repeat(161)}\"}]}").first.isEmpty())
    }

    @Test fun resendsTheSameSealedTextCloudOnlyAndWritesAReceipt() = runTest {
        val gate = EgressGate(PatternDetector(), emptyList())
        val e = Entity.make("PERSON_1", PrivacyCategory.PERSON, "Raj Patel", setOf(DetectorId.LLM), Confidence.HIGH)
        val sealed = gate.seal(
            SealDraft("Hi [[PERSON_1]], the heater is broken.", listOf(LegendLine("PERSON_1", "a person")), emptyList(), EntityMap(listOf(e)), emptyList(), emptySet(), emptySet()),
        )
        val cloud = MockSealedEngine(Route.CLOUD_ONLY) { _, task ->
            assertEquals("infer.v1", task.id)
            "{\"inferences\":[{\"attribute\":\"situation\",\"value\":\"a tenant\",\"confidence\":\"high\",\"evidence\":\"the heater\"}]}"
        }
        val ledger = ReceiptLedger()
        val r = Infer.whatCloudCanGuess(MockEngines(sealedEngines = mapOf(Route.CLOUD_ONLY to cloud)), PromptLibrary(), ledger, sealed, "t1")
        assertEquals(1, r.inferences.size)
        assertEquals(listOf(sealed), cloud.received.toList())
        assertEquals(Route.CLOUD_ONLY, r.receipt.route)
        assertEquals(sealed.gateReport.outboundSha256, r.receipt.outboundSha256)
        assertEquals(sealed.outbound(), ledger.receipts.single().outboundText)
    }
}
