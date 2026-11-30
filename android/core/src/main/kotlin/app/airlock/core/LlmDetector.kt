package app.airlock.core

import kotlin.coroutines.cancellation.CancellationException

/** What the on-device LLM detector found and what went wrong; failures are reported, never hidden. */
data class LLMDetectionReport(
    val candidates: List<Candidate> = emptyList(),
    val failedChunks: List<Int> = emptyList(),
    val refusedChunks: List<Int> = emptyList(),
    val hallucinatedDropped: Int = 0,
    /** Names, organisations or places the model reported that could not be found in the text, or whose type label was unusable (FX-05). */
    val unclear: Int = 0,
    val repairsUsed: Int = 0,
    val unavailable: PhoneAvailability? = null,
    val chunkCount: Int = 0,
    /**
     * `detect.v2`: the model's own "a large hospital" phrase for an ORG / LOCATION / HEALTH item, by [LLMDetector.generalKey].
     * Unchecked: the pipeline shape-checks it and the Sealer validates it before use.
     */
    val generals: Map<String, String> = emptyMap(),
) {
    val isComplete: Boolean get() = failedChunks.isEmpty() && refusedChunks.isEmpty() && unavailable == null
}

/** Lenient JSON helpers shared by the LLM-facing stages. */
object ModelJson {
    /** First balanced `{…}` (code fences and prose around it are ignored). */
    fun firstJsonObject(s: String): String? {
        val start = s.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until s.length) {
            val c = s[i]
            if (inString) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') inString = false
                continue
            }
            if (c == '"') inString = true
            else if (c == '{') depth++
            else if (c == '}') {
                depth--
                if (depth == 0) return s.substring(start, i + 1)
            }
        }
        return null
    }

    /** `JSON.parse(firstJsonObject(s))` as an object, or null. */
    fun firstObject(s: String): Map<*, *>? {
        val json = firstJsonObject(s) ?: return null
        return try {
            JsJson.parse(json) as? Map<*, *>
        } catch (_: JsonSyntaxError) {
            null
        }
    }
}

/**
 * D4 — on-device LLM detection (port of llmDetector.ts / LLMDetector.swift; prompt `detect.v1`). Phone-only (INV-3).
 * Every returned candidate is an exact substring of the input; invented items are dropped. Broken JSON gets one
 * `detect-repair.v1` attempt; `contextTooLong` halves the chunk (≤ 2 times); refusals and failures are reported.
 */
class LLMDetector(
    val engine: PhoneOnlyEngine,
    val prompts: PromptLibrary,
    val budgetTokens: Int,
    /** `detect.v1` (JSON, default) or `detect.v2` (one line per detail). Both replies parse either way. */
    val promptId: String = DETECT_V1,
    masks: List<Candidate> = emptyList(),
) {
    /**
     * Rule hits to hide from the model in a `detect.v2` prompt (`[email]`, `[phone]`, `[id]`…) so it doesn't write them back out.
     * Ignored for `detect.v1`, which sees the text as written.
     */
    private val masks: List<Candidate> = if (promptId == DETECT_V2) masks else emptyList()

    private class Item(val text: String, val type: String, val role: String?, val sameAs: String?, val confidence: Confidence, val general: String? = null)

    private class Acc {
        val candidates = ArrayList<Candidate>()
        val failed = ArrayList<Int>()
        val refused = ArrayList<Int>()
        var hallucinated = 0
        var unclear = 0
        var repairs = 0
        var unavailable: PhoneAvailability? = null
        var chunkCount = 0
        val generals = LinkedHashMap<String, String>()
        fun report() = LLMDetectionReport(candidates.toList(), failed.toList(), refused.toList(), hallucinated, unclear, repairs, unavailable, chunkCount, generals.toMap())
    }

    private sealed interface Outcome {
        data class Found(val candidates: List<Candidate>) : Outcome
        data object Stop : Outcome
    }

    suspend fun detect(text: String, progress: (section: Int, of: Int) -> Unit = { _, _ -> }): LLMDetectionReport {
        val acc = Acc()
        val availability = engine.availability()
        if (availability != PhoneAvailability.AVAILABLE) {
            acc.unavailable = availability
            return acc.report()
        }
        val cs = Chunker.chunks(text, budgetTokens)
        acc.chunkCount = cs.size
        val seen = HashSet<String>()
        for (chunk in cs) {
            progress(chunk.index + 1, cs.size)
            val outcome = run(chunk, text, 0, acc)
            if (outcome !is Outcome.Found) break
            for (c in outcome.candidates) {
                if (seen.add("${c.span.start}:${c.span.end}:${c.category.wire}")) acc.candidates.add(c)
            }
        }
        acc.candidates.sortWith { a, b -> if (a.span.start != b.span.start) a.span.start - b.span.start else a.span.end - b.span.end }
        return acc.report()
    }

    private suspend fun ask(promptId: String, vars: Map<String, String>): String =
        engine.respond(PhonePrompt(promptId, prompts.render(promptId, vars)), ANALYSIS_OPTIONS).text

    private suspend fun run(chunk: Chunk, fullText: String, depth: Int, acc: Acc): Outcome {
        val output = try {
            ask(promptId, mapOf("chunk" to maskChunk(chunk, masks)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return handle(e, chunk, fullText, depth, acc)
        }
        parseItems(output)?.let { return Outcome.Found(locate(it, chunk, acc)) }

        acc.repairs++
        val repaired = try {
            ask("detect-repair.v1", mapOf("broken" to output))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return handle(e, chunk, fullText, depth, acc)
        }
        parseItems(repaired)?.let { return Outcome.Found(locate(it, chunk, acc)) }
        acc.failed.add(chunk.index)
        return Outcome.Found(emptyList())
    }

    private suspend fun handle(e: Exception, chunk: Chunk, fullText: String, depth: Int, acc: Acc): Outcome {
        val code = (e as? EngineError)?.code ?: EngineErrorCode.OTHER
        if (code == EngineErrorCode.CONTEXT_TOO_LONG && depth < 2) {
            val found = ArrayList<Candidate>()
            for (half in Chunker.halve(chunk, fullText)) {
                if (half.span == chunk.span) continue
                val o = run(half, fullText, depth + 1, acc)
                if (o !is Outcome.Found) return o
                found.addAll(o.candidates)
            }
            return Outcome.Found(found)
        }
        return when (code) {
            EngineErrorCode.REFUSED -> { acc.refused.add(chunk.index); Outcome.Found(emptyList()) }
            EngineErrorCode.UNAVAILABLE -> { acc.unavailable = PhoneAvailability.UNAVAILABLE; Outcome.Stop }
            EngineErrorCode.CANCELLED -> Outcome.Stop
            else -> { acc.failed.add(chunk.index); Outcome.Found(emptyList()) }
        }
    }

    /**
     * `detect.v2` reply: `TYPE | exact text | role | general`, one per line, `?TYPE` when unsure, `END` last. Returns null when
     * the reply holds neither a line in that form nor `END` (so it can be repaired). A bare `END` is a valid "nothing found".
     */
    private fun parseLines(output: String): List<Item>? {
        val items = ArrayList<Item>()
        var sawEnd = false
        var sawLine = false
        fun dash(f: String?): String? = if (f == null || f.isEmpty() || f == "-") null else f
        for (raw in output.split(Regex("\r?\n"))) {
            val line = Js.trim(raw).replace(BULLET, "")
            if (line.isEmpty()) continue
            if (line.uppercase() == "END") {
                sawEnd = true
                break
            }
            val m = LINE.matchEntire(line) ?: continue
            sawLine = true
            val fields = m.groupValues[3].split("|").map { Js.trim(it) }
            val text = fields.getOrNull(0) ?: ""
            if (text.isEmpty()) continue
            items.add(Item(text, m.groupValues[2].uppercase(), dash(fields.getOrNull(1)), null, if (m.groupValues[1].isEmpty()) Confidence.HIGH else Confidence.LOW, dash(fields.getOrNull(2))))
        }
        return if (sawLine || sawEnd) items else null
    }

    private fun parseItems(output: String): List<Item>? {
        parseLines(output)?.let { return it }
        val obj = ModelJson.firstObject(output) ?: return null
        val items = obj["items"] as? List<*> ?: return null
        val out = ArrayList<Item>()
        for (raw in items) {
            val d = raw as? Map<*, *> ?: continue
            val text = d["text"] as? String ?: continue
            val type = d["type"] as? String ?: continue
            if (Js.trim(text).isEmpty()) continue
            val conf = (d["confidence"] as? String)?.lowercase() ?: ""
            val general = (d["general"] as? String)?.let { Js.trim(it) }?.takeIf { it.isNotEmpty() }
            out.add(Item(text, type.uppercase(), d["role"] as? String, d["same_as"] as? String, Confidence.entries.firstOrNull { it.wire == conf } ?: Confidence.MEDIUM, general))
        }
        return out
    }

    private fun locate(items: List<Item>, chunk: Chunk, acc: Acc): List<Candidate> {
        val out = ArrayList<Candidate>()
        for (item in items) {
            // A mask token ("[email]") the model echoed back is not a detail.
            if (MASK_ECHO.matches(Js.trim(item.text))) continue
            val trimmed = Js.trim(item.text)
            var category = categoryOf(item.type)
            if (category == null) {
                // An unusable label on something name-shaped must not vanish silently (FX-05).
                if (NAME_SHAPED.matcher(trimmed).find()) acc.unclear++
                continue
            }
            // A "health" label on a person-shaped name ("Dr Mehta") is a person; Balanced would otherwise keep it.
            if (category == PrivacyCategory.HEALTH && TITLE.matcher(trimmed).find()) category = PrivacyCategory.PERSON
            // A length of time is not a date; an amount of money is not an ID. Both identify nobody.
            if (category == PrivacyCategory.DATE && isDuration(item.text)) continue
            if (category == PrivacyCategory.ID && Money.findMoney(trimmed).any { it.span.start == 0 && it.span.end == trimmed.length }) continue
            val ranges = occurrences(item.text, chunk.text)
            if (ranges.isEmpty()) {
                acc.hallucinated++
                if (category == PrivacyCategory.PERSON || category == PrivacyCategory.ORG || category == PrivacyCategory.LOCATION) acc.unclear++
                continue
            }
            if (item.general != null && (category == PrivacyCategory.ORG || category == PrivacyCategory.LOCATION || category == PrivacyCategory.HEALTH)) {
                acc.generals.putIfAbsent(generalKey(category, item.text), item.general)
            }
            val subtype = when (category) {
                PrivacyCategory.LOCATION -> if (Js.any(item.text, Js::isN)) "address" else "place"
                PrivacyCategory.DATE -> if (item.type.contains("DOB") || item.type.contains("BIRTH")) "dob" else "date"
                else -> null
            }
            for (r in ranges) {
                out.add(
                    Candidate(
                        span = TextSpan(chunk.span.start + r.start, chunk.span.start + r.end), text = chunk.text.substring(r.start, r.end),
                        category = category, subtype = subtype, detector = DetectorId.LLM, confidence = item.confidence,
                        roleHint = item.role, sameAs = item.sameAs,
                    ),
                )
            }
        }
        return out
    }

    companion object {
        const val DETECT_V1 = "detect.v1"
        const val DETECT_V2 = "detect.v2"
        private val BULLET = Regex("^[-*•]\\s+")
        private val LINE = Regex("^(\\??)\\s*([A-Za-z_ ]+?)\\s*\\|(.*)$")
        private val MASK_ECHO = Regex("^\\[[^\\]]*\\]$")

        /** Key into [LLMDetectionReport.generals]. */
        fun generalKey(category: PrivacyCategory, text: String): String = "${category.wire}:${text.lowercase()}"

        private fun maskToken(c: Candidate): String = when (c.category) {
            PrivacyCategory.CONTACT -> when (c.subtype) { "email" -> "[email]"; "phone" -> "[phone]"; "url" -> "[link]"; "handle" -> "[handle]"; else -> "[contact]" }
            PrivacyCategory.SECRET -> "[secret]"
            else -> "[id]"
        }

        /**
         * The chunk as the model sees it for `detect.v2`: contact, ID and secret hits the rules already found become `[email]`,
         * `[phone]`, `[id]`, `[secret]`. Locating spans still uses the original chunk text. With no masks, unchanged.
         */
        fun maskChunk(chunk: Chunk, masks: List<Candidate>): String {
            val inside = masks
                .filter { (it.category == PrivacyCategory.CONTACT || it.category == PrivacyCategory.ID || it.category == PrivacyCategory.SECRET) && it.span.start >= chunk.span.start && it.span.end <= chunk.span.end }
                .sortedWith { a, b -> if (a.span.start != b.span.start) a.span.start - b.span.start else b.span.end - a.span.end }
            if (inside.isEmpty()) return chunk.text
            val out = StringBuilder()
            var at = chunk.span.start
            for (c in inside) {
                if (c.span.start < at) continue // overlaps a mask already applied
                out.append(chunk.text, at - chunk.span.start, c.span.start - chunk.span.start)
                out.append(maskToken(c))
                at = c.span.end
            }
            return out.append(chunk.text, at - chunk.span.start, chunk.text.length).toString()
        }

        private val CATEGORY = mapOf(
            "PERSON" to PrivacyCategory.PERSON, "NAME" to PrivacyCategory.PERSON, "ORG" to PrivacyCategory.ORG, "ORGANIZATION" to PrivacyCategory.ORG,
            "ORGANISATION" to PrivacyCategory.ORG, "COMPANY" to PrivacyCategory.ORG, "LOCATION" to PrivacyCategory.LOCATION, "LOC" to PrivacyCategory.LOCATION,
            "PLACE" to PrivacyCategory.LOCATION, "ADDRESS" to PrivacyCategory.LOCATION, "CONTACT" to PrivacyCategory.CONTACT, "EMAIL" to PrivacyCategory.CONTACT,
            "PHONE" to PrivacyCategory.CONTACT, "ID" to PrivacyCategory.ID, "NUMBER" to PrivacyCategory.ID, "DATE" to PrivacyCategory.DATE, "DOB" to PrivacyCategory.DATE,
            "HEALTH" to PrivacyCategory.HEALTH, "MEDICAL" to PrivacyCategory.HEALTH, "SECRET" to PrivacyCategory.SECRET, "PASSWORD" to PrivacyCategory.SECRET,
        )

        private fun has(words: List<String>, vararg w: String): Boolean = w.any { it in words }

        /** Exact label, else by containment ("FULL_NAME", "PERSON NAME" → person). Null if nothing fits. */
        fun categoryOf(type: String): PrivacyCategory? {
            CATEGORY[type]?.let { return it }
            val t = Js.trim(NOT_UPPER.replace(type, " "))
            if (t.isEmpty()) return null
            val words = t.split(" ")
            return when {
                has(words, "DOB", "BIRTH", "BIRTHDAY", "BIRTHDATE") -> PrivacyCategory.DATE
                has(words, "PERSON", "NAME", "PEOPLE", "INDIVIDUAL") -> PrivacyCategory.PERSON
                has(words, "ORG", "ORGANIZATION", "ORGANISATION", "COMPANY", "EMPLOYER", "INSTITUTION") -> PrivacyCategory.ORG
                // Contact before location: "EMAIL ADDRESS" is a contact, not a place.
                has(words, "EMAIL", "PHONE", "CONTACT", "URL", "HANDLE") -> PrivacyCategory.CONTACT
                has(words, "LOCATION", "LOC", "PLACE", "ADDRESS", "CITY", "STREET") -> PrivacyCategory.LOCATION
                has(words, "PASSWORD", "SECRET", "PIN", "OTP") -> PrivacyCategory.SECRET
                has(words, "ID", "NUMBER", "ACCOUNT") -> PrivacyCategory.ID
                has(words, "DATE") -> PrivacyCategory.DATE
                has(words, "HEALTH", "MEDICAL", "DIAGNOSIS", "CONDITION") -> PrivacyCategory.HEALTH
                else -> null
            }
        }

        private val NOT_UPPER = Regex("[^A-Z]+")
        // JS `/…/iu` sources, translated by Js.pattern so case folding and `\s` match JavaScript.
        private val TITLE = Js.pattern("^(?:mr|mrs|ms|miss|mx|dr|prof|sir|madam|shri|smt|sri)\\.?\\s+", ignoreCase = true)
        private val DURATION = Js.pattern(
            "^(?:(?:about|around|within|over|under|nearly|almost)\\s+)?(?:\\d+|a|an|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|few|several|couple of)" +
                "\\s*(?:-\\s*)?(?:second|minute|hour|day|night|week|fortnight|month|quarter|year|decade)s?$",
            ignoreCase = true,
        )

        /** A single capitalised word or two to four of them: shaped like a person's name. */
        private val NAME_SHAPED = Js.pattern("^(?:\\p{Lu}[\\p{L}\\p{M}'’.-]*)(?:\\s+\\p{Lu}[\\p{L}\\p{M}'’.-]*){0,3}$")

        /** "14 days", "two weeks": a length of time, not a date — it identifies nobody. */
        fun isDuration(s: String): Boolean = DURATION.matcher(Js.trim(s)).find()

        private fun straighten(s: String): String {
            val sb = StringBuilder(s.length)
            for (c in s) {
                sb.append(
                    when (c) {
                        '\u2018', '\u2019', '\u02BC', '\u2032' -> '\''
                        '\u201C', '\u201D' -> '"'
                        else -> c
                    },
                )
            }
            return sb.toString()
        }

        /**
         * Word-bounded occurrences of what the model returned. Tried in order, first hit wins: exact; lower-cased;
         * folded (case, diacritics, width, any run of whitespace incl. line breaks; curly apostrophes); the same without
         * a leading title ("Mr. Rajesh Kumar" → "Rajesh Kumar"). Boundaries are judged on the original text.
         */
        fun occurrences(needle: String, hay: String): List<TextSpan> {
            fun scan(h: String, n: String): List<TextSpan> {
                val out = ArrayList<TextSpan>()
                var from = 0
                while (from < h.length) {
                    val i = h.indexOf(n, from)
                    if (i < 0) break
                    if (FoldedSearch.isBoundary(hay, i - 1) && FoldedSearch.isBoundary(hay, i + n.length)) out.add(TextSpan(i, i + n.length))
                    from = i + maxOf(1, n.length)
                }
                return out
            }
            val exact = scan(hay, needle)
            if (exact.isNotEmpty()) return exact
            val lower = hay.lowercase()
            val ci = if (lower.length == hay.length) scan(lower, needle.lowercase()) else emptyList()
            if (ci.isNotEmpty()) return ci
            val straight = straighten(needle)
            val folded = FoldedSearch.ranges(straight, hay)
            if (folded.isNotEmpty()) return folded
            val bare = TITLE.matcher(straight).replaceFirst("")
            return if (bare != straight && Js.trim(bare).length >= 2) FoldedSearch.ranges(bare, hay) else emptyList()
        }
    }
}
