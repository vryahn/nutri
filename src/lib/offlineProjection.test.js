import { describe, expect, it } from 'vitest';
import { getProjection, targetEffects } from './offlineProjection.js';

const params = (query) => new URLSearchParams(query);
const op = (kind, resource, body, filter = {}) => ({ id: 'local-edit', mutation: {
  p_kind: kind, p_resource: resource, p_body: body, p_filter: filter,
} });

describe('offline record projections', () => {
  it('shows only active labels after archiving and restoring known rows', () => {
    const archive = '2026-12-07T00:00:00Z';
    const row = { id: 'one', name: 'Comida', archived_at: null };
    const filter = params('archived_at=is.null&select=id,name');
    const hide = op('update', 'meal_labels', { archived_at: archive }, { id: 'eq.one' });
    const restore = { ...op('update', 'meal_labels', { archived_at: null }, { id: 'eq.one' }), baseline: [{ ...row, archived_at: archive }] };
    expect(getProjection([row], 'meal_labels', filter, [hide])).toEqual([]);
    expect(getProjection([], 'meal_labels', filter, [restore])).toEqual([{ id: 'one', name: 'Comida' }]);
  });

  it('applies both bounds when projecting a queued measurement into a historical range', () => {
    const earlier = { id: 'earlier', day: '2026-11-01', metrics: { peso_kg: 70 } };
    const inside = { id: 'inside', day: '2026-12-05', metrics: { peso_kg: 71 } };
    const later = { id: 'later', day: '2027-01-01', metrics: { peso_kg: 72 } };
    const query = params('day=gte.2026-12-01&day=lte.2026-12-07&select=id,day,metrics');
    expect(getProjection([], 'body_metrics', query, [op('insert', 'body_metrics', [earlier, inside, later])])).toEqual([inside]);
  });

  it('projects a changed phase through both guarded edit and wizard reads', () => {
    const rows = Array.from({ length: 7 }, (_, dow) => ({ id: `day-${dow}`, dow, day: null, owner: 'owner', valid_from: '2026-12-07', kcal: 2000, _revision: 'previous' }));
    const phase = op('rpc', 'save_target_phase_checked', { p_old_valid_from: '2026-12-07', p_new_valid_from: '2026-12-07',
      p_rows: rows.map(({ dow }) => ({ dow, valid_from: '2026-12-07', kcal: 2200 })) });
    phase.effects = targetEffects(phase, rows, 'owner');
    const query = params('arguments=%7B%7D');
    const actual = getProjection(rows, 'target_edit_rows', query, [phase]);
    expect(actual).toHaveLength(7);
    expect(actual.every(row => row.kcal === 2200 && row._revision === 'offline:local-edit')).toBe(true);
    const wizardRows = rows.map(({ _revision, ...row }) => ({ ...row, revision: _revision }));
    expect(getProjection(wizardRows, 'targets_wizard_snapshot', query, [phase]).every(row => row.revision === 'offline:local-edit')).toBe(true);
  });

  it('does not replace server-created row IDs with optimistic target IDs after confirmation', () => {
    const optimistic = { id: 'temp', day: '2026-12-07', dow: null, kcal: 2100 };
    const confirmed = { ...optimistic, id: 'server', _revision: 'server-fingerprint' };
    const operation = { ...op('rpc', 'save_target_override_checked', {}), effects: [
      { kind: 'upsert', resource: 'targets', body: confirmed, keys: ['day'], replaceId: true },
    ] };
    expect(getProjection([optimistic], 'target_edit_rows', params(''), [operation])).toEqual([confirmed]);
  });
});
