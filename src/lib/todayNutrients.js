import { classifyNutrient, entryNutrients, impliedBounds, microCoverageForEntries, sodiumIsLow } from './domain.js';

export const TODAY_MACROS = ['kcal', 'protein_g', 'carbs_g', 'fat_g'];

export function todayNutrientAssessment(key, value, coverage, target, { goal, hasFood, bounds }) {
  if (coverage === 'complete') {
    return { status: classifyNutrient(key, value, target, { goal, hasFood, bounds }), aboveCeiling: false, showDeviation: true };
  }
  const ceiling = bounds?.max ?? impliedBounds(key, target, goal).max;
  const partial = coverage === 'partial' && hasFood && value != null;
  const aboveCeiling = partial && ceiling != null && value > ceiling;
  const lowSodium = partial && key === 'sodio_mg' && sodiumIsLow(value, hasFood);
  return { status: aboveCeiling || lowSodium ? 'danger' : null, aboveCeiling, showDeviation: false };
}

export function todayNutrients(keys, foodEntries, waterEntries = [], preview = null) {
  // Replace an edited entry before summing so removing its last known value
  // restores unknown coverage instead of leaving a synthetic zero.
  const foods = preview ? [
    ...foodEntries.filter((entry) => entry.id !== preview.minus?.id),
    entryNutrients({ grams: preview.grams }, preview.meta),
  ] : foodEntries;
  const entries = [...foods, ...waterEntries];
  const totals = { __coverage: {} };
  for (const key of keys) {
    const macro = TODAY_MACROS.includes(key);
    let sum = null;
    let known = 0;
    // Plain water contributes declared micros but is excluded from the food macros.
    for (const entry of macro ? foods : entries) {
      const value = macro ? entry[key] : entry.micros?.[key];
      if (value == null || value === '' || !Number.isFinite(Number(value))) continue;
      sum = (sum ?? 0) + Number(value);
      known++;
    }
    totals[key] = macro && foods.length === 0 ? 0 : sum;
    totals.__coverage[key] = macro
      ? known === foods.length ? 'complete' : known ? 'partial' : 'unknown'
      : microCoverageForEntries(entries, key);
  }
  return totals;
}
