import { it, expect } from "vitest";
import { ranges } from "../src/engine";
it("FX-04 Indic names match on whole words; Latin accents still fold", () => {
  expect(ranges("शर्मा","शर्मा जी").length).toBe(1);
  expect(ranges("বিজয়া","বিজয়া বলল").length).toBe(1);
  expect(ranges("கவிதா","கவிதா வந்தாள்").length).toBe(1);
  expect(ranges("राम","रोम और रीमा और रम").length).toBe(0);
  expect(ranges("Jose Garcia","José García came").length).toBe(1);
});
it("a needle starting outside the BMP that fails the boundary check terminates", () => {
  expect(ranges("𠮷田", "𠮷田さん")).toEqual([]);
  expect(ranges("𠮷田", "𠮷田 さん").length).toBe(1);
});
