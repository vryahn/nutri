import { useState } from 'react';
import { nutritionNumber, round } from '../lib/domain.js';
import { flOzToMl, gToOz, mlToFlOz, ozToG } from '../lib/i18n.js';
import { parseRecipeAmount } from '../lib/recipeAmount.js';

function gramsFromAmount(text, unit, density) {
  const amount = parseRecipeAmount(text);
  if (amount === '') return '';
  let grams = amount;
  if (unit === 'oz') grams = round(ozToG(amount), 1);
  if (unit === 'ml') grams = round(amount * density, 1);
  if (unit === 'floz') grams = round(flOzToMl(amount) * density, 1);
  return Number.isFinite(grams) && grams > 0 ? grams : NaN;
}

function displayAmount(grams, unit, density) {
  if (grams === '' || grams == null || Number.isNaN(grams)) return '';
  if (unit === 'oz') return round(gToOz(grams), 2);
  if (unit === 'ml') return round(grams / density, 1);
  if (unit === 'floz') return round(mlToFlOz(grams / density), 2);
  return grams;
}

export default function RecipeAmountInput({ grams, unit, density, onGrams, ...inputProps }) {
  const [draft, setDraft] = useState(null);
  // Keep what the user typed, including incomplete decimals, but use the
  // canonical grams when a different unit or an external update supplies the value.
  const value = draft && Object.is(grams, draft.grams) && (draft.unit === unit || Number.isNaN(grams))
    ? draft.text
    : displayAmount(grams, unit, density);

  return (
    <input
      {...inputProps}
      type="text"
      inputMode="decimal"
      aria-invalid={(grams !== '' && grams != null && !(nutritionNumber(grams) > 0)) || undefined}
      value={value}
      onChange={(event) => {
        const text = event.target.value;
        const grams = gramsFromAmount(text, unit, density);
        setDraft({ unit, grams, text });
        onGrams(grams);
      }}
    />
  );
}
