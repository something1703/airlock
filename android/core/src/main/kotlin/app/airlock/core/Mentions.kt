package app.airlock.core

import java.text.Normalizer

/** Other ways a detected detail shows up again in the same text (port of mentions.ts). */
object Mentions {
    private class Source(val canonical: String, val category: PrivacyCategory, val forms: List<String>, val role: String?)

    private fun named(c: PrivacyCategory): Boolean = c == PrivacyCategory.PERSON || c == PrivacyCategory.ORG || c == PrivacyCategory.LOCATION
    private fun value(c: PrivacyCategory): Boolean = c == PrivacyCategory.CONTACT || c == PrivacyCategory.ID || c == PrivacyCategory.SECRET

    /**
     * FX-03 — a detected name's words on their own are the same entity. After detection, every person, organisation and
     * place found in this message (by the model or the user) or already known in the thread is searched for again by its
     * [Terms.nameParts], in any letter case ("later kumar denied it", "Signed: KUMAR", "rajesh_kumar.pdf"). Each new hit
     * becomes a candidate pointing at the full name (`sameAs`), so the merger files it under the same placeholder.
     * Vault names are handled by the Vault matcher itself. Hits never overlap an existing candidate.
     */
    fun expandNameMentions(text: String, candidates: List<Candidate>, existing: EntityMap): List<Candidate> {
        val sources = ArrayList<Source>()
        for (c in candidates) {
            if (c.detector == DetectorId.VAULT || c.detector == DetectorId.PATTERN) continue
            if (!named(c.category)) continue
            sources.add(Source(c.text, c.category, listOf(c.text), c.roleHint))
        }
        for (e in existing.sorted()) {
            if (e.vaultEntryId != null || !e.action.mustNotEgress) continue
            if (!named(e.category)) continue
            sources.add(Source(e.canonical, e.category, e.surfaceForms.toList(), e.roleHint))
        }
        val taken = candidates.mapTo(ArrayList()) { it.span }
        val out = ArrayList<Candidate>()
        val hay = FoldedSearch.Haystack(text)
        for (s in sources) {
            for (part in Terms.nameParts(s.forms, s.category)) {
                for (span in FoldedSearch.ranges(part.text, hay, part.caseSensitive)) {
                    if (taken.any { it.overlaps(span) }) continue
                    val value = text.substringOf(span) ?: continue
                    taken.add(span)
                    out.add(
                        Candidate(
                            span = span, text = value, category = s.category, subtype = if (s.category == PrivacyCategory.LOCATION) "place" else null,
                            detector = DetectorId.LLM, confidence = Confidence.HIGH, roleHint = s.role, sameAs = s.canonical,
                        ),
                    )
                }
            }
        }
        return out.sortedWith { a, b -> a.span.compareTo(b.span) }
    }

    private fun isAlnum(cp: Int): Boolean = Js.isL(cp) || Js.isN(cp)

    /** Lower-cased letters and digits only; `at[i]` is the original offset of the character that produced unit `i` of `text`. */
    class Squeezed internal constructor(val text: String, internal val at: IntArray)

    /** Public so a caller checking many values against one text squeezes it once. */
    fun squeeze(s: String): Squeezed {
        val text = StringBuilder(s.length)
        val at = ArrayList<Int>(s.length)
        var off = 0
        while (off < s.length) {
            val cp = s.codePointAt(off)
            val n = minOf(Character.charCount(cp), s.length - off)
            if (isAlnum(cp)) {
                val f = Normalizer.normalize(s.substring(off, off + n), Normalizer.Form.NFKD).lowercase()
                var i = 0
                while (i < f.length) {
                    val u = f.codePointAt(i)
                    val un = Character.charCount(u)
                    if (isAlnum(u)) {
                        text.appendCodePoint(u)
                        // One entry per UTF-16 unit, so `at` stays aligned with `text` for letters outside the BMP.
                        repeat(un) { at.add(off) }
                    }
                    i += un
                }
            }
            off += n
        }
        return Squeezed(text.toString(), at.toIntArray())
    }

    /** "bob.smith@example.com" → "bob dot smith at example dot com", the way people spell an address out. */
    private fun spoken(v: String): String = v.replace("@", " at ").replace(".", " dot ")

    /**
     * Where a contact, ID or secret shows up again in another spelling (FX-09): different separators
     * ("4111.1111.1111.1111"), another letter case, line breaks, or an email spelled out. Compared on letters and digits
     * only; a hit must start and end on a word boundary of the original text. Values shorter than 8 are skipped.
     */
    fun respelledRanges(value: String, text: String, squeezed: Squeezed? = null): List<TextSpan> {
        val hay = squeezed ?: squeeze(text)
        val out = ArrayList<TextSpan>()
        val needles = LinkedHashSet<String>()
        needles.add(squeeze(value).text)
        if (value.contains("@")) needles.add(squeeze(spoken(value)).text)
        for (needle in needles) {
            if (needle.length < 8) continue
            var from = 0
            while (true) {
                val i = hay.text.indexOf(needle, from)
                if (i < 0) break
                from = i + 1
                val start = hay.at[i]
                val last = hay.at[i + needle.length - 1]
                val end = last + if (text.codePointAt(last) > 0xffff) 2 else 1
                // The neighbours are single UTF-16 units, as in the TypeScript: half of a surrogate pair is never a letter.
                val before = if (start > 0) text[start - 1].code else ' '.code
                val after = if (end < text.length) text[end].code else ' '.code
                if (isAlnum(before) || isAlnum(after)) continue
                if (out.none { it.start < end && start < it.end }) out.add(TextSpan(start, end))
            }
        }
        return out.sortedBy { it.start }
    }

    /** [respelledRanges] of many values over one text (the text is squeezed once). */
    class Respeller(private val text: String) {
        private val hay by lazy { squeeze(text) }
        fun ranges(value: String): List<TextSpan> = respelledRanges(value, text, hay)
    }

    /** Candidates for every re-spelled contact / ID / secret the rules already found, pointing at the original. */
    fun expandValueMentions(text: String, candidates: List<Candidate>): List<Candidate> {
        val taken = candidates.mapTo(ArrayList()) { it.span }
        val out = ArrayList<Candidate>()
        val respeller = Respeller(text)
        for (c in candidates) {
            if (!value(c.category)) continue
            for (span in respeller.ranges(c.text)) {
                if (taken.any { it.overlaps(span) }) continue
                val v = text.substringOf(span) ?: continue
                taken.add(span)
                out.add(Candidate(span = span, text = v, category = c.category, subtype = c.subtype, detector = c.detector, confidence = Confidence.HIGH, sameAs = c.text))
            }
        }
        return out
    }
}
