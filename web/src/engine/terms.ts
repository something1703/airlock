import type { Entity, PrivacyCategory } from "./types";

/** First names that are also everyday words — not checked case-sensitively as bare tokens. */
export const COMMON_WORDS = new Set([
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
]);

/** Generic words inside organisation and place names — never identifying on their own. */
export const GENERIC_PLACE_WORDS = new Set([
  "hospital", "clinic", "medical", "centre", "center", "health", "care", "general", "university", "college", "school", "academy",
  "institute", "bank", "group", "company", "corp", "corporation", "inc", "ltd", "llc", "limited", "partners", "services", "solutions",
  "logistics", "properties", "property", "management", "realty", "holdings", "international", "national", "global", "city", "county",
  "state", "north", "south", "east", "west", "new", "saint", "street", "road", "avenue", "lane", "drive", "court", "place", "park",
  "square", "apartment", "apartments", "unit", "suite", "floor", "view", "hill", "valley", "lake", "river", "church", "office",
  "department", "agency", "council", "trust", "foundation",
]);

export interface Term {
  text: string;
  check: "G1" | "G2";
  category: PrivacyCategory;
  caseSensitive: boolean;
}

const stripEdges = (w: string): string => w.replace(/^[\p{P}\p{S}]+|[\p{P}\p{S}]+$/gu, "");

const NAME_TITLES = new Set(["mr", "mrs", "ms", "miss", "mx", "dr", "prof", "sir", "madam", "dame", "shri", "smt", "sri", "mr.", "mrs.", "ms.", "dr.", "prof."]);
const TRANSLIT: Record<string, string> = { "ä": "ae", "ö": "oe", "ü": "ue", "Ä": "Ae", "Ö": "Oe", "Ü": "Ue", "ß": "ss" };
const HONORIFIC_SUFFIXES = ["ji", "saab", "sahab", "sahib", "bhai", "ben", "didi", "anna", "garu"];

export interface NamePart {
  text: string;
  /** Everyday words and two-letter names match only in the letter case they were written in ("Will", never "will"). */
  caseSensitive: boolean;
}

/**
 * The single words a name can appear as on its own (FX-03): "Kumar", "rajesh", "KUMAR" for "Rajesh Kumar". Used by the
 * Vault matcher and the pipeline to seal such mentions as the same entity, and by the egress gate to check none is left.
 * - People: every word of 2+ letters, minus titles and initials. A word is taken from a detected (non-Vault) name
 *   only if it was capitalised there, so a model that tags "my landlord" doesn't make "landlord" a name.
 * - Organisations and places: capitalised words of 4+ letters that are not generic ("Hospital", "Street").
 * Plural/possessive ("Sharmas"), German transliteration ("Mueller") and joined honorifics ("Rajeshji") are added
 * for people. Words that are also everyday words, and two-letter names, stay case-sensitive.
 */
export function nameParts(forms: Iterable<string>, category: PrivacyCategory, fromVault = false): NamePart[] {
  if (category !== "person" && category !== "org" && category !== "location") return [];
  const out = new Map<string, NamePart>();
  const add = (text: string, caseSensitive: boolean): void => {
    const prev = out.get(text);
    if (!prev) out.set(text, { text, caseSensitive });
    else if (!caseSensitive) prev.caseSensitive = false;
  };
  for (const form of forms) {
    const words = form.split(/[\s,\-\u2010-\u2015_/]+/u).map(stripEdges).filter((w) => w.length > 0);
    for (const w of words) {
      const len = [...w].length;
      const lower = w.toLowerCase();
      if (/^\p{N}+$/u.test(w) || NAME_TITLES.has(lower)) continue;
      const capital = /\p{Lu}/u.test([...w][0] ?? "");
      const cased = /\p{Lu}|\p{Ll}/u.test(w);
      if (category === "person") {
        if (len < 2) continue;
        if (cased && !capital && !fromVault) continue;
        const sensitive = cased && (len < 3 || COMMON_WORDS.has(lower) || GENERIC_PLACE_WORDS.has(lower));
        add(w, sensitive);
        if (!sensitive && len >= 4) {
          add(`${w}s`, false);
          for (const h of HONORIFIC_SUFFIXES) add(w + h, false);
        }
        const t = [...w].map((c) => TRANSLIT[c] ?? c).join("");
        if (t !== w) add(t, sensitive);
      } else {
        if (len < 4 || !capital || COMMON_WORDS.has(lower) || GENERIC_PLACE_WORDS.has(lower)) continue;
        add(w, true);
      }
    }
    // The whole name run together: "#PriyaSharma", "priyasharma.com".
    if (category === "person" && words.length >= 2) {
      const joined = words.filter((w) => !NAME_TITLES.has(w.toLowerCase())).join("");
      if ([...joined].length >= 6) add(joined, false);
    }
  }
  return [...out.values()].sort((a, b) => (a.text < b.text ? -1 : a.text > b.text ? 1 : 0));
}

/**
 * Every way an entity could still show up: whole surface forms (case-insensitive), plus for people,
 * organisations and places: contiguous sub-phrases of ≥ 2 words ("Mercy General" from "Mercy General
 * Hospital") and its single-word `nameParts`. Shared by the egress gate and generaliser validation.
 */
export function entityTerms(e: Entity): Term[] {
  const forms = [...e.surfaceForms].filter((f) => f.length >= 2);
  const named = e.category === "person" || e.category === "org" || e.category === "location";
  const parts = named ? nameParts(forms, e.category, e.vaultEntryId != null) : [];
  // A one-word form that is an everyday word ("Will", "Rose", "Mercy") is checked in the case it was written in.
  const sensitive = new Set(parts.filter((p) => p.caseSensitive).map((p) => p.text));
  const terms: Term[] = forms.map((text) => ({ text, check: "G2", category: e.category, caseSensitive: sensitive.has(text) }));
  if (!named) return terms;
  const phrases = new Set<string>();
  for (const form of forms) {
    const words = form.split(/[\s,-]+/u).map(stripEdges).filter((w) => w.length > 0);
    if (words.length >= 3) {
      for (let n = 2; n < words.length; n++) for (let i = 0; i + n <= words.length; i++) phrases.add(words.slice(i, i + n).join(" "));
    }
  }
  const all = new Set(forms);
  for (const p of [...phrases].sort()) if (!all.has(p)) terms.push({ text: p, check: "G2", category: e.category, caseSensitive: false });
  for (const part of parts) if (!all.has(part.text)) terms.push({ text: part.text, check: "G2", category: e.category, caseSensitive: part.caseSensitive });
  return terms;
}
