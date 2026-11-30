# Porting notes — `android/core` (Kotlin) ⇄ `web/src/engine` (TypeScript)

`app.airlock.core` is a 1:1 port of `web/src/engine/*.ts` (itself a port of `Packages/AirlockKit`). Behaviour must
match byte-for-byte on spans, placeholders, sealed text, legend lines and hashes; the shared fixtures in
`spec/fixtures/*.json` are the contract, and the JUnit suites load them directly.

## File map

| TypeScript | Kotlin |
|---|---|
| `types.ts` | `Types.kt` |
| `foldedSearch.ts`, `normaliser.ts`, `validators.ts`, `patterns.ts`, `vault.ts` | same names, `.kt` |
| `merger.ts`, `chunker.ts`, `prompts.ts`, `engines.ts`, `mocks.ts` | `Merger.kt`, `Chunker.kt` (+ `SentenceBreaks.kt`), `Prompts.kt`, `Engines.kt`, `Mocks.kt` |
| `llmDetector.ts`, `restore.ts`, `terms.ts`, `homoglyphs.ts`, `money.ts`, `generaliser.ts`, `policy.ts`, `sealer.ts` | `LlmDetector.kt`, `Restore.kt`, … |
| `gate.ts` + `sealedInternal.ts` + `sha256.ts` | `Gate.kt` (the only file that creates `GateToken`/`SealedText`; `sha256Hex` uses `MessageDigest`) |
| `mentions.ts` | `Mentions.kt` |
| `packs/roles.json` | `PatternPacks.ROLE_WORDS` (classpath `airlock/packs/roles.json`, copied by `copyShared` like the other packs) |
| `redTeam.ts`, `pipeline.ts`, `hashchain.ts`, `ledger.ts`, `answer.ts` | `RedTeam.kt`, `Pipeline.kt`, `HashChain.kt`, `Ledger.kt`, `Answer.kt` |

Promises become `suspend` functions, `AsyncIterable`s become `Flow`s, and `runStaged` takes a `CoroutineScope`
and returns `later` as a `Deferred<SealResult>?`. `today` is an `Instant`. Receipts flatten `gate` into
`gatePassed`/`gateChecks`; `HashChain.hashedFields` rebuilds the same nested JSON, so hashes are unchanged.
`CHROME_ON_DEVICE_MODEL` becomes `ON_DEVICE_MODEL = "gemini-nano-on-device"`. Pattern packs and prompts are classpath
resources copied from the Swift package at build time; `airlock/prompts/index.txt` is generated from the same files.

## JavaScript semantics on the JVM (`JsText.kt`)

Kotlin/Java defaults differ from JavaScript in ways that change results, so the port never relies on them:

- **Whitespace**: JS `\s`/`trim`/`split(/\s+/)` use the ECMAScript set (includes U+FEFF, excludes U+0085). Kotlin's
  `trim()` and Java's `\s` do not match it, so `Js.isWhitespace`, `Js.trim` and `Js.splitWhitespace` are used everywhere.
- **Regexes** (`Js.pattern`): pack regexes are translated, not passed through. Java's `\b` treats a combining mark that
  follows a letter as a word character (JS does not), and Java's `UNICODE_CASE` lets Turkish `İ`/`ı` match `i`/`I`
  (JS `iu` simple case folding does not, but it does fold `ſ`→`s` and Kelvin `K`→`k`). The translator emits explicit
  ASCII `\b`/`\w`/`\d`, the JS whitespace class, and explicit case-variant classes. Case-insensitive sources may contain
  only ASCII cased letters; anything else is rejected when the pattern is compiled.
- **Unicode properties without a Java equivalent** (FX-04, FX-09): `java.util.regex` has no
  `\p{Default_Ignorable_Code_Point}`, so `Js.isDefaultIgnorable` lists the ranges of DerivedCoreProperties.txt (it matched
  node on all 1,112,064 code points). `\p{Script=Inherited}` is `Character.UnicodeScript.of(cp) == INHERITED` (the Script
  property, as in JS, not Script_Extensions). `asciiDigits` copies the TypeScript's walk back to the zero of a `\p{Nd}` run
  instead of using `Character.digit`; all 360 BMP digits above `9` agree with node. NFKD is `java.text.Normalizer`.
- **Regexes written in Kotlin** (`TITLE`, `DURATION`, `NAME_SHAPED` in `LlmDetector.kt`) go through `Js.pattern` too, so `iu`
  folding and `\s` are the JavaScript ones. `withInitial` uses `\z` where the TypeScript has `$`.
- **`JSON.parse`**: `JsJson` is a strict parser with the same grammar; kotlinx-serialization is more lenient.
- **`Math.log2`**: `JsMath.log2` is a port of FreeBSD `e_log2.c`, which is V8's implementation. It is bit-identical to
  node on 280,211 values; `kotlin.math.log2` differed on 85,950 of them, which would move the `entropy >= 3.5`
  secret threshold.
- **UTF-8 for hashing**: lone surrogates encode as U+FFFD (like `TextEncoder`), not `?` (like `String.toByteArray`).
- **Sentences**: `java.text.BreakIterator` does not follow UAX #29 (for example, it doesn't break after a line feed).
  On random text it disagreed with `Intl.Segmenter` on 45% of inputs. `SentenceBreaks.kt` implements the UAX #29
  rules directly and matches `Intl.Segmenter` on 3,000/3,000 random documents.

## Verification

Beyond the ported suites, a throwaway differential harness ran the TS engine on randomized inputs and compared every
output with Kotlin. It covered:

- 3,000 each of: patterns, normalise, money, mixed scripts, folded search and chunking
- 5,000 validator inputs and 108 date cases
- 14,238 entity-term cases
- 2,500 full seals: merge, sealer, legend, gate verdict, entities, mentions and replacements
- 2,500 restores

The harness was not committed. The final run found 0 mismatches.

For the FX-03/04/05/07/09 port the harness was rebuilt and run against node 26: 2,500 full seals with a Vault, mock model
items (odd type labels, titles, missing diacritics, roles) and all three dials, 766 follow-up turns on the first turn's
entities, 3,000 pattern runs, 1,500 Vault matches, 3,000 folded searches, 3,000 `respelledRanges`, `nameParts`, entity terms,
restores, and the three Unicode tables above. Sealed text, legend, review reasons, gate verdict, mentions and entities
matched everywhere except the two cases under "Deliberate differences" below. `spec/fixtures/redteam.json` is checked by
`RedTeamFixturesTest`.

## Differences found by the port, since fixed in the TypeScript

Both needed a letter outside the BMP (for example `𠮷`, or mathematical script letters) in the text. The reference was
fixed in `ab9f677`, and the two engines now agree:

- `mentions.ts` `squeeze` recorded one offset for a code point that takes two UTF-16 units, so later offsets drifted and
  a re-spelled value could be missed. It now records one offset per unit, as `Mentions.kt` always did.
- `foldedSearch.ts` `ranges` never returned when the needle started with such a character and a hit failed the
  word-boundary check. It now steps a whole code point; `FoldedSearch.kt` steps the same way.

## Round two (FX-06/07/08/11 level-up)

Ported from `5411b0c..wp/fx-privacy`: contact before location in `categoryOf`; the first-token reject and whole-code-point
step in `FoldedSearch.ranges` (`Haystack` is the TypeScript's `Prefolded`; `Mentions.squeeze` and
`respelledRanges(value, text, squeezed)` are public like the TypeScript's); `redTeamMode` is `AUTO_APPLY` for Balanced;
`MAX_RISKS_PER_ROUND = 3`, `GENERIC_GUESS` and the `softened` spans in `filterGuesses`; `stats` counts details once per
distinct `outboundSha256`; `cloud-system.v2` is the cloud system instruction (26 prompts).

A throwaway differential run against the TypeScript (vitest, node) compared 4,000 `filterGuesses` calls (random text with
placeholders, non-BMP letters, softened spans and generic guesses), 4,000 `ranges` calls, 3,000 `respelledRanges` calls
(with and without a pre-squeezed text) and 17 type labels: 0 mismatches. `spec/fixtures/redteam.json` (49 cases) passes.

`GENERIC_GUESS` goes through `Js.pattern`, so `/iu` folding matches JavaScript ("worKs" with a Kelvin sign and "iſ" with
a long s match, as in node). The one-word check uses `Js.words` and a `Js.isWhitespace` `trimEnd`; after trimming, the
TypeScript's `[.!?\n:]$` can only see `.`, `!`, `?` or `:`.

Not ported: `proof.ts` (FX-06). Android has no Proof screen or engine yet.

## Live re-check fixes (`wp/fx-live-fixes`)

Ported from `54e587c`: `signature` rule in `core.json` (copied by Gradle; it compiles through `Js.pattern` unchanged: `\p{Lu}`/`\p{Ll}`,
a negative lookahead, `$` as `\z`); `Sealer` uses a model rewrite only for non-location entities that pass `plausibleGeneral` and
`validateRewrite`, and `Sealer.afterArticle` drops a generalised phrase's own article after "the/a/an/my/…"; `ladderDefault` says
"a certain place" below level 3; `RedTeam.isValidSuggestion` keeps the evidence's leading pronoun and sentence end, and
`filterGuesses` drops placeholder-plus-one-word evidence (`FUNCTION_WORDS`) and repeated guesses (by folded text).
The TypeScript builds `^${lead}\b` from the matched word; Kotlin maps that word back to its ASCII alternative first because
`Js.pattern` rejects non-ASCII letters in case-insensitive sources (the two are equivalent under `iu` folding, e.g. "ſhe").
`spec/fixtures/redteam.json` (53 cases) passes.

## Known, accepted differences

- **Unicode version**: JDK 21 implements Unicode 15.0, while node/ICU are newer. `\p{…}` categories, scripts, NFKC/NFKD,
  case mapping and grapheme clusters can differ for characters assigned after 15.0. Example: 27 combining marks added
  later (U+1ACF onwards) are `Script=Inherited` in node and unassigned on the JDK, so `fold` keeps them.
- **Sentence_Break properties** are derived from `Character` properties, and the Sentence_Terminal list covers the BMP.
  Rare scripts' terminators outside that list are treated as ordinary characters, so the only effect is where chunks start and end.
- **Money above ~1e21** (or other doubles whose shortest decimal form has a tie) may format differently, because Java's
  shortest-repr algorithm is used for `String(n)` / `toLocaleString`.
- **Timing fields** (`sealMs`, `latencyMs`) use `System.nanoTime`.

## Observations about the TypeScript source (not changed here)

- `redTeam.ts` `locate`: the case-insensitive pass uses `hay === text` to choose the needle. If the draft is already all
  lower-case, the second pass reuses the original-case needle, so "Near the old mill" is not found in "near the old
  mill". **Fixed on 17 Nov in web (#8) and Kotlin** with regression tests; Swift was already correct.
- `homoglyphs.ts` `mixedScriptWords`: `wordStart` is only set when no Latin/Cyrillic/Greek letter has been seen yet.
  A word that starts with letters from another script gets a span that begins at its first Latin/Cyrillic/Greek letter.
  This only affects highlighting; the G6 verdict is the same. Ported as is.
- `terms.ts` `nameParts`: the "whole name run together" part is added even when no single word qualifies, so a model
  span "my landlord" yields the part "mylandlord". Harmless; ported as is.
- `generaliser.ts` `validDate`: `Date.UTC` maps years 0–99 to 1900–1999, so a four-digit year below 100 never parses.
  Ported as "invalid".
