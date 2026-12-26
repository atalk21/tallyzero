import { describe, expect, it } from "vitest";
import { plannedAlreadyMatchesActual, plannedCentsForActual } from "./matchActual";

describe("match actual", () => {
  it("copies a non-negative actual amount in integer cents", () => {
    expect(plannedCentsForActual(12345)).toBe(12345);
    expect(plannedCentsForActual(0)).toBe(0);
  });

  it("clamps a negative actual (net refund) to zero", () => {
    expect(plannedCentsForActual(-250)).toBe(0);
  });

  it("treats planned as matched only when it equals the clamped actual", () => {
    expect(plannedAlreadyMatchesActual(500, 500)).toBe(true);
    expect(plannedAlreadyMatchesActual(400, 500)).toBe(false);
    expect(plannedAlreadyMatchesActual(0, -80)).toBe(true);
    expect(plannedAlreadyMatchesActual(80, -80)).toBe(false);
  });
});
