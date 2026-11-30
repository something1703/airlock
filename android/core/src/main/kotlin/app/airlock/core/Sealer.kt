package app.airlock.core

import java.time.Instant

/** What kind of change the sealer (or red team) made. */
enum class ReplacementKind(val wire: String) { PLACEHOLDER("placeholder"), GENERALISED("generalised"), BLOCKED("blocked"), BUCKETED("bucketed"), REDTEAM("redteam") }

/** One change the sealer made. */
data class Replacement(
    /** Where the original text was, in the normalised input. */
    val normalisedSpan: TextSpan,
    /** Where the replacement sits in the draft. */
    val sealedSpan: TextSpan,
    val entityId: PlaceholderId?,
    val kind: ReplacementKind,
)

/** A sealed draft, before the egress gate. Lives only on device; never sent as-is (only [EgressGate.seal] output leaves). */
data class SealDraft(
    val text: String,
    val legend: List<LegendLine>,
    val replacements: List<Replacement>,
    /** Entities with their final actions and generalised phrases. */
    val entities: EntityMap,
    /** Secrets that were removed — the UI warns "Never share these". */
    val secretWarnings: List<PlaceholderId>,
    /** Vault entries the user chose to reveal this time (gate check G1 skips these). */
    val revealedVaultIds: Set<String>,
    /** Folded values the user explicitly chose to keep (gate check G3 allows these). */
    val keptValues: Set<String>,
) {
    override fun toString(): String = "SealDraft(${text.length} chars, ${legend.size} legend lines)"
}

/**
 * Stage 6 — build the sealed draft and its legend (port of sealer.ts / Sealer.swift).
 * Every mention whose entity isn't `keep` is replaced (placeholder/block → `[[ID]]`, generalise → a validated
 * phrase); Strict also buckets money. The legend has one line per placeholder present, sorted by id; `PERSON_ME`
 * is "the user"; legend lines never contain surface forms or pattern hits.
 */
class Sealer(val policy: PolicyEngine, val patterns: PatternDetector, val today: Instant = Instant.now()) {
    private class Edit(val span: TextSpan, val replacement: String, val id: PlaceholderId?, val kind: ReplacementKind)

    fun draft(
        text: NormalisedText,
        mergeResult: MergeResult,
        overrides: Map<PlaceholderId, UserOverride> = emptyMap(),
        rewrites: Map<PlaceholderId, String> = emptyMap(),
    ): SealDraft {
        val map = mergeResult.entities.clone()
        val present = mergeResult.mentions.mapTo(LinkedHashSet()) { it.entityId }
        val revealed = LinkedHashSet<String>()
        val kept = LinkedHashSet<String>()

        for (id in present) {
            var e = map[id] ?: continue
            val override = overrides[id]
            e = e.copy(action = policy.action(e, override))
            // The TypeScript mutates the entity inside the map, so validation below already sees the new action.
            map.upsert(e)
            val action = e.action
            if (action is Action.Generalise) {
                val r = rewrites[id]
                // A place is never described by the model, and other rewrites must fit the sentence (plausibleGeneral).
                val usable = r != null && e.category != PrivacyCategory.LOCATION && Generaliser.plausibleGeneral(r, e.canonical) &&
                    Generaliser.validateRewrite(r, e.canonical, map, patterns)
                e = e.copy(generalisedText = if (usable) r else Generaliser.ladderDefault(e, action.level, today))
            }
            if (e.action == Action.Keep && override != null) {
                for (f in e.surfaceForms) kept.add(FoldedSearch.fold(f))
                e.vaultEntryId?.let { if (override.revealThisTime) revealed.add(it) }
            }
            map.upsert(e)
        }

        val edits = ArrayList<Edit>()
        for (m in mergeResult.mentions) {
            val e = map[m.entityId] ?: continue
            when (e.action) {
                Action.Keep -> {}
                Action.Placeholder -> edits.add(Edit(m.span, Placeholders.token(e.id), e.id, ReplacementKind.PLACEHOLDER))
                Action.Block -> edits.add(Edit(m.span, Placeholders.token(e.id), e.id, ReplacementKind.BLOCKED))
                is Action.Generalise -> edits.add(Edit(m.span, afterArticle(text.text, m.span.start, e.generalisedText ?: "something"), e.id, ReplacementKind.GENERALISED))
            }
        }
        if (policy.bucketsMoney) {
            for (hit in Money.findMoney(text.text)) {
                if (edits.none { it.span.overlaps(hit.span) }) edits.add(Edit(hit.span, hit.bucket, null, ReplacementKind.BUCKETED))
            }
        }
        edits.sortWith { a, b -> if (a.span.start != b.span.start) a.span.start - b.span.start else a.span.end - b.span.end }

        val out = StringBuilder(text.text.length)
        var cursor = 0
        val replacements = ArrayList<Replacement>()
        for (edit in edits) {
            if (edit.span.start < cursor) continue
            out.append(text.text, cursor, edit.span.start)
            val start = out.length
            out.append(edit.replacement)
            replacements.add(Replacement(edit.span, TextSpan(start, out.length), edit.id, edit.kind))
            cursor = edit.span.end
        }
        out.append(text.text, cursor, text.text.length)

        val placeholderIds = replacements
            .filter { (it.kind == ReplacementKind.PLACEHOLDER || it.kind == ReplacementKind.BLOCKED) && !it.entityId.isNullOrEmpty() }
            .mapNotNullTo(LinkedHashSet()) { it.entityId }
            .sortedWith(Placeholders.ORDER)
        val legend = ArrayList<LegendLine>()
        for (id in placeholderIds) {
            val e = map[id] ?: continue
            legend.add(LegendLine(id, legendDescription(e, map)))
        }
        val secretWarnings = placeholderIds.filter { map[it]?.action == Action.Block }
        return SealDraft(out.toString(), legend, replacements, map, secretWarnings, revealed, kept)
    }

    fun legendDescription(e: Entity, map: EntityMap): String {
        if (Placeholders.isMe(e.id)) return "the user"
        if (e.category == PrivacyCategory.SECRET) return "a secret the user should not share"
        if (!e.roleHint.isNullOrEmpty()) {
            val hint = rewriteRole(e.roleHint)
            if (passesMiniGate(hint, map)) return hint
        }
        return (if (!e.subtype.isNullOrEmpty()) BY_SUBTYPE[e.subtype] else null) ?: GENERIC.getValue(e.category)
    }

    /**
     * A role hint is only used if every word is in the shared role vocabulary (`packs/roles.json`, FX-07) — so no
     * free text from the model or a Vault entry ("oncologist at Tata Memorial Mumbai") reaches the cloud — and, as
     * before, it names nobody and matches no pattern.
     */
    fun passesMiniGate(hint: String, map: EntityMap): Boolean {
        if (hint.isEmpty() || Js.splitWhitespace(hint).size > 6 || hint.contains("[[")) return false
        if (!isRoleVocabulary(hint)) return false
        val hay = FoldedSearch.Haystack(hint)
        for (e in map.sorted()) {
            for (form in e.surfaceForms) if (form.length >= 2 && FoldedSearch.ranges(form, hay).isNotEmpty()) return false
        }
        return patterns.detect(hint).none { it.category != PrivacyCategory.DATE }
    }

    companion object {
        private val ARTICLE_BEFORE = Js.pattern("(?:^|[^\\p{L}])(?:the|a|an|my|our|his|her|their|this|that) $", ignoreCase = true)
        private val LEADING_ARTICLE = Js.pattern("^(?:the|a|an) ", ignoreCase = true)

        /** "at the Jewel-Osco" + "an organisation" → "at the organisation", not "at the an organisation". */
        fun afterArticle(text: String, start: Int, replacement: String): String {
            if (!ARTICLE_BEFORE.matcher(text.substring(maxOf(0, start - 8), start)).find()) return replacement
            val m = LEADING_ARTICLE.matcher(replacement)
            return if (m.find()) replacement.substring(m.end()) else replacement
        }
        private val GENERIC = mapOf(
            PrivacyCategory.PERSON to "a person mentioned in the message",
            PrivacyCategory.ORG to "an organisation mentioned in the message",
            PrivacyCategory.LOCATION to "a place mentioned in the message",
            PrivacyCategory.CONTACT to "contact details",
            PrivacyCategory.ID to "an ID or reference number",
            PrivacyCategory.DATE to "a date",
            PrivacyCategory.HEALTH to "a health detail",
            PrivacyCategory.SECRET to "a secret the user should not share",
            PrivacyCategory.QUASI to "a detail",
        )

        /** Fixed legend lines by pattern subtype (FX-07), so the cloud can tell an email from a phone number. */
        private val BY_SUBTYPE = mapOf(
            "email" to "an email address", "upi" to "a payment ID", "phone" to "a phone number", "url" to "a web link", "handle" to "a username or handle",
            "card" to "a card number", "iban" to "a bank account number", "account" to "a bank account number", "national_id" to "an ID number",
            "ssn" to "an ID number", "passport" to "a passport number", "plate" to "a vehicle registration", "reference" to "a reference number",
            "postcode" to "a postal code", "address" to "an address", "unit" to "a flat or unit number", "dob" to "a date of birth",
        )

        /** Every word (apostrophe-s removed, lower-cased) is a listed role word. */
        fun isRoleVocabulary(hint: String): Boolean {
            val roles = PatternPacks.ROLE_WORDS
            val words = Js.words(hint.lowercase())
            return words.isNotEmpty() && words.all { w -> w in roles || (if (w.endsWith("'s") || w.endsWith("’s")) w.substring(0, w.length - 2) else w) in roles }
        }

        private val THE_WRITER = Regex("the writer", RegexOption.IGNORE_CASE)

        /** "the writer's landlord" → "the user's landlord"; "my landlord" → "the user's landlord"; "me" → "the user". */
        fun rewriteRole(raw: String): String {
            var s = Js.trimWhere(raw) { Js.isWhitespace(it) || it == '.'.code }
            val lower = s.lowercase()
            if (lower in setOf("me", "myself", "self", "the writer", "writer", "i", "the user")) return "the user"
            for ((prefix, replacement) in listOf("the writer's " to "the user's ", "the writer’s " to "the user's ", "writer's " to "the user's ", "my " to "the user's ")) {
                if (lower.startsWith(prefix)) return replacement + s.substring(minOf(prefix.length, s.length))
            }
            s = THE_WRITER.replace(s, "the user")
            val articles = listOf("the ", "a ", "an ", "someone", "their ")
            if (articles.none { s.lowercase().startsWith(it) }) s = "the user's $s"
            return s
        }
    }
}
