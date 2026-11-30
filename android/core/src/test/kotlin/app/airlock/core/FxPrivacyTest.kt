package app.airlock.core

import kotlinx.coroutines.test.runTest
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** FX-03/04/05/07/09 behaviours ported from web/tests (indic.test.ts, redteam.test.ts) plus the JS-semantics helpers they rely on. */
class FxPrivacyTest {
    private val patterns = PatternDetector()
    private val prompts = PromptLibrary()

    private suspend fun seal(raw: String, items: String = "[]", vault: List<VaultEntry> = emptyList(), existing: EntityMap = EntityMap()): SealResult {
        val phone = MockPhoneEngine { id, _ -> if (id == "gen.v1") "{\"rewrite\":\"a general thing\"}" else if (id == "attack.v1") "{\"guesses\":[]}" else "{\"items\":$items}" }
        return SealPipeline(phone, patterns, vault, prompts, SealSettings(chunkTokens = 3000, today = Instant.parse("2026-11-20T00:00:00Z"))).run(raw, existing)
    }

    private fun outbound(r: SealResult, vault: List<VaultEntry> = emptyList()): String {
        val s = EgressGate(patterns, vault).seal(r.draft)
        return if (s.legend.isEmpty()) s.value else s.value + "\n\n" + s.legend.joinToString("\n") { it.rendered() }
    }

    @Test fun indicNamesMatchOnWholeWordsAndLatinAccentsStillFold() {
        assertEquals(1, FoldedSearch.ranges("शर्मा", "शर्मा जी").size)
        assertEquals(1, FoldedSearch.ranges("বিজয়া", "বিজয়া বলল").size)
        assertEquals(1, FoldedSearch.ranges("கவிதா", "கவிதா வந்தாள்").size)
        assertEquals(0, FoldedSearch.ranges("राम", "रोम और रीमा और रम").size)
        assertEquals(1, FoldedSearch.ranges("Jose Garcia", "José García came").size)
    }

    @Test fun onlyInheritedMarksAreStripped() {
        assertEquals("e", FoldedSearch.fold("é"))
        assertEquals("शर्मा", FoldedSearch.fold("शर्मा"))
        // Arabic fatha (Inherited) goes; the Devanagari virama (script Devanagari) stays.
        assertEquals("ب", FoldedSearch.fold("بَ"))
        assertTrue(Js.isInherited(0x0301) && !Js.isInherited(0x094d))
    }

    @Test fun defaultIgnorablesAreRemoved() {
        for (cp in listOf(0x00ad, 0x034f, 0x061c, 0x115f, 0x180f, 0x2065, 0x3164, 0xfe0f, 0xffa0, 0xfff0, 0x1bca0, 0x1d173, 0xe0001, 0xe0020, 0xe01ef, 0xe0fff)) {
            assertEquals("Priya", Normaliser.normalise("Pri" + String(Character.toChars(cp)) + "ya").text, Integer.toHexString(cp))
        }
        assertFalse(Js.isDefaultIgnorable(0x200a) || Js.isDefaultIgnorable(0xfff9) || Js.isDefaultIgnorable(0xe1000))
    }

    @Test fun digitsOfAnyScriptAreRead() {
        assertEquals("9876543210", PatternDetector.asciiDigits("९८७६५४३२१०"))
        assertEquals("a0123456789b", PatternDetector.asciiDigits("a٠١٢٣٤٥٦٧٨٩b"))
        assertEquals("x 𝟗 y", PatternDetector.asciiDigits("x 𝟗 y")) // outside the BMP: left alone, as in patterns.ts
        val hit = patterns.detect("मेरा नंबर ९८७६५४३२१० है").single()
        assertEquals("९८७६५४३२१०", hit.text)
        assertEquals("phone", hit.subtype)
    }

    @Test fun everyNewRuleCompiles() {
        // The translator rejects a case-insensitive source with a non-ASCII cased letter; none of the bundled rules has one.
        for (pack in PatternPacks.BUNDLED) for (rule in pack.rules) Js.pattern(rule.regex, rule.caseInsensitive)
        assertTrue(PatternPacks.ROLE_WORDS.containsAll(listOf("landlord", "doctor", "the", "user's")) || PatternPacks.ROLE_WORDS.contains("landlord"))
    }

    @Test fun typeLabelsByContainment() {
        assertEquals(PrivacyCategory.PERSON, LLMDetector.categoryOf("FULL_NAME"))
        assertEquals(PrivacyCategory.PERSON, LLMDetector.categoryOf("PERSON NAME"))
        assertEquals(PrivacyCategory.DATE, LLMDetector.categoryOf("DATE_OF_BIRTH"))
        assertEquals(PrivacyCategory.ID, LLMDetector.categoryOf("ACCOUNT_NUMBER"))
        assertEquals(PrivacyCategory.ORG, LLMDetector.categoryOf("EMPLOYER"))
        assertNull(LLMDetector.categoryOf("THING"))
        assertNull(LLMDetector.categoryOf("___"))
        assertTrue(LLMDetector.isDuration("14 days") && LLMDetector.isDuration(" about two weeks ") && LLMDetector.isDuration("couple of months"))
        assertFalse(LLMDetector.isDuration("14 March") || LLMDetector.isDuration("days"))
    }

    @Test fun imperfectModelSpansAreFound() {
        assertEquals(listOf(TextSpan(0, 12)), LLMDetector.occurrences("Mr. Rajesh Kumar", "Rajesh Kumar hit me."))
        assertEquals(listOf(TextSpan(6, 18)), LLMDetector.occurrences("Rajesh Kumar", "I met Rajesh\nKumar yesterday."))
        assertEquals(listOf(TextSpan(6, 17)), LLMDetector.occurrences("Jose Garcia", "I met José García yesterday."))
        assertEquals(listOf(TextSpan(0, 7)), LLMDetector.occurrences("O’Brien", "O'Brien called."))
    }

    @Test fun nameParts() {
        fun parts(vararg forms: String, cat: PrivacyCategory = PrivacyCategory.PERSON, vault: Boolean = false) =
            Terms.nameParts(forms.toList(), cat, vault).map { it.text + if (it.caseSensitive) "!" else "" }
        assertEquals(
            listOf(
                "Kumar", "Kumaranna", "Kumarben", "Kumarbhai", "Kumardidi", "Kumargaru", "Kumarji", "Kumars", "Kumarsaab", "Kumarsahab", "Kumarsahib",
                "Rajesh", "RajeshKumar", "Rajeshanna", "Rajeshben", "Rajeshbhai", "Rajeshdidi", "Rajeshgaru", "Rajeshji", "Rajeshs", "Rajeshsaab", "Rajeshsahab", "Rajeshsahib",
            ),
            parts("Mr. Rajesh Kumar"),
        )
        assertEquals(listOf("Li!", "Wei"), parts("Li Wei"))
        assertEquals(listOf("mylandlord"), parts("my landlord")) // no word of it, only the run-together form, as in terms.ts
        assertEquals(listOf("landlord", "landlordanna"), parts("my landlord", vault = true).filter { it.startsWith("landlord") }.take(2))
        assertEquals(listOf("Rose!", "Will!", "WillRose"), parts("Will Rose", vault = true))
        assertContains(parts("Zoë Müller", vault = true), "Mueller")
        assertEquals(listOf("Mercy"), parts("Mercy General Hospital", cat = PrivacyCategory.ORG).map { it.removeSuffix("!") })
        assertEquals(emptyList(), parts("14 days", cat = PrivacyCategory.DATE))
    }

    @Test fun aSealedValueInAnotherSpellingIsFound() {
        assertEquals(listOf(TextSpan(13, 32)), Mentions.respelledRanges("4111 1111 1111 1111", "Typed again: 4111.1111.1111.1111"))
        assertEquals(listOf(TextSpan(1, 33)), Mentions.respelledRanges("bob.smith@example.com", "(bob dot smith at example dot com)"))
        assertEquals(emptyList(), Mentions.respelledRanges("hunter2", "HUNTER2"))
        assertEquals(emptyList(), Mentions.respelledRanges("12345678", "x12345678"))
    }

    @Test fun lettersOutsideTheBmpKeepOffsetsAndTerminate() {
        // Deliberately not the reference behaviour (PORTING-NOTES "Known, accepted differences"): mentions.ts loses the
        // offset after a letter outside the BMP, and foldedSearch.ts never returns for the second search below.
        assertEquals(listOf(TextSpan(7, 29)), Mentions.respelledRanges("GB82 WEST 1234 5698 7654 32", "𠮷田 is gb82west12345698765432"))
        assertEquals(emptyList(), FoldedSearch.ranges("𠮷田", "𠮷田さん"))
        assertEquals(listOf(TextSpan(0, 3)), FoldedSearch.ranges("𠮷田", "𠮷田 さん"))
    }

    @Test fun followUpTurnKnowsALowerCaseFirstName() = runTest {
        val first = seal("Rajesh Kumar hit me in Jodhpur.", "[{\"text\":\"Rajesh Kumar\",\"type\":\"PERSON\",\"confidence\":\"high\"}]")
        val r = seal("what do i tell rajesh now?", existing = first.draft.entities)
        assertFalse(outbound(r).contains("rajesh"))
        assertEquals("what do i tell [[PERSON_1]] now?", r.draft.text)
    }

    @Test fun vaultRoleHintWithAPlaceStaysOutOfTheLegend() = runTest {
        val vault = listOf(VaultEntry("d", "Dr Shah", emptyList(), PrivacyCategory.PERSON, "my cardiologist at AIIMS Jodhpur", false))
        val out = outbound(seal("Dr Shah called me.", vault = vault), vault)
        assertFalse(out.contains("AIIMS") || out.contains("Jodhpur"))
    }

    @Test fun bareTokensAreNotRestoredButTheGateStillSeesThem() = runTest {
        val r = seal("Raj Patel (raj.patel@example.com) is my landlord.", "[{\"text\":\"Raj Patel\",\"type\":\"PERSON\",\"confidence\":\"high\"}]")
        val shown = Restorer.restore("set CONTACT_1=x; file PERSON_1.txt", RestoreContext(r.draft.entities, "Maya", false)).text
        assertFalse(shown.contains("raj.patel@example.com"))
        assertEquals(1, PlaceholderParser(setOf("PERSON_1")).tokens("file PERSON_1.txt").size)
        assertEquals(0, PlaceholderParser(setOf("PERSON_1"), bare = false).tokens("file PERSON_1.txt").size)
    }

    @Test fun aFakePlaceholderDoesNotHideADetectedName() = runTest {
        val r = seal("Rajesh Kumar hit me. See [[KUMAR_1]] and [[RAJESH_2]].", "[{\"text\":\"Rajesh Kumar\",\"type\":\"PERSON\",\"confidence\":\"high\"}]")
        val out = try {
            outbound(r)
        } catch (_: GateBlocked) {
            ""
        }
        assertFalse(out.contains("KUMAR_1") || out.contains("RAJESH_2"))
    }
}
