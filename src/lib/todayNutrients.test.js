import { describe, expect, it } from 'vitest';
import { todayNutrientAssessment, todayNutrients, TODAY_MACROS } from './todayNutrients.js';

const KEYS = [...TODAY_MACROS, 'sodio_mg', 'potasio_mg'];
const KNOWN = { id: 'known', kcal: 150, protein_g: 12, carbs_g: 0, fat_g: 8,
  micros: { sodio_mg: 80, potasio_mg: 0 }, micros_complete: { sodio_mg: true, potasio_mg: true } };
const UNKNOWN = { id: 'offline-recipe', kcal: null, protein_g: null, carbs_g: null, fat_g: null, micros: {}, micros_complete: {} };

describe('Hoy nutrient coverage', () => {
  it('evaluates a complete zero against a floor and keeps partial sums from implying deficits', () => {
    const limits = { hasFood: true, bounds: { min: 1500, max: 2300 } };
    expect(todayNutrientAssessment('sodio_mg', 0, 'complete', 2300, limits)).toEqual({
      status: 'danger', aboveCeiling: false, showDeviation: true,
    });
    expect(todayNutrientAssessment('potasio_mg', 0, 'complete', 2300, limits).status).toBe('danger');
    expect(todayNutrientAssessment('sodio_mg', 0, 'partial', 2300, limits)).toEqual({
      status: 'danger', aboveCeiling: false, showDeviation: false,
    });
    expect(todayNutrientAssessment('sodio_mg', 2400, 'partial', 2300, limits)).toEqual({
      status: 'danger', aboveCeiling: true, showDeviation: false,
    });
    expect(todayNutrientAssessment('potasio_mg', 0, 'partial', 2300, limits)).toEqual({
      status: null, aboveCeiling: false, showDeviation: false,
    });
  });
  it('distinguishes an empty day, a day with no known macros, and explicit zero', () => {
    expect(todayNutrients(KEYS, [])).toMatchObject({
      kcal: 0, protein_g: 0, __coverage: { kcal: 'complete', protein_g: 'complete' },
    });
    expect(todayNutrients(KEYS, [UNKNOWN])).toMatchObject({
      kcal: null, protein_g: null, carbs_g: null, __coverage: { kcal: 'unknown', carbs_g: 'unknown' },
    });
    expect(todayNutrients(KEYS, [KNOWN])).toMatchObject({ carbs_g: 0, __coverage: { carbs_g: 'complete' } });
  });

  it('shows observed sums as partial, including genuine zero and water micros', () => {
    const water = { kcal: 0, micros: { sodio_mg: 10 }, micros_complete: { sodio_mg: true } };
    expect(todayNutrients(KEYS, [KNOWN, UNKNOWN], [water])).toMatchObject({
      kcal: 150, protein_g: 12, carbs_g: 0, sodio_mg: 90, potasio_mg: 0,
      __coverage: { kcal: 'partial', protein_g: 'partial', carbs_g: 'partial', sodio_mg: 'partial', potasio_mg: 'partial' },
    });
    expect(todayNutrients(KEYS, [UNKNOWN], [water]).__coverage.kcal).toBe('unknown');
  });

  it('previews unavailable metadata without treating an unknown draft as zero', () => {
    expect(todayNutrients(KEYS, [KNOWN], [], { grams: 150, meta: null })).toMatchObject({
      kcal: 150, __coverage: { kcal: 'partial' },
    });
    expect(todayNutrients(KEYS, [KNOWN, UNKNOWN], [], { grams: 150, meta: null, minus: KNOWN })).toMatchObject({
      kcal: null, sodio_mg: null, __coverage: { kcal: 'unknown', sodio_mg: 'unknown' },
    });
  });

  it('previews the actual scaled nutrition and retains independently partial micros', () => {
    const recipe = { ...KNOWN, kcal: 125, micros_complete: { potasio_mg: true } };
    expect(todayNutrients(KEYS, [KNOWN], [], { grams: 150, meta: recipe, minus: KNOWN })).toMatchObject({
      kcal: 187.5, protein_g: 18, sodio_mg: 120, potasio_mg: 0,
      __coverage: { kcal: 'complete', sodio_mg: 'partial', potasio_mg: 'complete' },
    });
  });
});
