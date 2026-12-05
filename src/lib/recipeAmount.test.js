import { describe, expect, it } from 'vitest';
import { parseRecipeAmount } from './recipeAmount.js';

describe('parseRecipeAmount', () => {
  it.each([
    ['12,5', 12.5],
    ['12.5', 12.5],
    ['12', 12],
    [',5', 0.5],
    ['0,1234', 0.1234],
    ['', ''],
  ])('accepts %j', (value, expected) => {
    expect(parseRecipeAmount(value)).toBe(expected);
  });

  it.each(['1,234.5', '1.234,5', '2,,5', '1 234', '0x10', '1e2', '2,', '0', '-1', ' ', '9'.repeat(309)])(
    'rejects %j without converting it to a different amount',
    (value) => expect(parseRecipeAmount(value)).toBeNaN(),
  );
});
