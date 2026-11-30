import { ranges } from "./foldedSearch";
import { nameParts } from "./terms";
import { type Candidate, type PrivacyCategory, compareSpans, spansOverlap, substringOf } from "./types";

/** One "always protect" entry the user saved. Stored only on device, encrypted (INV-6). */
export interface VaultEntry {
  id: string;
  canonical: string;
  aliases: string[];
  category: PrivacyCategory;
  roleHint?: string | null;
  /** The user themself → always `[[PERSON_ME]]`. */
  isUser: boolean;
}

/** Canonical plus aliases, longest first. */
export function allTerms(e: VaultEntry): string[] {
  return [...new Set([e.canonical, ...e.aliases].filter((t) => t.trim().length > 0))].sort((a, b) => {
    const la = [...a].length;
    const lb = [...b].length;
    return la !== lb ? lb - la : a < b ? -1 : a > b ? 1 : 0;
  });
}

/** "M. Chen" → the initial belongs to the name when another word of the name starts with it. */
function withInitial(span: { start: number; end: number }, text: string, parts: readonly { text: string }[]): { start: number; end: number } {
  const m = /(?:^|[^\p{L}\p{N}])(\p{Lu})\.? $/u.exec(text.slice(Math.max(0, span.start - 4), span.start));
  if (!m) return span;
  const initial = m[1]!.toLowerCase();
  if (!parts.some((p) => p.text.toLowerCase().startsWith(initial))) return span;
  return { start: span.start - (m[0].length - m[0].indexOf(m[1]!)), end: span.end };
}

/** D1 — Vault matcher (highest-priority detector). Folded, word-bounded; longer terms win. */
export class VaultMatcher {
  constructor(readonly entries: readonly VaultEntry[]) {}

  detect(text: string): Candidate[] {
    const terms = this.entries
      .flatMap((entry) => allTerms(entry).map((term) => ({ term, entry })))
      .sort((a, b) => [...b.term].length - [...a.term].length);
    const hits: { span: { start: number; end: number }; entry: VaultEntry }[] = [];
    const everyday = new Map(this.entries.map((e) => [e.id, new Set(nameParts(allTerms(e), e.category, true).filter((p) => p.caseSensitive).map((p) => p.text))]));
    for (const { term, entry } of terms) {
      // A one-word alias that is an everyday word ("Will") matches only as written, never the verb.
      for (const span of ranges(term, text, everyday.get(entry.id)?.has(term) ?? false)) {
        if (!hits.some((h) => spansOverlap(h.span, span))) hits.push({ span, entry });
      }
    }
    // A saved name's words on their own ("Ms Chen", "sharma", "José") are the same person (FX-03).
    for (const entry of this.entries) {
      const parts = nameParts(allTerms(entry), entry.category, true);
      for (const part of parts) {
        for (const found of ranges(part.text, text, part.caseSensitive)) {
          const span = withInitial(found, text, parts);
          if (!hits.some((h) => spansOverlap(h.span, span))) hits.push({ span, entry });
        }
      }
    }
    hits.sort((a, b) => compareSpans(a.span, b.span));
    const out: Candidate[] = [];
    for (const { span, entry } of hits) {
      const value = substringOf(text, span);
      if (value === null) continue;
      out.push({
        span, text: value, category: entry.category, subtype: entry.isUser ? "self" : null, detector: "vault", confidence: "high",
        roleHint: entry.isUser ? "the user" : (entry.roleHint ?? null), vaultEntryId: entry.id,
      });
    }
    return out;
  }
}
