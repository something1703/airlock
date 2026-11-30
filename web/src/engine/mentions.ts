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

const ALNUM = /[\p{L}\p{N}]/u;

/** Lower-cased letters and digits only, with the original offset of each kept unit. */
export interface Squeezed { text: string; at: number[] }

/** Exported so a caller checking many values against one text squeezes it once. */
export function squeeze(s: string): Squeezed {
  let text = "";
  const at: number[] = [];
  let off = 0;
  for (const ch of s) {
    if (ALNUM.test(ch)) {
      const f = ch.normalize("NFKD").toLowerCase();
      for (const u of f) if (ALNUM.test(u)) { text += u; for (let k = 0; k < u.length; k++) at.push(off); }
    }
    off += ch.length;
  }
  return { text, at };
}

/** "bob.smith@example.com" → "bob dot smith at example dot com", the way people spell an address out. */
const spoken = (v: string): string => v.replace(/@/g, " at ").replace(/\./g, " dot ");

/**
 * Where a contact, ID or secret shows up again in another spelling (FX-09): different separators
 * ("4111.1111.1111.1111"), another letter case, line breaks, or an email spelled out. Compared on letters and digits
 * only; a hit must start and end on a word boundary of the original text. Values shorter than 8 are skipped.
 */
export function respelledRanges(value: string, text: string, squeezed?: Squeezed): { start: number; end: number }[] {
  const hay = squeezed ?? squeeze(text);
  const out: { start: number; end: number }[] = [];
  const needles = new Set([squeeze(value).text, ...(value.includes("@") ? [squeeze(spoken(value)).text] : [])]);
  for (const needle of needles) {
    if (needle.length < 8) continue;
    let from = 0;
    for (;;) {
      const i = hay.text.indexOf(needle, from);
      if (i < 0) break;
      from = i + 1;
      const start = hay.at[i]!;
      const last = hay.at[i + needle.length - 1]!;
      const end = last + (text.codePointAt(last)! > 0xffff ? 2 : 1);
      const before = start > 0 ? text[start - 1]! : " ";
      const after = end < text.length ? text[end]! : " ";
      if (ALNUM.test(before) || ALNUM.test(after)) continue;
      if (!out.some((r) => r.start < end && start < r.end)) out.push({ start, end });
    }
  }
  return out.sort((a, b) => a.start - b.start);
}

/** Candidates for every re-spelled contact / ID / secret the rules already found, pointing at the original. */
export function expandValueMentions(text: string, candidates: readonly Candidate[]): Candidate[] {
  const taken = candidates.map((c) => c.span);
  const out: Candidate[] = [];
  let hay: Squeezed | undefined;
  for (const c of candidates) {
    if (c.category !== "contact" && c.category !== "id" && c.category !== "secret") continue;
    for (const span of respelledRanges(c.text, text, (hay ??= squeeze(text)))) {
      if (taken.some((t) => spansOverlap(t, span))) continue;
      const value = substringOf(text, span);
      if (value === null) continue;
      taken.push(span);
      out.push({ span, text: value, category: c.category, subtype: c.subtype ?? null, detector: c.detector, confidence: "high", sameAs: c.text });
    }
  }
  return out;
}
