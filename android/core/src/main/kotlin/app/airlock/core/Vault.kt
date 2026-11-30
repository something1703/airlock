package app.airlock.core

/** One "always protect" entry the user saved. Stored only on device, encrypted (INV-6). */
data class VaultEntry(
    val id: String,
    val canonical: String,
    val aliases: List<String>,
    val category: PrivacyCategory,
    val roleHint: String? = null,
    /** The user themself → always `[[PERSON_ME]]`. */
    val isUser: Boolean,
) {
    /** Canonical plus aliases (non-blank, de-duplicated), longest first (code points), then by UTF-16 order. */
    fun allTerms(): List<String> =
        LinkedHashSet((listOf(canonical) + aliases).filter { Js.trim(it).isNotEmpty() }).sortedWith { a, b ->
            val la = Js.codePointLength(a)
            val lb = Js.codePointLength(b)
            if (la != lb) lb - la else a.compareTo(b)
        }
}

/**
 * D1 — Vault matcher (highest-priority detector). Folded, word-bounded; longer terms win; hits never overlap.
 * A saved name's single words ([Terms.nameParts]) match as the same entry; everyday words only in the case they were saved in.
 */
class VaultMatcher(val entries: List<VaultEntry>) {
    fun detect(text: String): List<Candidate> {
        val terms = entries.flatMap { entry -> entry.allTerms().map { it to entry } }
            .sortedWith { a, b -> Js.codePointLength(b.first) - Js.codePointLength(a.first) }
        val hits = ArrayList<Pair<TextSpan, VaultEntry>>()
        val hay = FoldedSearch.Haystack(text)
        val parts = entries.associate { it.id to Terms.nameParts(it.allTerms(), it.category, true) }
        val everyday = parts.mapValues { (_, ps) -> ps.filter { it.caseSensitive }.mapTo(HashSet()) { it.text } }
        for ((term, entry) in terms) {
            // A one-word alias that is an everyday word ("Will") matches only as written, never the verb.
            for (span in FoldedSearch.ranges(term, hay, everyday[entry.id]?.contains(term) ?: false)) {
                if (hits.none { it.first.overlaps(span) }) hits.add(span to entry)
            }
        }
        // A saved name's words on their own ("Ms Chen", "sharma", "José") are the same person (FX-03).
        for (entry in entries) {
            val ps = Terms.nameParts(entry.allTerms(), entry.category, true)
            for (part in ps) {
                for (found in FoldedSearch.ranges(part.text, hay, part.caseSensitive)) {
                    val span = withInitial(found, text, ps)
                    if (hits.none { it.first.overlaps(span) }) hits.add(span to entry)
                }
            }
        }
        hits.sortWith { a, b -> a.first.compareTo(b.first) }
        val out = ArrayList<Candidate>()
        for ((span, entry) in hits) {
            val value = text.substringOf(span) ?: continue
            out.add(
                Candidate(
                    span = span, text = value, category = entry.category, subtype = if (entry.isUser) "self" else null,
                    detector = DetectorId.VAULT, confidence = Confidence.HIGH,
                    roleHint = if (entry.isUser) "the user" else entry.roleHint, vaultEntryId = entry.id,
                ),
            )
        }
        return out
    }

    private companion object {
        val INITIAL: java.util.regex.Pattern = java.util.regex.Pattern.compile("(?:^|[^\\p{L}\\p{N}])(\\p{Lu})\\.? \\z")

        /** "M. Chen" → the initial belongs to the name when another word of the name starts with it. */
        fun withInitial(span: TextSpan, text: String, parts: List<Terms.NamePart>): TextSpan {
            val m = INITIAL.matcher(text.substring(maxOf(0, span.start - 4), span.start))
            if (!m.find()) return span
            val initial = m.group(1).lowercase()
            if (parts.none { it.text.lowercase().startsWith(initial) }) return span
            return TextSpan(span.start - (m.end() - m.start(1)), span.end)
        }
    }
}
