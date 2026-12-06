import { describe, expect, it } from 'vitest';
import { draftToRows } from './domain.js';
import { hasConfiguredRules, storedPhaseRules } from './phaseRules.js';

describe('phase rules retained when editing a week', () => {
  const transition = { kind: 'coupled_band', plan_version: 'QA', review_dates: ['2026-12-13'] };
  const review = { kind: 'energy_reference', plan_version: 'QA', review_dates: ['2026-12-13'] };

  it.each([{ transition }, { review }, { transition, review }])('preserves plan metadata without any adjustment rule', (metadata) => {
    const rules = { items: [], ...metadata };
    const week = [null, { rules: { items: [] } }, { rules }];
    expect(hasConfiguredRules(rules)).toBe(false);
    const rows = draftToRows([], { validFrom: '2026-12-06', rules: storedPhaseRules(week) });
    expect(rows.map((row) => row.rules)).toEqual(Array(7).fill(rules));
  });

  it('retains ordinary limits and handles a week without rules', () => {
    const rules = { items: [], kcal_min: 1400 };
    expect(storedPhaseRules([{ rules: {} }, { rules }])).toEqual(rules);
    expect(storedPhaseRules([null, { rules: { items: [] } }])).toBeUndefined();
    expect(storedPhaseRules()).toBeUndefined();
  });
});
