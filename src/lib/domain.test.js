import { describe, it, expect } from 'vitest';
import {
  computeRecipePer100g, groupRecipeIngredients, sodiumPeriodAssessment, resolveTarget, coupledBandMacros, weekdayOf, kcalFromMacros, kcalSuspicious,
  macrosImplausible, componentsInconsistent, dayCompleteness, bayesAdherence,
  reorderLabels, eanChecksumValid, cleanNumericMap,
  nutrientKind, classifyBullseye, classifyKcal, classifyFloor, classifyBand,
  classifyCeiling, classifySodium, sodiumIsLow, sodiumIsHigh,
  SODIUM_FLOOR_MG, SODIUM_CEILING_MG,
  DASH_VARS_BY_KEY, axisUnits, buildDashSeries, dashVarTarget,
  autoAgg, resolveAgg, reduceBucket, bucketRows, mergeFoodResults, normalizeTo100, recipeWeightFromEstimate,
  cleanBounds, classifyBounds, classifyNutrient, impliedBounds, effectiveBound, draftToRows,
  entryNutrients, isWaterEntry, isWaterSentinel, waterSummary, lastWaterEntry, knownMicros, microCoverage, microCoverageForEntries,
  potentialDuplicateEntryIds,
  addDaysISO, cleanRules, evalRules, DEFICIT_RATE_CAP, phaseList, targetPhases, targetResolution,
} from './domain.js';

describe('potential duplicate journal entries', () => {
  const row = { id: 'original', food_id: 'oats', day: '2026-12-14', meal_label_id: 'breakfast', grams: 120,
    created_at: '2026-12-14T11:00:00Z' };

  it('marks both IDs at the inclusive 30-minute boundary and handles offsets', () => {
    const second = { ...row, id: 'second', created_at: '2026-12-14T06:30:00-05:00' };
    expect(potentialDuplicateEntryIds([second, row])).toEqual(new Set(['original', 'second']));
    expect(potentialDuplicateEntryIds([row, { ...second, created_at: '2026-12-14T11:30:00.000001+00:00' }]).size).toBe(0);
  });

  it('matches recipes, including entries without labels, and checks every part of the identity', () => {
    const recipe = { ...row, food_id: null, recipe_id: row.food_id, meal_label_id: null };
    expect(potentialDuplicateEntryIds([recipe, { ...recipe, id: 'second' }])).toEqual(new Set(['original', 'second']));
    for (const other of [row, { ...row, id: '' }, { ...recipe, id: 'other' }, { ...row, id: 'other', food_id: 'rice' },
      { ...row, id: 'other', day: '2026-12-15' }, { ...row, id: 'other', meal_label_id: 'archived-label' },
      { ...row, id: 'other', grams: 120.01 }]) {
      expect(potentialDuplicateEntryIds([row, other]).size).toBe(0);
    }
  });

  it('skips unknown weight or time and skips plain water', () => {
    for (const portion of [{ ...row, grams: null }, { ...row, grams: 0 }, { ...row, created_at: null },
      { ...row, created_at: row.day }, { ...row, created_at: '2026-12-14T11:00:00' },
      { ...row, created_at: '2026-12-14T11:00:00Zjunk' }, { ...row, food_id: 'configured-water' },
      { ...row, food_id: 'historical-water', kcal: 0, micros: { agua_ml: row.grams } }]) {
      expect(potentialDuplicateEntryIds([portion, { ...portion, id: 'other' }], 'configured-water').size).toBe(0);
    }
  });
});

describe('journal water entries', () => {
  it('separates plain water by ID or nutrition from observed water in meals', () => {
    const first = '2026-01-01';
    const second = '2026-01-02';
    const entries = [
      { day: first, food_id: 'preferred', grams: 250.5, kcal: null },
      { day: second, food_id: 'legacy', grams: 350, kcal: 0, micros: { agua_ml: 350, calcio_mg: 0 } },
      { day: second, recipe_id: 'soup', grams: 175, kcal: 0, micros: { agua_ml: 175 } },
      { day: second, food_id: 'drink', grams: 75, kcal: 0, carbs_g: 0.01, micros: { agua_ml: 75 } },
    ];
    const totals = [{ day: first, micros: {} }, { day: second, micros: { agua_ml: 600 }, micros_complete: { agua_ml: true } }];
    expect(waterSummary(entries, totals, 'preferred')).toEqual({ plainMl: 600.5, plainDays: 2, totalMl: 600, totalCoverage: 'partial' });
    expect(waterSummary(entries, totals, null)).toMatchObject({ plainMl: 350, plainDays: 1 });
    expect(waterSummary([], [totals[0]], null)).toEqual({ plainMl: null, plainDays: 0, totalMl: null, totalCoverage: 'unknown' });
    expect(waterSummary([], [{ micros: { agua_ml: 0 }, micros_complete: { agua_ml: true } }], null))
      .toMatchObject({ totalMl: 0, totalCoverage: 'complete' });
  });

  it('removes the latest take even when the order of diary rows changes after reload', () => {
    const registered = { id: 'c', grams: 175, created_at: '2026-12-05T17:00:00.003Z', sort_order: 0 };
    const prior = { id: 'b', grams: 250, created_at: '2026-12-05T17:00:00.002999+00:00', sort_order: 0 };
    const imported = { id: 'a', grams: 373, created_at: '2026-12-05T08:00:00-06:00', sort_order: null };
    expect(lastWaterEntry([prior, registered, imported])).toEqual(registered);
    expect(lastWaterEntry([imported, registered, prior])).toEqual(registered);
    expect(lastWaterEntry([imported, prior])).toEqual(prior);
    expect(lastWaterEntry([])).toBeNull();
  });
  it('finds each water entry once across IDs and preserves foods and recipes', () => {
    const waterMeta = { kcal: 0, protein_g: 0, carbs_g: 0, fat_g: 0, micros: { agua_ml: 100 } };
    const rows = [
      entryNutrients({ id: 'imported', food_id: 'old-water', grams: 350, meal_label_id: null }, {
        ...waterMeta, micros: { agua_ml: 100, sodio_mg: 0, potasio_mg: 0 },
      }),
      entryNutrients({ id: 'queued', food_id: 'new-water', grams: 250, _pending: true }, waterMeta),
      entryNutrients({ id: 'recipe', recipe_id: 'water-recipe', grams: 100 }, waterMeta),
      { id: 'zero', food_id: 'zero-kcal', item: 'Agua', kcal: 0, micros: { agua_ml: 35, sodio_mg: 0 } },
      { id: 'unknown', food_id: 'unknown-nutrition', kcal: null, micros: { agua_ml: 35 } },
    ];
    for (const pref of [null, 'old-water', 'different-id']) {
      const water = rows.filter((row) => isWaterEntry(row, pref));
      expect(water.map((row) => row.id)).toEqual(['imported', 'queued']);
      expect(water.reduce((sum, row) => sum + row.grams, 0)).toBe(600);
      expect(water.reduce((sum, row) => sum + row.micros.agua_ml, 0)).toBe(600);
      expect(rows.filter((row) => !isWaterEntry(row, pref)).map((row) => row.id)).toEqual(['recipe', 'zero', 'unknown']);
    }
    expect(isWaterEntry({ food_id: 'configured' }, 'configured')).toBe(true);
  });
  it('recognizes legacy water without hiding foods, mineral drinks or invalid nutrition', () => {
    const water = { kcal: 0, micros: { agua_ml: 100, sodio_mg: 0, potasio_mg: 0, calcio_mg: null } };
    expect(isWaterSentinel(water)).toBe(true);
    expect(isWaterSentinel({ ...water, micros: { ...water.micros, sodio_mg: 5 } })).toBe(false);
    expect(isWaterSentinel({ ...water, protein_g: 1 })).toBe(false);
    expect(isWaterSentinel({ ...water, micros: { agua_ml: 35, sodio_mg: 0 } })).toBe(false);
    expect(isWaterSentinel({ ...water, micros: { agua_ml: null } })).toBe(false);
    expect(isWaterSentinel({ ...water, micros: { agua_ml: 100, sodio_mg: 'unknown' } })).toBe(false);
    expect(isWaterSentinel({ ...water, grams: 0 })).toBe(false);
  });
});

describe('temporal aggregation of custom charts', () => {
  it('autoAgg derives the bucket from the range length', () => {
    expect(autoAgg(7)).toBe('dia');
    expect(autoAgg(45)).toBe('dia');
    expect(autoAgg(46)).toBe('semana');
    expect(autoAgg(182)).toBe('semana');
    expect(autoAgg(183)).toBe('mes');
    expect(autoAgg(365)).toBe('mes');
  });

  it('resolveAgg: auto/undefined → autoAgg; explicit wins', () => {
    expect(resolveAgg('auto', 7)).toBe('dia');
    expect(resolveAgg(undefined, 200)).toBe('mes');
    expect(resolveAgg('mes', 7)).toBe('mes');
  });

  it('reduceBucket ignores nulls; empty bucket → null', () => {
    expect(reduceBucket([1, 2, 3, null], 'suma')).toBe(6);
    expect(reduceBucket([1, 2, 3, 4], 'promedio')).toBe(2.5);
    expect(reduceBucket([1, 2, 3, 4], 'mediana')).toBe(2.5);
    expect(reduceBucket([null, null], 'promedio')).toBeNull();
    expect(reduceBucket([], 'suma')).toBeNull();
  });

  it('bucketRows groups by ISO week (Monday) and reduces', () => {
    // 2026-07-06 = Monday; 06..12 = one week; 13 = next week
    const daily = ['2026-07-06', '2026-07-08', '2026-07-12', '2026-07-13'].map((day, i) => ({ day, x: i + 1 }));
    const suma = bucketRows(daily, ['x'], 'semana', 'suma');
    expect(suma.map((r) => r.day)).toEqual(['2026-07-06', '2026-07-13']);
    expect(suma[0].x).toBe(1 + 2 + 3); // 06,08,12 fall in the week of the 06th
    expect(suma[1].x).toBe(4); // 13
    expect(suma[0].label).toBe('07-06');
    const prom = bucketRows(daily, ['x'], 'semana', 'promedio');
    expect(prom[0].x).toBe(2); // (1+2+3)/3
  });

  it('bucketRows monthly labels YYYY-MM', () => {
    const daily = ['2026-06-30', '2026-07-01', '2026-07-15'].map((day, i) => ({ day, x: i + 1 }));
    const s = bucketRows(daily, ['x'], 'mes', 'suma');
    expect(s.map((r) => r.label)).toEqual(['2026-06', '2026-07']);
    expect(s[1].x).toBe(2 + 3);
  });

  it('buildDashSeries aggregates nutrition by week with Sum', () => {
    const nutByDay = new Map([
      ['2026-07-06', { day: '2026-07-06', kcal: 2000 }],
      ['2026-07-08', { day: '2026-07-08', kcal: 1800 }],
    ]);
    const s = buildDashSeries(['2026-07-06', '2026-07-07', '2026-07-08'], [DASH_VARS_BY_KEY.kcal], nutByDay, new Map(), 'semana', 'suma');
    expect(s).toHaveLength(1);
    expect(s[0].kcal).toBe(3800); // 07-07 not logged → null, ignored
  });

  it('kind: nutrition flow, measurements/derived stock', () => {
    expect(DASH_VARS_BY_KEY.kcal.kind).toBe('flow');
    expect(DASH_VARS_BY_KEY.sodio_mg.kind).toBe('flow');
    expect(DASH_VARS_BY_KEY.peso_kg.kind).toBe('stock');
    expect(DASH_VARS_BY_KEY.imc.kind).toBe('stock');
  });
});

describe('Dashboard custom charts', () => {
  const nutByDay = new Map([
    ['2026-07-01', { day: '2026-07-01', kcal: 2000, protein_g: 150, micros: { sodio_mg: 1800 }, micros_complete: { sodio_mg: true } }],
    // 07-02 not logged (no row) → nutrition must yield null, not 0
  ]);
  const bodyByDay = new Map([
    ['2026-07-01', { day: '2026-07-01', metrics: { peso_kg: 57.5, grasa_pct: 20, cintura_cm: 82 } }],
    // 07-02 with no measurement → body null (sparse series)
  ]);
  const dates = ['2026-07-01', '2026-07-02'];

  it('groups units into ≤2 axes by order of appearance', () => {
    const vars = [DASH_VARS_BY_KEY.peso_kg, DASH_VARS_BY_KEY.cintura_cm];
    expect(axisUnits(vars)).toEqual(['kg', 'cm']);
    // 3ª unidad distinta se recorta a 2
    expect(axisUnits([DASH_VARS_BY_KEY.peso_kg, DASH_VARS_BY_KEY.cintura_cm, DASH_VARS_BY_KEY.grasa_pct])).toEqual(['kg', 'cm']);
  });

  it('aligns nutrition (dense, real 0) and measurements (sparse, null) by day', () => {
    const vars = [DASH_VARS_BY_KEY.protein_g, DASH_VARS_BY_KEY.peso_kg, DASH_VARS_BY_KEY.sodio_mg];
    const s = buildDashSeries(dates, vars, nutByDay, bodyByDay);
    expect(s[0]).toMatchObject({ protein_g: 150, peso_kg: 57.5, sodio_mg: 1800 });
    // unlogged day → nutrition null (no false 0); no measurement → body null
    expect(s[1]).toMatchObject({ protein_g: null, peso_kg: null, sodio_mg: null });
  });

  it("resolves derived values (BMI) from the day's measurements + Profile height", () => {
    const s = buildDashSeries(dates, [DASH_VARS_BY_KEY.imc], nutByDay, bodyByDay, 'dia', 'promedio', 175);
    expect(s[0].imc).toBeCloseTo(57.5 / (1.75 * 1.75), 1);
    expect(s[1].imc).toBeNull();
    // no Profile height → derived values null even with the day's weight/fat
    const sinAltura = buildDashSeries(dates, [DASH_VARS_BY_KEY.imc], nutByDay, bodyByDay);
    expect(sinAltura[0].imc).toBeNull();
  });

  it("target only applies to nutrition; body/derived don't have it", () => {
    const target = { kcal: 1800, protein_g: 155, micros: { sodio_mg: 2000 } };
    expect(dashVarTarget(DASH_VARS_BY_KEY.protein_g, target)).toBe(155);
    expect(dashVarTarget(DASH_VARS_BY_KEY.sodio_mg, target)).toBe(2000);
    expect(dashVarTarget(DASH_VARS_BY_KEY.peso_kg, target)).toBeNull();
    expect(dashVarTarget(DASH_VARS_BY_KEY.imc, target)).toBeNull();
  });
});

describe('cleanNumericMap', () => {
  it('keeps finite numbers ≥ 0 and discards empty, negative and garbage values', () => {
    expect(cleanNumericMap({ peso_kg: '80.5', grasa_pct: 22, vacio: '', nulo: null, neg: -3, txt: 'abc', nan: NaN }))
      .toEqual({ peso_kg: 80.5, grasa_pct: 22 });
  });
  it('empty or null map -> {}', () => {
    expect(cleanNumericMap({})).toEqual({});
    expect(cleanNumericMap(null)).toEqual({});
  });
});

describe('computeRecipePer100g', () => {
  const A = { kcal: 100, protein_g: 10, carbs_g: 20, fat_g: 5, micros: { sodio_mg: 50 } };
  const B = { kcal: 200, protein_g: 20, carbs_g: 10, fat_g: 8, micros: { sodio_mg: 30 } };

  it('100g A + 200g B, cooked weight 250 -> per 100g = (A+2B)/2.5', () => {
    const r = computeRecipePer100g([{ food: A, grams: 100 }, { food: B, grams: 200 }], 250);
    expect(r.kcal).toBe(200);
    expect(r.protein_g).toBe(20);
    expect(r.carbs_g).toBe(16);
    expect(r.fat_g).toBe(8.4);
    expect(r.micros.sodio_mg).toBe(44);
  });

  it('without cooked weight, uses sum of ingredients', () => {
    const r = computeRecipePer100g([{ food: A, grams: 100 }, { food: B, grams: 200 }], null);
    expect(r.kcal).toBe(166.7);
    expect(r.protein_g).toBe(16.67);
    expect(r.carbs_g).toBe(13.33);
    expect(r.fat_g).toBe(7);
  });

  it('weight 0 (no ingredients) -> null', () => {
    expect(computeRecipePer100g([], 0)).toBeNull();
  });

  it('groups duplicate food IDs before the same two micro rounding steps as SQL', () => {
    const food = { ...A, id: 'trace', micros: { sodio_mg: 0.04 } };
    const items = [{ food, grams: '1' }, { food, grams: 1 }];
    const grouped = groupRecipeIngredients(items);
    expect(grouped).toEqual([{ food, grams: 2 }]);
    expect(items[0].grams).toBe('1');
    expect(computeRecipePer100g(items, 2).micros.sodio_mg).toBe(0.05);
    expect(computeRecipePer100g(grouped, 2).micros.sodio_mg).toBe(0.05);
    expect(computeRecipePer100g([items[0], { food: { ...food, id: 'other' }, grams: 1 }], 2).micros.sodio_mg).toBe(0);
  });

  it('rounds a decimal half like SQL for ingredient micros and final macros', () => {
    const food = { id: 'half', kcal: 3, protein_g: 1, carbs_g: 0, fat_g: 0, micros: { sodio_mg: 0.1 } };
    const result = computeRecipePer100g([{ food, grams: 14.5 }], 100);
    expect(result.protein_g).toBe(0.15);
    expect(result.micros.sodio_mg).toBe(0.015);
    expect(groupRecipeIngredients([{ food, grams: 0.1 }, { food, grams: 0.2 }])[0].grams).toBe(0.3);
    expect(computeRecipePer100g([{ food, grams: 14.499999999999 }], 100).micros.sodio_mg).toBe(0.014);
  });

  it('uses the rounded PostgreSQL reciprocal before scaling the observed micros', () => {
    const food = { ...A, micros: { sodio_mg: 0.007, potasio_mg: 0.021 } };
    const items = [{ food, grams: 100 }];
    expect(computeRecipePer100g(items, 56).micros).toEqual({ sodio_mg: 0.012, potasio_mg: 0.037 });
    expect(computeRecipePer100g(items, 40).micros).toEqual({ sodio_mg: 0.018, potasio_mg: 0.053 });
  });

  it('distinguishes explicit zero, absent value and partial recipe sum', () => {
    const zero = { ...A, micros: { magnesio_mg: 0, sodio_mg: 50 } };
    const unknown = { ...B, micros: { sodio_mg: 30 } };
    const mixed = computeRecipePer100g([{ food: zero, grams: 100 }, { food: unknown, grams: 200 }], 250);
    expect(mixed.micros).toEqual({ magnesio_mg: 0, sodio_mg: 44 });
    expect(mixed.micros_complete).toEqual({ sodio_mg: true });
    expect(microCoverage(mixed, 'magnesio_mg')).toBe('partial');
    expect(microCoverage(mixed, 'calcio_mg')).toBe('unknown');
    const known = computeRecipePer100g([{ food: zero, grams: 100 }, { food: { ...B, micros: { magnesio_mg: 30, sodio_mg: 30 } }, grams: 200 }], 250);
    expect(known.micros.magnesio_mg).toBe(24);
    expect(known.micros_complete.magnesio_mg).toBe(true);
  });
});

describe('resolveTarget', () => {
  it('ends a phase on the inclusive date without reviving an older phase', () => {
    const end = '2026-12-31';
    const following = '2027-01-01';
    const first = { valid_from: '2026-12-01', dow: 5, kcal: 1700 };
    const phase = { valid_from: '2026-12-12', kcal: 2078, rules: { valid_until: end } };
    const rows = [first, { ...phase, dow: 4 }, { ...phase, dow: 5 }];
    const override = { day: following, kcal: 2200 };
    const successor = { valid_from: following, dow: 5, kcal: 2300 };
    expect(targetResolution(rows, end)).toEqual({ target: rows[1], expiredUntil: null });
    expect(targetResolution(rows, following)).toEqual({ target: null, expiredUntil: end });
    expect(targetResolution([...rows, { day: following }], following).expiredUntil).toBe(end);
    expect(resolveTarget([...rows, successor], end)).toBe(rows[1]);
    expect(resolveTarget([...rows, successor], following)).toBe(successor);
    expect(resolveTarget([...rows, successor, override], following)).toBe(override);
    expect(resolveTarget([...rows, override], following)).toBe(override);
    expect(resolveTarget([first], following)).toBe(first);
    expect(phaseList(rows).at(-1).end).toBe(end);
    expect(targetPhases(rows, [end, following])).toEqual([{ vf: phase.valid_from, days: [end] }, { vf: null, days: [following] }]);
  });
  it('uses the phase for a historical empty or negative override and preserves zero and range-only exceptions', () => {
    const day = '2026-11-16';
    const phase = { valid_from: day, dow: 1, kcal: 2100 };
    expect(resolveTarget([phase, { day, label: 'Empty', micros: {}, bounds: {} }], day)).toBe(phase);
    expect(resolveTarget([phase, { day, kcal: -100 }], day)).toBe(phase);
    expect(resolveTarget([phase, { day, protein_g: 0 }], day)).toEqual({ day, protein_g: 0 });
    const bounds = { day, bounds: { sodio_mg: { max: 2200 } } };
    expect(resolveTarget([phase, bounds], day)).toBe(bounds);
    expect(resolveTarget([phase], '2026-11-09')).toBeNull();
  });
  it('exact day wins over dow', () => {
    const dateISO = '2026-07-10';
    const dow = weekdayOf(dateISO);
    const targets = [
      { day: dateISO, dow: null, valid_from: '2026-01-01', kcal: 1500 },
      { day: null, dow, valid_from: '2026-01-01', kcal: 2000 },
    ];
    expect(resolveTarget(targets, dateISO)).toEqual(targets[0]);
  });

  it('among dow rows, highest valid_from <= F wins', () => {
    const dateISO = '2026-07-10';
    const dow = weekdayOf(dateISO);
    const older = { day: null, dow, valid_from: '2026-01-01', kcal: 1800 };
    const newer = { day: null, dow, valid_from: '2026-06-01', kcal: 2000 };
    const future = { day: null, dow, valid_from: '2026-08-01', kcal: 2200 };
    expect(resolveTarget([older, newer, future], dateISO)).toEqual(newer);
  });

  it('no candidates -> null', () => {
    const dateISO = '2026-07-10';
    const dow = weekdayOf(dateISO);
    const wrongDow = { day: null, dow: (dow + 1) % 7, valid_from: '2026-01-01', kcal: 1800 };
    expect(resolveTarget([wrongDow], dateISO)).toBeNull();
  });
});

describe('coupled transition bands', () => {
  const transition = { kind: 'coupled_band', review_dates: ['2026-10-04', '2026-10-11'], decision_date: '2026-10-12', plan_version: 'v6.8' };
  function band(kcal = [1680, 2292], carbs = [161, 296], fat = [44, 52]) {
    return { valid_from: '2026-09-28', goal: 'deficit', kcal: null, protein_g: 160, carbs_g: null, fat_g: null, bounds: { kcal: { min: kcal[0], max: kcal[1] }, carbs_g: { min: carbs[0], max: carbs[1] }, fat_g: { min: fat[0], max: fat[1] } }, rules: { transition, items: [] } };
  }
  it.each([
    [[1680, 2292], [161, 296], [44, 52]],
    [[1880, 2443], [220, 327], [40, 55]],
    [[2080, 2540], [279, 358], [36, 52]],
  ])('preserves endpoints and exact energy at every intermediate fraction', (k, c, g) => {
    const target = band(k, c, g);
    for (const fraction of [0, 0.23, 0.5, 1]) {
      const energy = k[0] + fraction * (k[1] - k[0]);
      const result = coupledBandMacros(target, energy);
      expect(result.protein_g).toBe(160);
      expect(result.carbs_g).toBeCloseTo(c[0] + fraction * (c[1] - c[0]), 9);
      expect(result.fat_g).toBeCloseTo(g[0] + fraction * (g[1] - g[0]), 9);
      expect(4 * result.protein_g + 4 * result.carbs_g + 9 * result.fat_g).toBeCloseTo(energy, 9);
      expect(classifyNutrient('kcal', energy, null, { bounds: target.bounds.kcal })).toBe('ok');
    }
    expect(target.kcal).toBeNull();
  });
  it('never invents a choice and rejects outside or inconsistent bands', () => {
    for (const energy of ['', null, undefined, NaN, Infinity, 1679, 2293]) expect(coupledBandMacros(band(), energy)).toBeNull();
    expect(coupledBandMacros(band([1680, 2292], [161, 300]), 2000)).toBeNull();
    expect(coupledBandMacros({ ...band(), rules: {} }, 2000)).toBeNull();
  });
  it('preserves metadata when rules are edited and retains date/override priority', () => {
    expect(cleanRules(band().rules).transition).toEqual(transition);
    const original = { dow: 0, valid_from: '2026-09-27', kcal: 1880 };
    const rows = Array.from({ length: 7 }, (_, dow) => ({ ...band(), dow }));
    const trip = { day: '2026-11-01', kcal: 2080 };
    const birthday = { day: '2026-11-29', kcal: 2080 };
    const targets = [original, ...rows, trip, birthday];
    expect(resolveTarget(targets, '2026-09-27')).toBe(original);
    expect(resolveTarget(targets, '2026-10-12').rules.transition).toEqual(transition);
    expect(resolveTarget(targets, trip.day)).toBe(trip);
    expect(resolveTarget(targets, birthday.day)).toBe(birthday);
  });
  it('keeps fast-loss protection as a review without manufacturing targets on day 7', () => {
    const targets = Array.from({ length: 7 }, (_, dow) => ({ ...band(), dow, owner: 'u' }));
    const today = '2026-10-04';
    const bodyMetrics = Array.from({ length: 14 }, (_, i) => ({ day: addDaysISO(today, -i), metrics: { peso_kg: i < 7 ? 60 : 61 } }));
    const dailyTotals = Array.from({ length: 7 }, (_, i) => ({ day: addDaysISO(today, -i), kcal: 2200 }));
    const result = evalRules({ targets, bodyMetrics, dailyTotals, todayISO: today });
    expect(result.rule).toBe('proteccion-ritmo');
    expect(result.auto).toBe(false);
    expect(result.rows).toEqual([]);
    expect(result.why.adherencePct).toBe(0);
    expect(evalRules({ targets, bodyMetrics: [], dailyTotals: [], todayISO: today })).toBeNull();
  });
  it('does not restore slow-loss reductions after the decision date without approval', () => {
    const today = '2026-10-20';
    const targets = Array.from({ length: 7 }, (_, dow) => ({ ...band(), dow, rules: { transition, items: [{ id: 'slow', kind: 'ritmo_lento', value: 0.2, weeks: 2, delta_carbs_g: -25, scope: [1, 4], auto: true }] } }));
    const bodyMetrics = Array.from({ length: 21 }, (_, i) => ({ day: addDaysISO(today, -i), metrics: { peso_kg: 61 } }));
    const dailyTotals = Array.from({ length: 14 }, (_, i) => ({ day: addDaysISO(today, -i), kcal: 2292 }));
    expect(evalRules({ targets, bodyMetrics, dailyTotals, todayISO: today })).toBeNull();
    for (const row of bodyMetrics) row.metrics.peso_kg = row.day > addDaysISO(today, -7) ? 59 : 61;
    const result = evalRules({ targets, bodyMetrics, dailyTotals, todayISO: today });
    expect(result.rule).toBe('proteccion-ritmo');
    expect(result.auto).toBe(false);
    expect(result.rows).toEqual([]);
  });
});

describe('kcalFromMacros / kcalSuspicious', () => {
  it('fiber subtracts 2 kcal/g', () => {
    const f = { protein_g: 0, carbs_g: 20, fat_g: 0, micros: { fibra_g: 5 } };
    expect(kcalFromMacros(f)).toBe(70); // 4*20 - 2*5
  });

  it('alcohol adds 7 kcal/g', () => {
    const f = { protein_g: 0, carbs_g: 0, fat_g: 0, micros: { alcohol_g: 10 } };
    expect(kcalFromMacros(f)).toBe(70); // 7*10
  });

  it('polyols: declared total corrects to 2.4 kcal/g (subtracts 1.6/g)', () => {
    // carbs 20 los cuenta a 4 (=80); 10 g son polioles -> -16 -> 64
    const f = { protein_g: 0, carbs_g: 20, fat_g: 0, micros: { polioles_g: 10 } };
    expect(kcalFromMacros(f)).toBe(64);
  });

  it('polyols: without a total, uses the sum of individual values', () => {
    const f = { protein_g: 0, carbs_g: 20, fat_g: 0, micros: { xilitol_g: 6, sorbitol_g: 4 } };
    expect(kcalFromMacros(f)).toBe(64); // -1.6*(6+4)
  });

  it('tolerance max(20 kcal, 25%)', () => {
    // expected = 100 kcal -> tolerancia = max(20, 25) = 25
    const base = { protein_g: 25, carbs_g: 0, fat_g: 0, micros: {} }; // expected 100
    expect(kcalSuspicious({ ...base, kcal: 124 })).toBe(false); // diff 24 <= 25
    expect(kcalSuspicious({ ...base, kcal: 126 })).toBe(true); // diff 26 > 25

    // expected = 50 kcal -> tolerancia = max(20, 12.5) = 20
    const small = { protein_g: 12.5, carbs_g: 0, fat_g: 0, micros: {} }; // expected 50
    expect(kcalSuspicious({ ...small, kcal: 69 })).toBe(false); // diff 19 <= 20
    expect(kcalSuspicious({ ...small, kcal: 71 })).toBe(true); // diff 21 > 20
  });
});

describe('macrosImplausible', () => {
  it('true: sum of macros+alcohol+water > 105', () => {
    expect(macrosImplausible({ protein_g: 50, carbs_g: 50, fat_g: 10, micros: {} })).toBe(true);
  });

  it('false: sum within range', () => {
    expect(macrosImplausible({ protein_g: 30, carbs_g: 30, fat_g: 30, micros: {} })).toBe(false);
  });

  it('true: a micro exceeds its MICRO_MAX cap', () => {
    expect(macrosImplausible({ protein_g: 0, carbs_g: 0, fat_g: 0, micros: { sodio_mg: 50000 } })).toBe(true);
  });
});

describe('componentsInconsistent', () => {
  it('reason: sat.+trans fat > total fat (+0.5 slack)', () => {
    const f = { fat_g: 5, micros: { grasa_sat_g: 6 } };
    expect(componentsInconsistent(f)).toBe('grasa saturada + trans supera la grasa total');
  });

  it('null: sat.+trans fat <= total fat', () => {
    const f = { fat_g: 5, micros: { grasa_sat_g: 5 } };
    expect(componentsInconsistent(f)).toBeNull();
  });

  it("a missing value doesn't count as 0 (missing fat_g doesn't trigger the inequality)", () => {
    const f = { fat_g: '', micros: { grasa_sat_g: 100 } };
    expect(componentsInconsistent(f)).toBeNull();
  });

  it('reason: polyols > carbs', () => {
    expect(componentsInconsistent({ carbs_g: 10, micros: { polioles_g: 12 } }))
      .toBe('polialcoholes superan los carbohidratos');
  });

  it('reason: sum of individual sugars > total sugar', () => {
    const f = { micros: { azucar_g: 5, glucosa_g: 4, fructosa_g: 4 } };
    expect(componentsInconsistent(f)).toBe('los azúcares desglosados superan el azúcar total');
  });

  it('reason: ALA+EPA+DHA > total omega-3', () => {
    const f = { micros: { omega3_g: 1, ala_g: 0.8, epa_g: 0.5, dha_g: 0.5 } }; // 1.8 > 1+0.5
    expect(componentsInconsistent(f)).toBe('ALA + EPA + DHA superan el omega-3 total');
  });

  it('null: amino acids are no longer compared against protein (Kjeldahl/different basis)', () => {
    const f = { protein_g: 1, micros: { leucina_g: 0.8, lisina_g: 0.8 } };
    expect(componentsInconsistent(f)).toBeNull();
  });
});

describe('dayCompleteness', () => {
  it('sin_registro: kcal <= 0', () => {
    expect(dayCompleteness({ kcal: 0, targetKcal: 2000, historyKcals: [], mealsCount: 0, typicalMeals: 0 })).toBe('sin_registro');
  });

  it('sin_evaluar: not enough history and no target', () => {
    expect(dayCompleteness({ kcal: 800, targetKcal: null, historyKcals: [], mealsCount: 2, typicalMeals: 2 })).toBe('sin_evaluar');
  });

  it('completo: with history, kcal >= 60% of the median', () => {
    const historyKcals = [2000, 2000, 2000, 2000, 2000, 2000, 2000];
    expect(dayCompleteness({ kcal: 1300, targetKcal: null, historyKcals, mealsCount: 3, typicalMeals: 3 })).toBe('completo');
  });

  it('parcial: with history, kcal < 60% of the median', () => {
    const historyKcals = [2000, 2000, 2000, 2000, 2000, 2000, 2000];
    expect(dayCompleteness({ kcal: 1000, targetKcal: null, historyKcals, mealsCount: 3, typicalMeals: 3 })).toBe('parcial');
  });

  it('bingeOverride: typicalMeals >= 3 and mealsCount <= 1 -> parcial even if kcal is high', () => {
    const historyKcals = [2000, 2000, 2000, 2000, 2000, 2000, 2000];
    expect(dayCompleteness({ kcal: 2000, targetKcal: null, historyKcals, mealsCount: 1, typicalMeals: 3 })).toBe('parcial');
  });
});

describe('bayesAdherence', () => {
  it('bayesAdherence(8,10): mean 0.75, lower < mean < upper, within [0,1]', () => {
    const { mean, lower, upper } = bayesAdherence(8, 10);
    expect(mean).toBeCloseTo(0.75, 10);
    expect(lower).toBeLessThan(mean);
    expect(mean).toBeLessThan(upper);
    expect(lower).toBeGreaterThanOrEqual(0);
    expect(upper).toBeLessThanOrEqual(1);
  });
});

describe('reorderLabels', () => {
  it('reindexes 0..n-1 returning only the rows that changed', () => {
    const labels = [
      { id: 'a', sort_order: 0 },
      { id: 'b', sort_order: 1 },
      { id: 'c', sort_order: 2 },
    ];
    const result = reorderLabels(labels, 1, -1);
    expect(result).toEqual([
      { id: 'b', sort_order: 0 },
      { id: 'a', sort_order: 1 },
    ]);
  });

  it('edge case: moving the first one up -> []', () => {
    const labels = [{ id: 'a', sort_order: 0 }, { id: 'b', sort_order: 1 }];
    expect(reorderLabels(labels, 0, -1)).toEqual([]);
  });

  it('edge case: moving the last one down -> []', () => {
    const labels = [{ id: 'a', sort_order: 0 }, { id: 'b', sort_order: 1 }];
    expect(reorderLabels(labels, 1, 1)).toEqual([]);
  });
});

describe('eanChecksumValid', () => {
  it('real valid EAN-13', () => {
    expect(eanChecksumValid('4006381333931')).toBe(true);
  });

  it('same EAN with one digit altered -> invalid', () => {
    expect(eanChecksumValid('4006381333932')).toBe(false);
  });
});

describe('nutrientKind', () => {
  it('maps each archetype and default = meta', () => {
    expect(nutrientKind('kcal')).toBe('diana');
    expect(nutrientKind('protein_g')).toBe('piso');
    expect(nutrientKind('carbs_g')).toBe('rango');
    expect(nutrientKind('fat_g')).toBe('rango');
    expect(nutrientKind('grasa_sat_g')).toBe('techo');
    expect(nutrientKind('azucar_anadido_g')).toBe('techo');
    expect(nutrientKind('alcohol_g')).toBe('techo');
    expect(nutrientKind('sodio_mg')).toBe('sodio');
    expect(nutrientKind('vit_c_mg')).toBe('meta'); // default
  });
});

describe('classifyBullseye (asymmetric band by regimen)', () => {
  it('without a regimen, keeps the historical strict band ±5 / ±15', () => {
    expect(classifyBullseye(2000, 2000, null)).toBe('ok');
    expect(classifyBullseye(2000 * 1.05, 2000, null)).toBe('ok');
    expect(classifyBullseye(2000 * 1.10, 2000, null)).toBe('warn');
    expect(classifyBullseye(2000 * 1.20, 2000, null)).toBe('danger');
    expect(classifyKcal(2000 * 1.20, 2000)).toBe('danger'); // compat wrapper
  });
  it('deficit: excess weighs more than shortfall', () => {
    // −12% under a deficit is still ok (shortfall tolerated down to −15%)
    expect(classifyBullseye(2000 * 0.88, 2000, 'deficit')).toBe('ok');
    // +12% under a deficit is already warn (overshoot ok only up to +8%)
    expect(classifyBullseye(2000 * 1.12, 2000, 'deficit')).toBe('warn');
    // +20% under a deficit is danger (overshoot warn up to +18%)
    expect(classifyBullseye(2000 * 1.20, 2000, 'deficit')).toBe('danger');
  });
  it('volumen: shortfall weighs more than excess (mirror)', () => {
    expect(classifyBullseye(2000 * 1.12, 2000, 'volumen')).toBe('ok');
    expect(classifyBullseye(2000 * 0.88, 2000, 'volumen')).toBe('warn');
  });
  it('without a target -> null', () => {
    expect(classifyBullseye(2000, 0, 'deficit')).toBe(null);
  });
});

describe('classifyFloor / classifyBand / classifyCeiling', () => {
  it('piso: reaching or exceeding = ok, falling short = danger', () => {
    expect(classifyFloor(120, 100)).toBe('ok');
    expect(classifyFloor(90, 100)).toBe('danger');
  });
  it('rango: symmetric band ±15 ok / ±30 warn / outside danger', () => {
    expect(classifyBand(150, 150)).toBe('ok');
    expect(classifyBand(150 * 1.15, 150)).toBe('ok');
    expect(classifyBand(150 * 1.30, 150)).toBe('warn');
    expect(classifyBand(150 * 1.5, 150)).toBe('danger'); // carbs 220 vs 150 ≈ +47%
  });
  it('techo: at/below the limit ok, +10% warn, more danger', () => {
    expect(classifyCeiling(20, 25)).toBe('ok');
    expect(classifyCeiling(25, 25)).toBe('ok');
    expect(classifyCeiling(30, 25)).toBe('danger'); // added sugar 30 vs 25 = +20%
    expect(classifyCeiling(27, 25)).toBe('warn'); // +8%
  });
});

describe('dual sodium (piso 1500 + techo 2300)', () => {
  it('medical constants', () => {
    expect(SODIUM_FLOOR_MG).toBe(1500);
    expect(SODIUM_CEILING_MG).toBe(2300);
  });
  it('classifySodium: danger outside [piso, techo], ok inside', () => {
    expect(classifySodium(2000, true)).toBe('ok');
    expect(classifySodium(1200, true)).toBe('danger'); // bajo piso
    expect(classifySodium(2600, true)).toBe('danger'); // sobre techo
    expect(classifySodium(2000, false)).toBe(null); // no entries
  });
  it('sodiumIsLow / sodiumIsHigh respect hasEntries', () => {
    expect(sodiumIsLow(1200, true)).toBe(true);
    expect(sodiumIsLow(1200, false)).toBe(false);
    expect(sodiumIsHigh(2600, true)).toBe(true);
    expect(sodiumIsHigh(2000, true)).toBe(false);
  });
});

describe('mergeFoodResults', () => {
  it('primary first, semantic dedup by id', () => {
    const primary = [{ id: 1 }, { id: 2 }];
    const semantic = [{ id: 2 }, { id: 3 }];
    expect(mergeFoodResults(primary, semantic)).toEqual([{ id: 1 }, { id: 2 }, { id: 3 }]);
  });

  it('trims to max', () => {
    const primary = [{ id: 1 }, { id: 2 }];
    const semantic = [{ id: 3 }, { id: 4 }, { id: 5 }];
    expect(mergeFoodResults(primary, semantic, 3)).toEqual([{ id: 1 }, { id: 2 }, { id: 3 }]);
  });

  it('semantic empty or null is tolerated', () => {
    const primary = [{ id: 1 }];
    expect(mergeFoodResults(primary, [])).toEqual(primary);
    expect(mergeFoodResults(primary, null)).toEqual(primary);
  });
});

describe('normalizeTo100', () => {
  it('basis 100 g -> identity, no scaling', () => {
    const f = { kcal: 150, protein_g: 10, carbs_g: 20, fat_g: 5, micros: { sodio_mg: 30 } };
    expect(normalizeTo100(f, 100, 'g')).toBe(f);
  });

  it('invalidates a review only when the input is rescaled', () => {
    const f = { kcal: 200, protein_g: 10, density_g_ml: 2, reviewed_at: '2026-01-01T00:00:00Z' };
    expect(normalizeTo100(f, 100, 'ml')).toMatchObject({ kcal: 100, protein_g: 5, reviewed_at: null });
    expect(normalizeTo100(f, 50, 'g').reviewed_at).toBeNull();
    expect(normalizeTo100({ kcal: 200 }, 50, 'g')).not.toHaveProperty('reviewed_at');
    expect(normalizeTo100(f, 50, 'ml').reviewed_at).toBe(f.reviewed_at);
    expect(normalizeTo100(f, 100, 'g').reviewed_at).toBe(f.reviewed_at);
  });

  it('basis 50 g -> doubles', () => {
    const f = { kcal: 100, protein_g: 5, carbs_g: 0, fat_g: 0, micros: { sodio_mg: 10 } };
    const r = normalizeTo100(f, 50, 'g');
    expect(r.kcal).toBe(200);
    expect(r.protein_g).toBe(10);
    expect(r.micros.sodio_mg).toBe(20);
  });

  it('basis 200 g -> halves', () => {
    const f = { kcal: 100, protein_g: 10, carbs_g: 0, fat_g: 0, micros: { sodio_mg: 40 } };
    const r = normalizeTo100(f, 200, 'g');
    expect(r.kcal).toBe(50);
    expect(r.protein_g).toBe(5);
    expect(r.micros.sodio_mg).toBe(20);
  });

  it('basis ml WITH density converts to grams first', () => {
    const f = { kcal: 100, protein_g: 0, carbs_g: 0, fat_g: 0, micros: {}, density_g_ml: 0.92 };
    const r = normalizeTo100(f, 100, 'ml');
    // baseGrams = 100 ml * 0.92 g/ml = 92 g -> kcal scales by 100/92
    expect(r.kcal).toBe(108.7);
  });

  it('basis ml WITHOUT density is blocked (null) — density 0 or absent', () => {
    const f = { kcal: 100, protein_g: 0, carbs_g: 0, fat_g: 0, micros: {}, density_g_ml: 0 };
    expect(normalizeTo100(f, 100, 'ml')).toBeNull();
    const noDensity = { kcal: 100, protein_g: 0, carbs_g: 0, fat_g: 0, micros: {} };
    expect(normalizeTo100(noDensity, 100, 'ml')).toBeNull();
  });

  it('empty string and null fields survive without becoming 0 or NaN', () => {
    const f = { kcal: '', protein_g: null, carbs_g: 50, fat_g: '', micros: {} };
    const r = normalizeTo100(f, 50, 'g');
    expect(r.kcal).toBe('');
    expect(r.protein_g).toBeNull();
    expect(r.carbs_g).toBe(100);
  });

  it('rejects negative nutrients before a scaled value could round to zero', () => {
    const base = { kcal: 100, protein_g: 5, carbs_g: 0, fat_g: 0, micros: {} };
    expect(normalizeTo100({ ...base, protein_g: -0.001 }, 1000, 'g')).toBeNull();
    expect(normalizeTo100({ ...base, micros: { sodio_mg: -0.001 } }, 1000, 'g')).toBeNull();
    expect(normalizeTo100({ ...base, protein_g: '0,5', micros: { fibra_g: 0 } }, 50, 'g'))
      .toMatchObject({ protein_g: 1, micros: { fibra_g: 0 } });
  });

  it('invalid basis (0, negative, non-numeric) -> object unchanged', () => {
    const f = { kcal: 100, protein_g: 5, carbs_g: 0, fat_g: 0, micros: {} };
    expect(normalizeTo100(f, 0, 'g')).toBe(f);
    expect(normalizeTo100(f, -10, 'g')).toBe(f);
    expect(normalizeTo100(f, 'abc', 'g')).toBe(f);
  });
});

describe('bounds explícitos (targets.bounds)', () => {
  it('cleanBounds drops empty sides/keys and clamps sodium floor', () => {
    expect(cleanBounds({ kcal: { min: '1900', max: '' }, fat_g: { min: '', max: '' }, sodio_mg: { min: 1000, max: 2000 } }))
      .toEqual({ kcal: { min: 1900 }, sodio_mg: { min: SODIUM_FLOOR_MG, max: 2000 } });
    expect(draftToRows([{ dows: [1], values: { kcal: 2000, protein_g: '', carbs_g: '', fat_g: '', micros: {}, bounds: { kcal: { min: 1900, max: 2100 } } } }], { validFrom: '2026-01-05' })[1].bounds)
      .toEqual({ kcal: { min: 1900, max: 2100 } });
    expect(draftToRows([], { validFrom: '2026-01-05' })[0].bounds).toEqual({});
  });
  it('classifyBounds: ok inside, warn ≤10 % outside, danger beyond; open sides', () => {
    const b = { min: 1900, max: 2100 };
    expect(classifyBounds(2000, b)).toBe('ok');
    expect(classifyBounds(1900, b)).toBe('ok');
    expect(classifyBounds(1800, b)).toBe('warn'); // 1900·0.9 = 1710
    expect(classifyBounds(1700, b)).toBe('danger');
    expect(classifyBounds(2200, b)).toBe('warn'); // 2100·1.1 = 2310
    expect(classifyBounds(2400, b)).toBe('danger');
    expect(classifyBounds(5000, { min: 150 })).toBe('ok');
    expect(classifyBounds(0, { max: 20 })).toBe('ok');
    expect(classifyBounds(10, {})).toBeNull();
  });
  it('classifyNutrient: bound wins over archetype; falls back without it', () => {
    expect(classifyNutrient('protein_g', 120, 150)).toBe('danger'); // piso
    expect(classifyNutrient('protein_g', 120, 150, { bounds: { min: 100, max: 200 } })).toBe('ok');
    expect(classifyNutrient('protein_g', 260, 150, { bounds: { min: 100, max: 200 } })).toBe('danger');
    // one-sided bound: the other side is the implied one (piso keeps its floor)
    expect(effectiveBound('protein_g', 150, null, { max: 200 })).toEqual({ min: 150, max: 200 });
    expect(classifyNutrient('protein_g', 0, 150, { bounds: { max: 200 } })).toBe('danger');
    expect(effectiveBound('kcal', 2000, 'deficit', { min: 1900 })).toEqual({ min: 1900, max: 2160 });
    expect(effectiveBound('kcal', 2000, null, null)).toBeNull();
    expect(classifyNutrient('kcal', 2000, 2000, { goal: 'deficit' })).toBe('ok');
    expect(classifyNutrient('calcio_mg', 900, 1000)).toBe('warn'); // meta
    expect(classifyNutrient('calcio_mg', 900, null)).toBeNull();
    // sodium: operational floor is not relaxable, ceiling is
    expect(classifyNutrient('sodio_mg', 1400, null, { bounds: { min: 1000, max: 3000 } })).toBe('danger');
    expect(effectiveBound('sodio_mg', null, null, { min: 1600, max: 1800 })).toEqual({ min: 1600, max: 1800 });
    expect(classifyNutrient('sodio_mg', 1550, null, { bounds: { min: 1600, max: 1800 } })).toBe('warn');
    expect(classifyNutrient('sodio_mg', 1600, null, { bounds: { min: 1600, max: 1800 } })).toBe('ok');
    expect(classifyNutrient('sodio_mg', 2800, null, { bounds: { max: 3000 } })).toBe('ok');
    expect(classifyNutrient('sodio_mg', 2800, null, { bounds: { min: 1800 } })).toBe('danger'); // min-only keeps the FDA ceiling
    expect(classifyNutrient('sodio_mg', 2800, null)).toBe('danger');
    expect(classifyNutrient('sodio_mg', 100, null, { hasFood: false })).toBeNull();
  });
  it('impliedBounds mirrors the archetype bands', () => {
    expect(impliedBounds('kcal', 2000, 'deficit')).toEqual({ min: 1700, max: 2160 });
    expect(impliedBounds('protein_g', 150)).toEqual({ min: 150, max: null });
    expect(impliedBounds('grasa_sat_g', 20)).toEqual({ min: null, max: 20 });
    expect(impliedBounds('carbs_g', 200)).toEqual({ min: 170, max: 230 });
    expect(impliedBounds('sodio_mg', null)).toEqual({ min: SODIUM_FLOOR_MG, max: SODIUM_CEILING_MG });
    expect(impliedBounds('kcal', null)).toEqual({ min: null, max: null });
  });
});

describe('entryNutrients (client replica of the entry_nutrients view)', () => {
  const meta = {
    kcal: 89, protein_g: 1.09, carbs_g: 22.84, fat_g: 0.33,
    micros: { potasio_mg: 358, sodio_mg: 1, magnesio_mg: 27 },
  };

  it('150 g of a food is 1.5x its per-100 g values, macros and micros alike', () => {
    const r = entryNutrients({ id: 'a', day: '2026-09-05', grams: 150 }, meta, { item: 'Plátano' });
    expect(r.kcal).toBe(133.5);
    expect(r.protein_g).toBe(1.64); // round(1.635, 2), same as the view
    expect(r.carbs_g).toBe(34.26);
    expect(r.fat_g).toBe(0.5);
    expect(r.micros).toEqual({ potasio_mg: 537, sodio_mg: 1.5, magnesio_mg: 40.5 });
    expect(r.micros_complete).toEqual({ potasio_mg: true, sodio_mg: true, magnesio_mg: true });
    expect(r.item).toBe('Plátano');
  });

  it('100 g leaves the values untouched', () => {
    const r = entryNutrients({ grams: 100 }, meta);
    expect([r.kcal, r.protein_g, r.carbs_g, r.fat_g]).toEqual([89, 1.09, 22.84, 0.33]);
  });

  it('without meta the nutrients are null, never an invented zero', () => {
    const r = entryNutrients({ id: 'a', grams: 150 }, null);
    expect(r.kcal).toBeNull();
    expect(r.protein_g).toBeNull();
    expect(r.micros).toEqual({});
    expect(r.micros_complete).toEqual({});
    expect(r.grams).toBe(150);
  });

  it('daily coverage requires every entry, while zero stays known', () => {
    const zero = entryNutrients({ grams: 100 }, { ...meta, micros: { magnesio_mg: 0 } });
    const absent = entryNutrients({ grams: 200 }, { ...meta, micros: {} });
    expect(knownMicros({ magnesio_mg: 0, calcio_mg: null })).toEqual({ magnesio_mg: true });
    expect(microCoverageForEntries([zero], 'magnesio_mg')).toBe('complete');
    expect(microCoverageForEntries([zero, absent], 'magnesio_mg')).toBe('partial');
    expect(microCoverageForEntries([absent], 'magnesio_mg')).toBe('unknown');
    expect(microCoverageForEntries([], 'magnesio_mg')).toBe('unknown');
    const water = entryNutrients({ food_id: 'water', grams: 250 }, { kcal: 0, micros: { agua_ml: 100 } });
    expect(microCoverageForEntries([zero, water], 'magnesio_mg')).toBe('partial');
    expect(buildDashSeries(['2026-07-01'], [DASH_VARS_BY_KEY.magnesio_mg], new Map([['2026-07-01', { kcal: 100, micros: { magnesio_mg: 0 }, micros_complete: {} }]]), new Map())[0].magnesio_mg).toBeNull();
  });
});

describe('cleanRules', () => {
  it('preserves a real inclusive end and ignores invalid metadata', () => {
    expect(cleanRules({ valid_until: '2026-12-31' }).valid_until).toBe('2026-12-31');
    expect(cleanRules({ valid_until: '2026-02-29' })).not.toHaveProperty('valid_until');
  });
  it('discards items with unknown kind', () => {
    expect(cleanRules({ items: [{ id: 'x', kind: 'bogus', value: 1, weeks: 1 }] }).items).toEqual([]);
  });
  it('discards items with non-numeric required fields', () => {
    expect(cleanRules({ items: [{ id: 'r1', kind: 'ritmo_alto', value: 'abc', weeks: 2, delta_carbs_g: -25 }] }).items).toEqual([]);
    expect(cleanRules({ items: [{ id: 'r3', kind: 'estancamiento', days: '', delta_carbs_g: 25 }] }).items).toEqual([]);
  });
  it('keeps well-formed items and coerces to numbers', () => {
    const out = cleanRules({
      kcal_min: '1800', paused_until: '2026-01-01',
      items: [{ id: 'r1', kind: 'ritmo_alto', value: '0.3', weeks: '2', delta_carbs_g: '-25', scope: [1, 2] }],
    });
    expect(out.kcal_min).toBe(1800);
    expect(out.paused_until).toBe('2026-01-01');
    expect(out.items).toEqual([{ id: 'r1', kind: 'ritmo_alto', auto: false, value: 0.3, weeks: 2, delta_carbs_g: -25, scope: [1, 2] }]);
  });
  it('techo_peso ignores delta_carbs_g and scope', () => {
    const out = cleanRules({ items: [{ id: 'r2', kind: 'techo_peso', value: 85, delta_carbs_g: -25, scope: [1] }] });
    expect(out.items).toEqual([{ id: 'r2', kind: 'techo_peso', auto: false, value: 85 }]);
  });
});

describe('evalRules', () => {
  const today = '2026-03-15';
  const vf = '2026-01-01';

  function phaseRows({ validFrom, owner = 'u1', kcal = 2000, protein_g = 150, carbs_g = 250, fat_g = 60, goal = null, rules = { items: [] }, applied_rule = null }) {
    const rows = [];
    for (let dow = 0; dow < 7; dow++) {
      rows.push({
        id: `id-${validFrom}-${dow}`, owner, dow, day: null, valid_from: validFrom,
        label: 'Fase test', description: null, goal, kcal, protein_g, carbs_g, fat_g,
        micros: {}, bounds: {}, rules, applied_rule,
      });
    }
    return rows;
  }
  function baseTargets({ goal = null, rulesItems = [], kcalMin, kcalMax } = {}) {
    const rules = { items: rulesItems, ...(kcalMin != null ? { kcal_min: kcalMin } : {}) };
    void kcalMax;
    return phaseRows({ validFrom: vf, goal, rules });
  }
  function weightFixture({ recentDays, recentWeight, pastDays, pastWeight }) {
    const rows = [];
    for (const off of recentDays) rows.push({ day: addDaysISO(today, -off), metrics: { peso_kg: recentWeight } });
    for (const off of pastDays) rows.push({ day: addDaysISO(today, -off), metrics: { peso_kg: pastWeight } });
    return rows;
  }
  function dailyTotalsFixture(offsets, kcal) {
    return offsets.map((off) => ({ day: addDaysISO(today, -off), kcal }));
  }

  const bodyMetrics35 = () => weightFixture({ recentDays: [0, 1, 2, 3, 4, 5, 6], recentWeight: 80.6, pastDays: [14, 15, 16, 17, 18, 19, 20], pastWeight: 80.0 });
  const dailyTotalsGood = () => dailyTotalsFixture([0, 1, 2, 4, 5, 6, 8, 9, 10, 12], 2000); // 10 of 14 days registered, on target

  it('only proposes a changed phase if tomorrow is within its approved interval', () => {
    const targets = baseTargets({ rulesItems: [{ id: 'r1', kind: 'ritmo_alto', value: 0.25, weeks: 2, delta_carbs_g: -25, auto: true }] });
    const evaluate = (until) => evalRules({
      targets: targets.map((row) => ({ ...row, rules: { ...row.rules, valid_until: until } })),
      bodyMetrics: bodyMetrics35(), dailyTotals: dailyTotalsGood(), todayISO: today,
    });
    expect(evaluate(addDaysISO(today, -1))).toBeNull();
    expect(evaluate(today)).toBeNull();
    expect(evaluate(addDaysISO(today, 1))?.rows[0].rules.valid_until).toBe(addDaysISO(today, 1));
  });

  it('1) ritmo_alto fires with +0.3 kg/sem over 2 weeks and ok adherence; rows are correct', () => {
    const targets = baseTargets({ rulesItems: [{ id: 'r1', kind: 'ritmo_alto', value: 0.25, weeks: 2, delta_carbs_g: -25, scope: null, auto: false }] });
    const res = evalRules({ targets, bodyMetrics: bodyMetrics35(), dailyTotals: dailyTotalsGood(), todayISO: today });
    expect(res).not.toBeNull();
    expect(res.rule).toBe('ritmo_alto');
    expect(res.rows).toHaveLength(7);
    for (const row of res.rows) {
      expect(row.valid_from).toBe(addDaysISO(today, 1));
      expect(row.carbs_g).toBe(225); // 250 - 25
      expect(row.kcal).toBe(1900); // 2000 + (-25 * 4)
      expect(row.protein_g).toBe(150); // untouched
      expect(row.fat_g).toBe(60); // untouched
      expect(row.bounds).toEqual({});
      expect(row.rules).toEqual(targets[0].rules);
      expect(row.applied_rule.startsWith('r1 ')).toBe(true);
    }
  });

  it('pauses and resumes proposals without writing targets', () => {
    const targets = baseTargets({ rulesItems: [{ id: 'r1', kind: 'ritmo_alto', value: 0.25, weeks: 2, delta_carbs_g: -25 }] });
    const original = structuredClone(targets);
    const evaluate = (rows) => evalRules({ targets: rows, bodyMetrics: bodyMetrics35(), dailyTotals: dailyTotalsGood(), todayISO: today });
    const paused = targets.map((row) => ({ ...row, rules: { ...row.rules, paused_until: today } }));
    expect(evaluate(paused)).toBeNull();
    expect(evaluate(targets)?.rows[0]?.kcal).toBe(1900);
    expect(targets).toEqual(original);
  });

  it('2) does not fire when adherence deviates 12 % from target', () => {
    const targets = baseTargets({ rulesItems: [{ id: 'r1', kind: 'ritmo_alto', value: 0.25, weeks: 2, delta_carbs_g: -25 }] });
    const dailyTotals = dailyTotalsFixture([0, 1, 2, 4, 5, 6, 8, 9, 10, 12], 2240); // 12 % over the 2000 target
    expect(evalRules({ targets, bodyMetrics: bodyMetrics35(), dailyTotals, todayISO: today })).toBeNull();
  });

  it('3) does not fire with only 4 weigh-ins in the last 7 days', () => {
    const targets = baseTargets({ rulesItems: [{ id: 'r1', kind: 'ritmo_alto', value: 0.25, weeks: 2, delta_carbs_g: -25 }] });
    const bodyMetrics = weightFixture({ recentDays: [0, 1, 2, 3], recentWeight: 80.6, pastDays: [14, 15, 16, 17, 18, 19, 20], pastWeight: 80.0 });
    expect(evalRules({ targets, bodyMetrics, dailyTotals: dailyTotalsGood(), todayISO: today })).toBeNull();
  });

  it('4) does not fire when the vigente phase is only 5 days old (incomplete window)', () => {
    const targets = phaseRows({ validFrom: addDaysISO(today, -5), rules: { items: [{ id: 'r1', kind: 'ritmo_alto', value: 0.25, weeks: 2, delta_carbs_g: -25 }] } });
    expect(evalRules({ targets, bodyMetrics: bodyMetrics35(), dailyTotals: dailyTotalsGood(), todayISO: today })).toBeNull();
  });

  it('5) cooldown: a phase already tagged with this rule blocks re-firing within its window', () => {
    const ruleItems = [{ id: 'r1', kind: 'ritmo_alto', value: 0.25, weeks: 2, delta_carbs_g: -25 }];
    const targets = phaseRows({ validFrom: addDaysISO(today, -3), rules: { items: ruleItems }, applied_rule: 'r1 · +0.30 kg/sem × 2 sem · −25 g carbs' });
    expect(evalRules({ targets, bodyMetrics: bodyMetrics35(), dailyTotals: dailyTotalsGood(), todayISO: today })).toBeNull();
  });

  it('6) techo_peso computes estimated maintenance kcal and sets goal to mantenimiento', () => {
    const targets = baseTargets({ rulesItems: [{ id: 'r2', kind: 'techo_peso', value: 85 }] });
    const bodyMetrics = weightFixture({ recentDays: [0, 1, 2, 3, 4, 5, 6], recentWeight: 86, pastDays: [14, 15, 16, 17, 18, 19, 20], pastWeight: 84 });
    const dailyTotals = dailyTotalsFixture([0, 1, 2, 3, 4, 5, 6, 7, 8, 9], 2200);
    const res = evalRules({ targets, bodyMetrics, dailyTotals, todayISO: today });
    expect(res).not.toBeNull();
    expect(res.rule).toBe('techo_peso');
    expect(res.why.mantenimiento).toBe(1100); // round((2200 - 1.0kg/sem*1100)/10)*10
    for (const row of res.rows) {
      expect(row.goal).toBe('mantenimiento');
      expect(row.kcal).toBe(1100);
      expect(row.carbs_g).toBe(25); // 250 + round((1100-2000)/4)
    }
  });

  it('7) deficit protection fires at −0.6 %/sem with no configured item', () => {
    const rules = { items: [] };
    const targets = phaseRows({ validFrom: vf, goal: 'deficit', kcal: 1800, rules });
    // ma7Now=80, ma7Past=80.96 → ritmo=-0.48 kg/sem → pctWk = -0.6 %
    const bodyMetrics = weightFixture({ recentDays: [0, 1, 2, 3, 4, 5, 6], recentWeight: 80, pastDays: [14, 15, 16, 17, 18, 19, 20], pastWeight: 80.96 });
    const dailyTotals = dailyTotalsFixture([0, 1, 2, 4, 5, 6, 8, 9, 10, 12], 1800);
    const res = evalRules({ targets, bodyMetrics, dailyTotals, todayISO: today });
    expect(res).not.toBeNull();
    expect(res.rule).toBe('proteccion-ritmo');
    expect(res.why.pctWk).toBeCloseTo(-0.6, 1);
    expect(res.rows[0].kcal).toBe(1800 + DEFICIT_RATE_CAP.deltaCarbsG * 4);
    expect(res.rows[0].carbs_g).toBe(250 + DEFICIT_RATE_CAP.deltaCarbsG);
    expect(res.rows[0].applied_rule.startsWith('proteccion-ritmo ')).toBe(true);
  });

  it('8) kcal_min clamp that cancels the change blocks the fire', () => {
    const targets = baseTargets({ rulesItems: [{ id: 'r1', kind: 'ritmo_alto', value: 0.25, weeks: 2, delta_carbs_g: -25 }], kcalMin: 2000 });
    expect(evalRules({ targets, bodyMetrics: bodyMetrics35(), dailyTotals: dailyTotalsGood(), todayISO: today })).toBeNull();
  });

  it('9) an unknown rule kind never fires (cleanRules already dropped it)', () => {
    const targets = baseTargets({ rulesItems: [{ id: 'rX', kind: 'bogus', value: 0.25, weeks: 2, delta_carbs_g: -25 }] });
    expect(evalRules({ targets, bodyMetrics: bodyMetrics35(), dailyTotals: dailyTotalsGood(), todayISO: today })).toBeNull();
  });

  it('10) scope only touches the listed dows', () => {
    const targets = baseTargets({ rulesItems: [{ id: 'r1', kind: 'ritmo_alto', value: 0.25, weeks: 2, delta_carbs_g: -25, scope: [1, 2, 3] }] });
    const res = evalRules({ targets, bodyMetrics: bodyMetrics35(), dailyTotals: dailyTotalsGood(), todayISO: today });
    expect(res).not.toBeNull();
    for (let dow = 0; dow < 7; dow++) {
      const row = res.rows.find((r) => r.dow === dow);
      if ([1, 2, 3].includes(dow)) {
        expect(row.carbs_g).toBe(225);
        expect(row.kcal).toBe(1900);
      } else {
        expect(row.carbs_g).toBe(250);
        expect(row.kcal).toBe(2000);
      }
    }
  });
});


describe('recipeWeightFromEstimate', () => {
  it('respects explicit grams and only converts ml with a founded density', () => {
    const snap = (density) => Math.abs(density - 1.03) <= 0.015 ? 1.03 : density;
    expect(recipeWeightFromEstimate({ unit: 'g', value: 250 }, 350, snap)).toBe(250);
    expect(recipeWeightFromEstimate({ unit: 'ml', value: 100 }, 103, snap)).toBe(103);
    expect(recipeWeightFromEstimate({ unit: 'ml', value: 100 }, 120, snap)).toBe(120);
    expect(recipeWeightFromEstimate({ unit: 'ml', value: 100 }, null, snap)).toBeNull();
    expect(recipeWeightFromEstimate({ unit: 'ml', value: 100 }, 450, snap)).toBeNull();
    expect(recipeWeightFromEstimate({ unit: 'ml', value: 0.2 }, 0.2, snap)).toBeNull();
    expect(recipeWeightFromEstimate(null, 350, snap)).toBe(350);
  });

  it('cannot normalize a volume unless both the amount and density are present', () => {
    expect(normalizeTo100({ density_g_ml: 1.2 }, '', 'ml')).toBeNull();
    expect(normalizeTo100({ density_g_ml: 1.2 }, 0, 'ml')).toBeNull();
  });
});

describe('sodium period coverage', () => {
  it.each([
    [0, 'unknown', null, null],
    [0, 'complete', 'danger', 'low'],
    [1600, 'complete', 'ok', null],
    [1200, 'partial', null, null],
    [2400, 'partial', 'danger', 'high'],
  ])('classifies %s mg with %s coverage', (value, coverage, status, limit) => {
    expect(sodiumPeriodAssessment(value, coverage)).toMatchObject({ status, limit });
  });

  it('keeps the operational floor and uses stricter configured bounds', () => {
    expect(sodiumPeriodAssessment(1499, 'complete', { min: 1000 })).toMatchObject({ limit: 'low', threshold: 1500 });
    expect(sodiumPeriodAssessment(1550, 'complete', { min: 1600 })).toMatchObject({ limit: 'low', threshold: 1600 });
    expect(sodiumPeriodAssessment(2050, 'partial', { max: 2000 })).toMatchObject({ limit: 'high', threshold: 2000 });
  });
});
