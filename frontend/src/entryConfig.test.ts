import { describe, expect, it } from "vitest";

import { entryDefinitions, entryOrder } from "./entryConfig";

describe("entry definitions", () => {
  it("defines every entry type exactly once", () => {
    expect(entryOrder).toHaveLength(9);
    expect(new Set(entryOrder).size).toBe(entryOrder.length);
    expect(Object.keys(entryDefinitions).sort()).toEqual([...entryOrder].sort());
  });

  it("requires the core fields used by the backend", () => {
    expect(entryDefinitions.feeding.fields.find((field) => field.name === "food")?.required).toBe(
      true,
    );
    expect(
      entryDefinitions.symptom.fields.find((field) => field.name === "severity")?.required,
    ).toBe(true);
    expect(
      entryDefinitions.weight.fields.find((field) => field.name === "weight_kg")?.required,
    ).toBe(true);
  });
});


it("matches ears, symptom counts and positive decimal API fields", () => {
  const category = entryDefinitions.symptom.fields.find((f) => f.name === "category");
  expect(category?.options?.some(({ value }) => value === "ears")).toBe(true);
  expect(entryDefinitions.symptom.fields.find((f) => f.name === "count")?.max).toBe(100);
  for (const type of ["feeding", "medication", "weight"] as const) {
    const number = entryDefinitions[type].fields.find((f) => f.kind === "number");
    expect(number?.min).toBeGreaterThan(0);
    expect(number?.step).toEqual("any");
  }
});
