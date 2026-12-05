import { nutritionNumber } from './domain.js';

// A single decimal separator is accepted. Grouping and scientific notation are
// invalid so a malformed draft cannot turn into a different weight on save.
export function parseRecipeAmount(value) {
  if (value === '') return '';
  if (!/^(?:\d+(?:[.,]\d+)?|[.,]\d+)$/.test(value.trim())) return NaN;
  const amount = nutritionNumber(value);
  return amount > 0 ? amount : NaN;
}
