package app.airlock.core

/** Which gate check a term belongs to: G1 = Vault, G2 = entity. */
enum class TermCheck { G1, G2 }

/** One string that must not appear in outbound text. */
data class Term(val text: String, val check: TermCheck, val category: PrivacyCategory, val caseSensitive: Boolean)

/** Entity term expansion (port of terms.ts), shared by the egress gate and generaliser validation. */
object Terms {
    /** First names that are also everyday words — not checked case-sensitively as bare tokens. */
    val COMMON_WORDS = setOf(
        "will", "may", "june", "april", "august", "rose", "grace", "hope", "joy", "faith", "mark", "bill", "frank", "art", "sky", "river", "dawn",
        "summer", "autumn", "winter", "ray", "rich", "sunny", "honey", "page", "pat", "sue", "jack", "max", "victor", "trust", "ivy", "lily", "daisy",
        "ruby", "pearl", "amber", "crystal", "sandy", "rusty", "brook", "gay", "holly", "jean", "rob", "drew", "chase", "hunter", "mason", "cash",
        "king", "queen", "young", "white", "black", "brown", "green", "gray", "grey", "long", "little", "small", "good", "best", "street", "the",
        "and", "for", "you", "your", "our", "his", "her", "dear", "mom", "dad", "mum", "aunt", "uncle", "grandma", "mrs", "miss", "prof", "sir",
        "madam", "dame", "lord", "lady", "doctor",
        // Short or everyday words that are also names: matched only when capitalised (FX-03).
        "guy", "don", "eve", "bob", "lee", "jay", "bud", "gene", "dean", "earl", "grant", "lance", "miles", "norm", "penny", "rod", "sage", "wade",
        "ward", "reed", "cliff", "dale", "glen", "heath", "lane", "bell", "wood", "hill", "stone", "baker", "cook", "ram", "dev", "man", "van",
        "dan", "tim", "ben", "sam", "tom", "kim", "ian", "amy", "roy", "ann", "ali", "sun", "moon", "star", "love", "angel", "prince", "major",
        "christian", "china", "paris", "jordan", "chad", "georgia", "carol", "bishop", "law", "may", "gold", "silver", "day", "wise", "price",
    )

    /** Generic words inside organisation and place names — never identifying on their own. */
    val GENERIC_PLACE_WORDS = setOf(
        "hospital", "clinic", "medical", "centre", "center", "health", "care", "general", "university", "college", "school", "academy",
        "institute", "bank", "group", "company", "corp", "corporation", "inc", "ltd", "llc", "limited", "partners", "services", "solutions",
        "logistics", "properties", "property", "management", "realty", "holdings", "international", "national", "global", "city", "county",
        "state", "north", "south", "east", "west", "new", "saint", "street", "road", "avenue", "lane", "drive", "court", "place", "park",
        "square", "apartment", "apartments", "unit", "suite", "floor", "view", "hill", "valley", "lake", "river", "church", "office",
        "department", "agency", "council", "trust", "foundation",
    )

    private fun stripEdges(w: String): String = Js.trimWhere(w) { Js.isP(it) || Js.isS(it) }

    /** `form.split(/[…]+/u)` for a separator class given as a predicate on UTF-16 units. */
    private inline fun splitOn(s: String, sep: (Char) -> Boolean): List<String> {
        val out = ArrayList<String>()
        var start = 0
        var i = 0
        while (i < s.length) {
            if (sep(s[i])) {
                var j = i
                while (j < s.length && sep(s[j])) j++
                out.add(s.substring(start, i))
                start = j
                i = j
            } else i++
        }
        out.add(s.substring(start))
        return out
    }

    /** `form.split(/[\s,-]+/u)`. */
    private fun splitWords(s: String): List<String> = splitOn(s) { Js.isWhitespace(it) || it == ',' || it == '-' }

    /** `form.split(/[\s,\-\u2010-\u2015_/]+/u)`. */
    private fun splitNameWords(s: String): List<String> =
        splitOn(s) { Js.isWhitespace(it) || it == ',' || it == '-' || it in '\u2010'..'\u2015' || it == '_' || it == '/' }

    private val NAME_TITLES = setOf("mr", "mrs", "ms", "miss", "mx", "dr", "prof", "sir", "madam", "dame", "shri", "smt", "sri", "mr.", "mrs.", "ms.", "dr.", "prof.")
    private val TRANSLIT = mapOf("ä" to "ae", "ö" to "oe", "ü" to "ue", "Ä" to "Ae", "Ö" to "Oe", "Ü" to "Ue", "ß" to "ss")
    private val HONORIFIC_SUFFIXES = listOf("ji", "saab", "sahab", "sahib", "bhai", "ben", "didi", "anna", "garu")

    /** One word a name can appear as on its own. */
    data class NamePart(
        val text: String,
        /** Everyday words and two-letter names match only in the letter case they were written in ("Will", never "will"). */
        val caseSensitive: Boolean,
    )

    /**
     * The single words a name can appear as on its own (FX-03): "Kumar", "rajesh", "KUMAR" for "Rajesh Kumar". Used by the
     * Vault matcher and the pipeline to seal such mentions as the same entity, and by the egress gate to check none is left.
     * - People: every word of 2+ letters, minus titles and initials. A word is taken from a detected (non-Vault) name
     *   only if it was capitalised there, so a model that tags "my landlord" doesn't make "landlord" a name.
     * - Organisations and places: capitalised words of 4+ letters that are not generic ("Hospital", "Street").
     * Plural/possessive ("Sharmas"), German transliteration ("Mueller") and joined honorifics ("Rajeshji") are added
     * for people. Words that are also everyday words, and two-letter names, stay case-sensitive. Sorted by UTF-16 order.
     */
    fun nameParts(forms: Iterable<String>, category: PrivacyCategory, fromVault: Boolean = false): List<NamePart> {
        if (category != PrivacyCategory.PERSON && category != PrivacyCategory.ORG && category != PrivacyCategory.LOCATION) return emptyList()
        val out = HashMap<String, Boolean>()
        fun add(text: String, caseSensitive: Boolean) {
            val prev = out[text]
            if (prev == null) out[text] = caseSensitive else if (!caseSensitive) out[text] = false
        }
        for (form in forms) {
            val words = splitNameWords(form).map(::stripEdges).filter { it.isNotEmpty() }
            for (w in words) {
                val len = Js.codePointLength(w)
                val lower = w.lowercase()
                if (Js.all(w, Js::isN) || lower in NAME_TITLES) continue
                val capital = Js.isLu(w.codePointAt(0))
                val cased = Js.any(w) { Js.isLu(it) || Js.isLl(it) }
                if (category == PrivacyCategory.PERSON) {
                    if (len < 2) continue
                    if (cased && !capital && !fromVault) continue
                    val sensitive = cased && (len < 3 || lower in COMMON_WORDS || lower in GENERIC_PLACE_WORDS)
                    add(w, sensitive)
                    if (!sensitive && len >= 4) {
                        add(w + "s", false)
                        for (h in HONORIFIC_SUFFIXES) add(w + h, false)
                    }
                    val t = Js.codePoints(w).joinToString("") { TRANSLIT[it] ?: it }
                    if (t != w) add(t, sensitive)
                } else {
                    if (len < 4 || !capital || lower in COMMON_WORDS || lower in GENERIC_PLACE_WORDS) continue
                    add(w, true)
                }
            }
            // The whole name run together: "#PriyaSharma", "priyasharma.com".
            if (category == PrivacyCategory.PERSON && words.size >= 2) {
                val joined = words.filter { it.lowercase() !in NAME_TITLES }.joinToString("")
                if (Js.codePointLength(joined) >= 6) add(joined, false)
            }
        }
        return out.entries.map { NamePart(it.key, it.value) }.sortedBy { it.text }
    }

    /**
     * Every way an entity could still show up: whole surface forms (case-insensitive), plus for people,
     * organisations and places: contiguous sub-phrases of ≥ 2 words ("Mercy General" from "Mercy General Hospital")
     * and its single-word [nameParts].
     */
    fun entityTerms(e: Entity): List<Term> {
        val forms = e.surfaceForms.filter { it.length >= 2 }
        val named = e.category == PrivacyCategory.PERSON || e.category == PrivacyCategory.ORG || e.category == PrivacyCategory.LOCATION
        val parts = if (named) nameParts(forms, e.category, e.vaultEntryId != null) else emptyList()
        // A one-word form that is an everyday word ("Will", "Rose", "Mercy") is checked in the case it was written in.
        val sensitive = parts.filter { it.caseSensitive }.mapTo(HashSet()) { it.text }
        val terms = forms.mapTo(ArrayList()) { Term(it, TermCheck.G2, e.category, it in sensitive) }
        if (!named) return terms
        val phrases = LinkedHashSet<String>()
        for (form in forms) {
            val words = splitWords(form).map(::stripEdges).filter { it.isNotEmpty() }
            if (words.size >= 3) {
                for (n in 2 until words.size) {
                    var i = 0
                    while (i + n <= words.size) {
                        phrases.add(words.subList(i, i + n).joinToString(" "))
                        i++
                    }
                }
            }
        }
        val all = forms.toSet()
        for (p in phrases.sorted()) if (p !in all) terms.add(Term(p, TermCheck.G2, e.category, false))
        for (part in parts) if (part.text !in all) terms.add(Term(part.text, TermCheck.G2, e.category, part.caseSensitive))
        return terms
    }
}
