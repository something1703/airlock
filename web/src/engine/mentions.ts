import { ranges } from "./foldedSearch";
import { nameParts } from "./terms";
import { type Candidate, type EntityMap, mustNotEgress, spansOverlap, substringOf } from "./types";

/**
 * FX-03 — a detected name's words on their own are the same entity. After detection, every person, organisation and
 * place found in this message (by the model or the user) or already known in the thread is searched for again by its
 * `nameParts`, in any letter case ("later kumar denied it", "Signed: KUMAR", "rajesh_kumar.pdf"). Each new hit becomes
 * a candidate pointing at the full name (`sameAs`), so the merger files it under the same placeholder.
 * Vault names are handled by the Vault matcher itself. Hits never overlap an existing candidate.
 */
export function expandNameMentions(text: string, candidates: readonly Candidate[], existing: EntityMap): Candidate[] {
  const sources: { canonical: string; category: Candidate["category"]; forms: string[]; role: string | null }[] = [];
  for (const c of candidates) {
    if (c.detector === "vault" || c.detector === "pattern") continue;
    if (c.category !== "person" && c.category !== "org" && c.category !== "location") continue;
    sources.push({ canonical: c.text, category: c.category, forms: [c.text], role: c.roleHint ?? null });
  }
  for (const e of existing.sorted()) {
    if (e.vaultEntryId != null || !mustNotEgress(e.action)) continue;
    if (e.category !== "person" && e.category !== "org" && e.category !== "location") continue;
    sources.push({ canonical: e.canonical, category: e.category, forms: [...e.surfaceForms], role: e.roleHint ?? null });
  }
  const taken = candidates.map((c) => c.span);
  const out: Candidate[] = [];
  for (const s of sources) {
    for (const part of nameParts(s.forms, s.category)) {
      for (const span of ranges(part.text, text, part.caseSensitive)) {
        if (taken.some((t) => spansOverlap(t, span))) continue;
        const value = substringOf(text, span);
        if (value === null) continue;
        taken.push(span);
        out.push({ span, text: value, category: s.category, subtype: s.category === "location" ? "place" : null, detector: "llm", confidence: "high", roleHint: s.role, sameAs: s.canonical });
      }
    }
  }
  return out.sort((a, b) => a.span.start - b.span.start || a.span.end - b.span.end);
}
