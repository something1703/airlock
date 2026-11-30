package app.airlock.core

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `spec/fixtures/redteam.json`: the red-team inputs (docs/12-REVIEW.md) with the reference engine's exact output.
 * Same harness as web/tests/redteamHarness.ts: the real pipeline and gate over mock models, default settings
 * (web AppConfig defaults), today = 2026-11-20, `gen.v1` answers `{"rewrite":"a general thing"}`, the attacker finds nothing.
 */
class RedTeamFixturesTest {
    private val patterns = PatternDetector()
    private val prompts = PromptLibrary()

    private fun kind(r: ReviewReason): String = when (r) {
        is ReviewReason.PhoneUnavailable -> "phoneUnavailable"
        is ReviewReason.LlmFailed -> "llmFailed"
        is ReviewReason.Refused -> "refused"
        is ReviewReason.ModelUnclear -> "modelUnclear"
        ReviewReason.LowConfidence -> "lowConfidence"
        ReviewReason.Ambiguous -> "ambiguous"
        ReviewReason.SecretsFound -> "secretsFound"
        is ReviewReason.Risks -> "risks"
        ReviewReason.RedTeamUnavailable -> "redTeamUnavailable"
    }

    @Test fun matchesTheReferenceEngine() = runTest {
        val cases = Fixtures.element("redteam.json")["cases"].list
        assertTrue(cases.size >= 47)
        val failures = ArrayList<String>()
        for (c in cases) {
            val name = c["name"].str
            val vault = c["vault"].list.map(::fixtureVault)
            val items = c["modelItems"]
            val detect = JsonObject(mapOf("items" to if (items.isNull) kotlinx.serialization.json.JsonArray(emptyList()) else items)).toString()
            val phone = MockPhoneEngine(if (items.isNull) PhoneAvailability.UNAVAILABLE else PhoneAvailability.AVAILABLE) { id, _ ->
                when (id) {
                    "gen.v1" -> "{\"rewrite\":\"a general thing\"}"
                    "attack.v1" -> "{\"guesses\":[]}"
                    else -> detect
                }
            }
            val dial = DialPreset.entries.first { it.name.lowercase() == c["dial"].str }
            val settings = SealSettings(dial = dial, chunkTokens = 3000, today = Instant.parse("2026-11-20T00:00:00Z"))
            val res = SealPipeline(phone, patterns, vault, prompts, settings).run(c["text"].str)
            val passes = try {
                EgressGate(patterns, vault).seal(res.draft)
                true
            } catch (_: GateBlocked) {
                false
            }
            fun check(what: String, expected: Any?, actual: Any?) {
                if (expected != actual) failures.add("$name — $what\n  expected: $expected\n  actual:   $actual")
            }
            check("text", c["expectedText"].str, res.draft.text)
            check("legend", c["expectedLegend"].list.map { it.strings }, res.draft.legend.map { listOf(it.placeholder, it.description) })
            check("reasons", c["expectedReasons"].strings, res.reasons.map(::kind))
            check("gate", c["gatePasses"].bool, passes)
        }
        assertEquals(emptyList(), failures, failures.joinToString("\n"))
    }
}
