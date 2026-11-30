// spec/fixtures/redteam.json — the red-team inputs with the reference engine's exact output, so the Swift and
// Kotlin engines can be held to the same behaviour (docs/13-FIX-PLAN.md). Regenerate after an intended change:
//   UPDATE_REDTEAM_FIXTURES=1 npx vitest run tests/redteam-fixtures.test.ts
import { readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { describe, expect, it } from "vitest";
import { seal, vaultEntry, type ModelItem } from "./redteamHarness";
import { repoRoot } from "./support";
import type { VaultEntry } from "../src/engine";

const VAULT: VaultEntry[] = [
  vaultEntry("me", "Maya Chen", ["Maya"], "person", true),
  vaultEntry("v1", "Priya Sharma", ["Priya"], "person", false, "my sister"),
  vaultEntry("v2", "José García", [], "person", false, "my landlord"),
  vaultEntry("v3", "Anne-Marie O'Brien", ["Anne-Marie"], "person", false, "my boss"),
  vaultEntry("v4", "Mercy General Hospital", ["Mercy General"], "org", false, "my employer"),
  vaultEntry("v6", "राहुल वर्मा", [], "person", false, "my cousin"),
  vaultEntry("v7", "Zoë Müller", [], "person", false, "my doctor"),
  vaultEntry("v8", "Will Rose", [], "person", false, "my manager"),
];
const person = (text: string, extra: Partial<ModelItem> = {}): ModelItem => ({ text, type: "PERSON", confidence: "high", ...extra });

interface Input { name: string; text: string; vault?: boolean; items?: ModelItem[] | null; dial?: "open" | "balanced" | "strict" }
const INPUTS: Input[] = [
  { name: "vault surname alone", text: "Regards, M. Chen / Ms Chen", vault: true },
  { name: "vault surname with title", text: "Mr. García raised the rent. José raised it again.", vault: true },
  { name: "vault plural possessive", text: "the Sharmas' house", vault: true },
  { name: "vault hyphen as space", text: "Anne Marie O'Brien said no.", vault: true },
  { name: "vault umlaut transliterated", text: "Dr Zoe Mueller saw me.", vault: true },
  { name: "vault hashtag joined", text: "#PriyaSharma is trending", vault: true },
  { name: "vault name in a slug", text: "see https://example.com/team/priya-sharma", vault: true },
  { name: "vault everyday-word name keeps the verb", text: "Will will call rose garden. Then Rose and will left. Have mercy, the Mercy ICU.", vault: true },
  { name: "vault devanagari", text: "कल राहुल वर्मा आया था। वर्मा जी से पूछो।", vault: true },
  { name: "detected surname other case", text: "Rajesh Kumar hit me. later kumar denied it. Signed: KUMAR", items: [person("Rajesh Kumar")] },
  { name: "detected first name lower-case and filename", text: "Rajesh Kumar hit me. then rajesh ran. See rajesh_kumar.pdf", items: [person("Rajesh Kumar")] },
  { name: "detected plural and honorific", text: "Rajesh Kumar called. The Kumars and Rajeshji agreed.", items: [person("Rajesh Kumar")] },
  { name: "two-letter surname stays case-sensitive", text: "Li Wei called. Then Li left; li is a unit.", items: [person("Li Wei")] },
  { name: "a lower-case role is not a name", text: "My landlord called the landlord office.", items: [person("My landlord")] },
  { name: "devanagari model name parts", text: "प्रिया शर्मा मेरी बहन है। शर्मा जी नाराज़ हैं। प्रिया ने कहा।", items: [person("प्रिया शर्मा")] },
  { name: "model span with a title", text: "Rajesh Kumar hit me.", items: [person("Mr. Rajesh Kumar")] },
  { name: "model span across a line break", text: "I met Rajesh\nKumar yesterday.", items: [person("Rajesh Kumar")] },
  { name: "model span without diacritics", text: "I met José García yesterday.", items: [person("Jose Garcia")] },
  { name: "model type label by containment", text: "Rajesh Kumar hit me.", items: [{ text: "Rajesh Kumar", type: "FULL_NAME", confidence: "high" }] },
  { name: "model label email address is a contact", text: "Write to the desk at front office.", items: [{ text: "front office", type: "EMAIL ADDRESS", confidence: "high" }] },
  { name: "respelled value after a non-BMP letter", text: "𝒜𝒷 card 4111 1111 1111 1111 again 4111.1111.1111.1111" },
  { name: "model item not in the text", text: "The heater is broken.", items: [person("Sunil Verma")] },
  { name: "model unusable label on a name", text: "Rajesh Kumar hit me.", items: [{ text: "Rajesh Kumar", type: "THING", confidence: "high" }] },
  { name: "model dob beats a date pattern", text: "Patient, F, 04/03/1989, presents with rash.", items: [{ text: "04/03/1989", type: "DOB", confidence: "high" }] },
  { name: "model duration is not a date", text: "My lease says repairs within 14 days.", items: [{ text: "14 days", type: "DATE", confidence: "high" }] },
  { name: "model amount is not an id", text: "I pay $1,850 a month.", items: [{ text: "$1,850", type: "ID", confidence: "high" }] },
  { name: "free-text role stays out of the legend", text: "Dr Mehta treats me.", items: [person("Dr Mehta", { role: "the writer's oncologist at Tata Memorial Mumbai" })] },
  { name: "role from the vocabulary", text: "Dr Mehta treats me. Asha Rao lives next door.", items: [person("Dr Mehta", { role: "the writer's doctor" }), person("Asha Rao", { role: "my neighbour" })] },
  { name: "typed contact legends", text: "Mail raj.patel@example.com or call +91 98765 43210, or pay rahul.verma@okhdfcbank." },
  { name: "card repeated with dots", text: "Card 4111 1111 1111 1111. Typed again: 4111.1111.1111.1111" },
  { name: "spelled-out email", text: "Email bob.smith@example.com (bob dot smith at example dot com)" },
  { name: "ssn with en dashes", text: "SSN 123-45-6789, also written 123–45–6789" },
  { name: "lower-case iban", text: "IBAN GB82 WEST 1234 5698 7654 32 = gb82west12345698765432" },
  { name: "devanagari digits phone", text: "मेरा नंबर ९८७६५४३२१० है" },
  { name: "url without scheme", text: "see linkedin.com/in/rahul-verma-8823 and example.com for docs" },
  { name: "url credentials", text: "ftp://rahul:hunter2@files.example.com/home/rahul" },
  { name: "accented email", text: "Write to josé.garcía@example.com" },
  { name: "pan lower-case and gstin", text: "pan abcpe1234f, GSTIN 27ABCPE1234F1Z5" },
  { name: "indian pin after a place", text: "I live in Jodhpur 342001 near the fort." },
  { name: "indian pin code is a place", text: "PIN code 342001" },
  { name: "dob in words", text: "I was born on 4th of March 1989. Born in 1989, a 37-year-old." },
  { name: "otp near log in", text: "Use 482913 to log in to my SBI account" },
  { name: "password then an ordinary word", text: "My password is hunter2 which I set last week. my wifi pass is Tr0ub4dor&3" },
  { name: "jwt", text: "token eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0In0.c2lnbmF0dXJlLXZhbHVlLWhlcmU" },
  { name: "fake placeholder is ordinary text", text: "Rajesh Kumar hit me. See [[KUMAR_1]].", items: [person("Rajesh Kumar")] },
  { name: "look-alike and invisible characters", text: "I met Prıya and Pri⁥ya.", vault: true },
  { name: "signature the model missed", text: "The heater is broken and I need this fixed. - Maya Chen" },
  { name: "sign-off on its own line", text: "Please send someone this week.\nThanks,\nDaniel Okafor" },
  { name: "thanks team is not a signature", text: "See you Tuesday. Thanks, Team" },
  { name: "no doubled article, place uses a fixed phrase", text: "I work nights at the Jewel-Osco on Southport.", items: [{ text: "Jewel-Osco", type: "ORG", confidence: "high" }, { text: "Southport", type: "LOCATION", confidence: "high" }] },
  { name: "ordinary text is left alone", text: "Team, the Q3 offsite moves from Friday to Tuesday. Order 12 pizzas for 150 people. The pass is valid until June. Twitter is down again. Budget 250000 rupees, version 2.10.4." },
  { name: "rules only", text: "Hi Raj, the heater at 2231 W Belmont Ave, Apt 3B has been broken since Nov 2. Call 312-555-0147.", items: null },
  { name: "strict buckets money", text: "Rajesh Kumar owes me $1,850 since 04/03/2024.", items: [person("Rajesh Kumar")], dial: "strict" },
];

const PATH = join(repoRoot, "spec/fixtures/redteam.json");

async function build(): Promise<unknown> {
  const cases = [];
  for (const i of INPUTS) {
    const r = await seal(i.text, { vault: i.vault ? VAULT : [], items: i.items === undefined ? [] : i.items, dial: i.dial ?? "balanced" });
    cases.push({
      name: i.name, dial: i.dial ?? "balanced", text: i.text, vault: i.vault ? VAULT : [],
      // What the mock on-device model returns for detect.v1 (`null` = model unavailable).
      modelItems: i.items === undefined ? [] : i.items,
      expectedText: r.res.draft.text,
      expectedLegend: r.res.draft.legend.map((l) => [l.placeholder, l.description]),
      expectedReasons: r.reasons,
      gatePasses: !r.blocked,
    });
  }
  return {
    description: "Red-team inputs (docs/12-REVIEW.md) with the reference engine's output. Generated by web/tests/redteam-fixtures.test.ts with UPDATE_REDTEAM_FIXTURES=1; today = 2026-11-20; gen.v1 mock returns {\"rewrite\":\"a general thing\"}, attack.v1 returns no guesses.",
    cases,
  };
}

describe("spec/fixtures/redteam.json", () => {
  it("matches the reference engine", async () => {
    const built = JSON.stringify(await build(), null, 2) + "\n";
    if (process.env.UPDATE_REDTEAM_FIXTURES) writeFileSync(PATH, built);
    expect(readFileSync(PATH, "utf8")).toBe(built);
  });
});
