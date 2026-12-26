/** Planned amounts cannot be negative. A net refund can make Actual negative, so match to 0. */
export function plannedCentsForActual(actualCents: number): number {
  return actualCents < 0 ? 0 : actualCents;
}

export function plannedAlreadyMatchesActual(plannedCents: number, actualCents: number): boolean {
  return plannedCents === plannedCentsForActual(actualCents);
}
