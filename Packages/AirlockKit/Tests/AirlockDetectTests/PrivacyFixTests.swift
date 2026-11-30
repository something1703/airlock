import AirlockCore
import AirlockEngineMocks
import AirlockPrompts
import Foundation
import Testing

@testable import AirlockDetect

/// Unit tests for the FX-03 / FX-04 / FX-05 / FX-07 / FX-09 ports (`docs/13-FIX-PLAN.md`). The end-to-end
/// contract is `spec/fixtures/redteam.json` (`RedTeamFixtureTests`); these pin the pieces.
@Suite struct IndicAndDigitTests {
    /// Port of `web/tests/indic.test.ts`.
    @Test func indicNamesMatchOnWholeWordsAndLatinAccentsStillFold() {
        #expect(FoldedSearch.ranges(of: "शर्मा", in: "शर्मा जी").count == 1)
        #expect(FoldedSearch.ranges(of: "বিজয়া", in: "বিজয়া বলল").count == 1)
        #expect(FoldedSearch.ranges(of: "கவிதா", in: "கவிதா வந்தாள்").count == 1)
        #expect(FoldedSearch.ranges(of: "राम", in: "रोम और रीमा और रम").isEmpty)
        #expect(FoldedSearch.ranges(of: "Jose Garcia", in: "José García came").count == 1)
    }

    @Test func foldKeepsScriptMarksAndDropsAccents() {
        #expect(FoldedSearch.fold("José GARCÍA") == "jose garcia")
        #expect(FoldedSearch.fold("राम") == "राम")
        #expect(FoldedSearch.fold("रोम") != FoldedSearch.fold("रम"))
        #expect(FoldedSearch.fold("Ｆｕｌｌ") == "full", "width folds")
        #expect(FoldedSearch.fold("مُحَمَّد") == "محمد", "Arabic harakat are accents")
        #expect(FoldedSearch.fold("Will", keepCase: true) == "Will")
    }

    @Test func spansAreUTF16OffsetsIntoTheOriginal() {
        let text = "😀 José came, then JOSÉ left"
        let spans = FoldedSearch.ranges(of: "jose", in: text)
        #expect(spans.map { text.substring(utf16: $0) } == ["José", "JOSÉ"])
        // A decomposed accent after the last letter is a word character, so (as in the reference engine) the
        // raw text does not match; the normaliser composes it (NFKC) before any search runs.
        let decomposed = "Jose\u{301} said"
        #expect(FoldedSearch.ranges(of: "José", in: decomposed).isEmpty)
        #expect(FoldedSearch.ranges(of: "José", in: Normaliser.normalise(decomposed).text) == [TextSpan(start: 0, end: 4)])
    }

    @Test func digitsOfAnyScriptAreReadAsASCII() throws {
        #expect(PatternDetector.asciiDigits("९८७६५४३२१०") == "9876543210")
        #expect(PatternDetector.asciiDigits("٠٥٠١٢٣٤٥٦٧") == "0501234567")
        #expect(PatternDetector.asciiDigits("plain 123") == "plain 123")
        let detector = try PatternDetector.bundled(useDataDetectors: false)
        let text = "मेरा नंबर ९८७६५४३२१० है"
        let hits = detector.detect(in: text)
        #expect(hits.map(\.text) == ["९८७६५४३२१०"], "the candidate's text is the user's own")
        for h in hits { #expect(text.substring(utf16: h.span) == h.text) }
        // JavaScript's `\b` is ASCII: a number written straight after Hindi text is still found.
        #expect(detector.detect(in: "नंबर9876543210").map(\.text) == ["9876543210"])
    }

    @Test func jsRegexTranslation() throws {
        func matches(_ pattern: String, _ s: String) -> [String] {
            guard let r = JSRegex.compile(pattern) else { return ["<bad>"] }
            let ns = s as NSString
            return r.matches(in: s, range: NSRange(location: 0, length: ns.length)).map { ns.substring(with: $0.range) }
        }
        #expect(matches(#"\d+"#, "12 ९८ 34") == ["12", "34"], "\\d is ASCII")
        #expect(matches(#"\b\d{2}\b"#, "é12 x34y 56") == ["12", "56"], "\\b is ASCII")
        #expect(matches(#"[\w.]+"#, "añb.c") == ["a", "b.c"])
        #expect(matches(#"a\sb"#, "a\u{FEFF}b a\u{0B}b") == ["a\u{FEFF}b", "a\u{0B}b"])
        #expect(matches(#"a.b"#, "a\u{85}b a\nb") == ["a\u{85}b"])
        #expect(matches(#"[^\s\]]+"#, "ab] cd") == ["ab", "cd"])
    }

    @Test func everyBundledRuleCompilesForICU() throws {
        for pack in try PatternDetector.bundledPacks() {
            for rule in pack.rules {
                #expect(JSRegex.compile(rule.regex, caseInsensitive: rule.caseInsensitive == true) != nil, "\(pack.id)/\(rule.id)")
            }
        }
    }

    @Test func defaultIgnorableCharactersAreStripped() {
        // U+2065 (unassigned filler), a variation selector and a tag character.
        #expect(Normaliser.normalise("Pri\u{2065}ya\u{FE0F}\u{E0041}").text == "Priya")
        #expect(Normaliser.isNormalised("Priya"))
    }
}

@Suite struct NamePartsTests {
    func texts(_ forms: [String], _ category: PrivacyCategory, vault: Bool = false) -> [String] {
        NameParts.parts(of: forms, category: category, fromVault: vault).map { $0.text + ($0.caseSensitive ? "!" : "") }
    }

    @Test func personParts() {
        let parts = texts(["Rajesh Kumar"], .person)
        #expect(parts.contains("Rajesh") && parts.contains("Kumar") && parts.contains("Kumars") && parts.contains("Rajeshji"))
        #expect(parts.contains("RajeshKumar"), "the whole name run together")
        #expect(parts == parts.sorted { $0.utf16.lexicographicallyPrecedes($1.utf16) })
        #expect(texts(["Dr. Li Wei"], .person) == ["Li!", "Wei"], "titles dropped; two-letter names stay case-sensitive")
        #expect(texts(["Will Rose"], .person) == ["Rose!", "Will!", "WillRose"], "everyday words only as written")
        #expect(texts(["My landlord"], .person) == ["My!", "Mylandlord"], "a lower-case word of a detected name is not a name")
        #expect(texts(["my landlord"], .person, vault: true).contains("landlord"), "but a saved one is")
        #expect(texts(["Zoë Müller"], .person).contains("Mueller"))
        #expect(texts(["M. Chen"], .person).contains("M") == false, "initials dropped")
    }

    @Test func organisationAndPlaceParts() {
        #expect(texts(["Mercy General Hospital"], .org) == ["Mercy!"])
        #expect(texts(["14 Elm St"], .location).isEmpty)
        #expect(texts(["x@y.com"], .contact).isEmpty)
    }

    @Test func vaultSealsANamesWordsOnTheirOwn() {
        let vault = [
            VaultEntry(id: "me", canonical: "Maya Chen", aliases: ["Maya"], category: .person, isUser: true),
            VaultEntry(id: "v1", canonical: "Priya Sharma", aliases: ["Priya"], category: .person),
            VaultEntry(id: "v8", canonical: "Will Rose", category: .person),
        ]
        func hits(_ text: String) -> [String] {
            VaultMatcher(entries: vault).detect(in: text).map { "\($0.text)=\($0.vaultEntryID ?? "")" }
        }
        #expect(hits("Regards, M. Chen / Ms Chen") == ["M. Chen=me", "Chen=me"])
        #expect(hits("the Sharmas' house") == ["Sharmas=v1"])
        #expect(hits("#PriyaSharma and priya-sharma") == ["PriyaSharma=v1", "priya=v1", "sharma=v1"])
        #expect(hits("Will will call rose garden") == ["Will=v8"])
        #expect(hits("X. Chen") == ["Chen=me"], "an initial that fits no word of the name stays out")
    }
}

@Suite struct ModelOutputTests {
    let prompts: PromptLibrary

    init() throws { prompts = try PromptLibrary() }

    func detect(_ text: String, _ items: String) async -> LLMDetectionReport {
        let phone = MockPhoneEngine { _, _ in "{\"items\":[\(items)]}" }
        return await LLMDetector(engine: phone, prompts: prompts, budgetTokens: 1_400).detect(in: text)
    }

    @Test func labelsByContainment() {
        #expect(LLMDetector.category("FULL_NAME") == .person)
        #expect(LLMDetector.category("PERSON NAME") == .person)
        #expect(LLMDetector.category("DATE_OF_BIRTH") == .date)
        #expect(LLMDetector.category("EMAIL ADDRESS") == .location, "first containment rule that fits, as in the reference engine")
        #expect(LLMDetector.category("PHONE_NUMBER") == .contact)
        #expect(LLMDetector.category("THING") == nil)
        #expect(LLMDetector.category("") == nil)
    }

    @Test func durationsAndTitles() {
        for s in ["14 days", "two weeks", "about 3 months", " a year ", "6-month", "couple of hours"] {
            #expect(LLMDetector.isDuration(s), "\(s)")
        }
        for s in ["14 March", "days", "3 March 2024", "two weeks ago"] { #expect(!LLMDetector.isDuration(s), "\(s)") }
        #expect(LLMDetector.withoutTitle("Mr. Rajesh Kumar") == "Rajesh Kumar")
        #expect(LLMDetector.withoutTitle("Drew Kumar") == "Drew Kumar")
    }

    @Test func findsSpansMoreForgivingly() {
        func found(_ needle: String, _ hay: String) -> [String] {
            LLMDetector.occurrences(of: needle, in: hay).compactMap { hay.substring(utf16: $0) }
        }
        #expect(found("Rajesh Kumar", "I met Rajesh\nKumar yesterday.") == ["Rajesh\nKumar"])
        #expect(found("Jose Garcia", "I met José García yesterday.") == ["José García"])
        #expect(found("Mr. Rajesh Kumar", "Rajesh Kumar hit me.") == ["Rajesh Kumar"])
        #expect(found("O\u{2019}Brien", "ask O'Brien") == ["O'Brien"])
        #expect(found("raj", "Raj and Rajesh") == ["Raj"])
        #expect(found("Sunil", "nobody here").isEmpty)
    }

    @Test func unclearItemsAreCounted() async {
        let missing = await detect("The heater is broken.", #"{"text":"Sunil Verma","type":"PERSON"}"#)
        #expect(missing.unclear == 1 && missing.hallucinatedDropped == 1 && missing.candidates.isEmpty)
        let badLabel = await detect("Rajesh Kumar hit me.", #"{"text":"Rajesh Kumar","type":"THING"}"#)
        #expect(badLabel.unclear == 1 && badLabel.hallucinatedDropped == 0)
        let notAName = await detect("the heater is broken.", #"{"text":"the heater","type":"THING"},{"text":"12345","type":"ID"}"#)
        #expect(notAName.unclear == 0, "only names, organisations and places count")
    }

    @Test func durationsAmountsAndBirthDates() async {
        let r = await detect(
            "Repairs within 14 days. I pay $1,850. Born 04/03/1989, seen 05/06/2024. Dr Mehta treats me.",
            #"{"text":"14 days","type":"DATE"},{"text":"$1,850","type":"ID"},{"text":"04/03/1989","type":"DOB"},"#
                + #"{"text":"05/06/2024","type":"DATE"},{"text":"Dr Mehta","type":"HEALTH"}"#)
        #expect(r.candidates.map(\.text) == ["04/03/1989", "05/06/2024", "Dr Mehta"])
        #expect(r.candidates.map(\.subtype) == ["dob", "date", nil])
        #expect(r.candidates.last?.category == .person, "a health label on a titled name is a person")
        #expect(r.unclear == 0)
    }
}

@Suite struct MergerFixTests {
    @Test func stricterSubtypeWinsOnAnEqualSpan() {
        let text = "Patient, F, 04/03/1989, presents."
        let span = TextSpan(start: 12, end: 22)
        let pattern = Candidate(span: span, text: "04/03/1989", category: .date, subtype: "date", detector: .pattern, confidence: .high)
        let model = Candidate(span: span, text: "04/03/1989", category: .date, subtype: "dob", detector: .llm, confidence: .high)
        let merged = Merger.merge([pattern, model], in: text)
        #expect(merged.entities.sorted.map(\.subtype) == ["dob"])
        #expect(Merger.stricter("address", than: "place") && Merger.stricter("address", than: nil))
        #expect(!Merger.stricter("date", than: "dob") && !Merger.stricter("place", than: "address"))
    }

    @Test func aPartOfAKnownNameIsThatEntity() {
        let known = EntityMap([
            Entity(
                id: PlaceholderID(category: .person, number: 1), category: .person, canonical: "Rajesh Kumar",
                surfaceForms: ["Rajesh Kumar"], sources: [.llm], confidence: .high),
            Entity(
                id: PlaceholderID(category: .person, number: 2), category: .person, canonical: "Asha Rao", surfaceForms: ["Asha Rao"],
                sources: [.llm], confidence: .high),
        ])
        let text = "what do i tell rajesh now?"
        let c = Candidate(span: TextSpan(start: 15, end: 21), text: "rajesh", category: .person, detector: .llm, confidence: .high)
        let merged = Merger.merge([c], in: text, existing: known)
        #expect(merged.mentions.map(\.entityID.description) == ["PERSON_1"])
        #expect(merged.entities.sorted.count == 2)
        // Two known people share the word: it stays a new entity.
        var both = known
        both.upsert(
            Entity(
                id: PlaceholderID(category: .person, number: 3), category: .person, canonical: "Rajesh Shah", surfaceForms: ["Rajesh Shah"],
                sources: [.llm], confidence: .high))
        #expect(Merger.merge([c], in: text, existing: both).mentions.map(\.entityID.description) == ["PERSON_4"])
    }
}

@Suite struct RoleVocabularyTests {
    @Test func packIsBundledAndGatesHints() {
        #expect(RoleVocabulary.words.count > 100, "roles.json must be bundled with AirlockDetect")
        #expect(RoleVocabulary.allows("the user's sister"))
        #expect(RoleVocabulary.allows("the user's boss\u{2019}s sister"), "a trailing 's is removed before the lookup")
        #expect(!RoleVocabulary.allows("the user's oncologist at Tata Memorial Mumbai"))
        #expect(!RoleVocabulary.allows(""))
    }
}
