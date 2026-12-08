import { describe, expect, it } from 'vitest';
import { bodyCaptureEffect, getProjection, rebaseBodyCapture, targetEffects } from './offlineProjection.js';

const params = (query) => new URLSearchParams(query);
const op = (kind, resource, body, filter = {}) => ({ id: 'local-edit', mutation: {
  p_kind: kind, p_resource: resource, p_body: body, p_filter: filter,
} });

describe('offline record projections', () => {
  it('shows the sparse new measurement then rebases dependent edits to the actual existing row', () => {
    const partial = { id: 'local', owner: 'a', day: '2026-12-07', metrics: { peso_kg: 74 } };
    const capture = { ...op('rpc', 'offline_body_capture', {}), effects: [bodyCaptureEffect(partial)] };
    expect(getProjection(undefined, 'body_metrics', params('owner=eq.a&day=eq.2026-12-07'), [capture])).toEqual([{ ...partial, note: null, photo_paths: [] }]);
    const actual = { ...partial, id: 'database', metrics: { peso_kg: 74, cintura_cm: 80 }, note: 'anterior', photo_paths: ['original.jpg'] };
    const edit = op('update', 'body_metrics', { metrics: { peso_kg: 75 }, note: null }, { id: 'eq.local' });
    edit.mutation.p_expected = { metrics: partial.metrics, note: null };
    const rebased = rebaseBodyCapture(edit, partial.id, actual);
    expect(rebased.candidate.mutation).toMatchObject({ p_filter: { id: 'eq.database' }, p_body: { metrics: { peso_kg: 75, cintura_cm: 80 }, note: 'anterior' }, p_expected: { metrics: actual.metrics, note: 'anterior' } });
    expect(rebased.actual.photo_paths).toEqual(['original.jpg']);
    const remove = op('delete', 'body_metrics', null, { id: 'eq.local' });
    remove.mutation.p_expected = { metrics: partial.metrics, note: null };
    expect(rebaseBodyCapture(remove, partial.id, actual).candidate.mutation).toMatchObject({ p_kind: 'update', p_body: { metrics: { cintura_cm: 80 }, note: 'anterior' } });
    const competing = op('update', 'body_metrics', { metrics: { ...partial.metrics, cintura_cm: 90 }, note: null }, { id: 'eq.local' });
    competing.mutation.p_expected = { metrics: partial.metrics, note: null };
    expect(rebaseBodyCapture(competing, partial.id, actual).candidate.mutation.p_expected).toEqual(competing.mutation.p_expected);
  });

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
