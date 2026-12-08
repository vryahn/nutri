import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { BodyDraftConflict, bodyFields, readBodyDraft, recoverUnseenBodyDrafts, saveBodyDraft, writeBodyDraft } from './bodyDraft.js';
import { matchBodyRow, readBodyDay } from './bodyPhotos.js';
import { supabase } from './supabase.js';

vi.mock('./bodyPhotos.js', () => ({ readBodyDay: vi.fn(), matchBodyRow: vi.fn() }));
vi.mock('./supabase.js', () => ({ supabase: { from: vi.fn(), rpc: vi.fn() } }));

const day = '2026-12-05';
const row = (weight) => ({ id: 'fixture', metrics: { peso_kg: weight }, note: 'nota', photo_paths: [] });
const draft = { owner: 'owner-a', day, base: bodyFields(row(76.1)), fields: bodyFields(row(77.4)) };

beforeEach(() => {
  vi.resetAllMocks();
  const state = new Map();
  vi.stubGlobal('localStorage', {
    getItem: (key) => state.get(key) ?? null,
    setItem: (key, value) => state.set(key, value),
    removeItem: (key) => state.delete(key),
  });
});
afterEach(() => vi.unstubAllGlobals());

describe('body draft recovery', () => {
  it('restores a draft only for its account and date', () => {
    expect(writeBodyDraft(draft.owner, day, draft)).toBe(true);
    expect(readBodyDraft(draft.owner, day)).toEqual(draft);
    expect(readBodyDraft('owner-b', day)).toBeNull();
    expect(readBodyDraft(draft.owner, '2026-12-06')).toBeNull();
  });

  it('captures only explicitly added data for an unseen day', async () => {
    readBodyDay.mockResolvedValue({ error: { code: 'LOCAL_CACHE_MISS' } });
    supabase.rpc.mockResolvedValue({ error: null });
    const fields = { metrics: { peso_kg: 77.4 }, note: null };
    await expect(saveBodyDraft({ ...draft, base: bodyFields(null), fields })).resolves.toEqual({ fields });
    expect(supabase.rpc).toHaveBeenCalledWith('offline_body_capture', { p_id: expect.any(String), p_day: day, p_metrics: fields.metrics, p_note: null });
    expect(supabase.from).not.toHaveBeenCalled();
  });

  it('keeps the original capture ID if the day becomes readable before the first unsynced draft is recovered', async () => {
    const captured = { ...draft, captureId: 'known-operation', base: bodyFields(null), fields: { metrics: { peso_kg: 77.4 }, note: 'viaje' } };
    supabase.rpc.mockResolvedValue({ error: null });
    await expect(saveBodyDraft(captured)).resolves.toEqual({ fields: captured.fields });
    expect(readBodyDay).not.toHaveBeenCalled();
    expect(supabase.rpc).toHaveBeenCalledWith('offline_body_capture', { p_id: captured.captureId, p_day: day, p_metrics: captured.fields.metrics, p_note: 'viaje' });
  });

  it('recovers only the current account’s unseen draft without visiting Body', async () => {
    const a = { ...draft, captureId: 'operation-a' };
    const b = { ...draft, owner: 'owner-b', captureId: 'operation-b' };
    const records = {};
    Object.defineProperties(records, {
      getItem: { value: key => records[key] ?? null }, setItem: { value: (key, value) => { records[key] = value; } },
      removeItem: { value: key => { delete records[key]; } },
    });
    vi.stubGlobal('localStorage', records);
    writeBodyDraft(a.owner, day, a);
    writeBodyDraft(b.owner, day, b);
    supabase.rpc.mockResolvedValue({ error: null });
    await recoverUnseenBodyDrafts(a.owner);
    expect(supabase.rpc).toHaveBeenCalledExactlyOnceWith('offline_body_capture', {
      p_id: a.captureId, p_day: day, p_metrics: { peso_kg: 77.4 }, p_note: null,
    });
    expect(readBodyDraft(a.owner, day)).toBeNull();
    expect(readBodyDraft(b.owner, day)).toEqual(b);
  });

  it('preserves a newer same-ID draft and removes its attempted ID during recovery', async () => {
    const records = {};
    Object.defineProperties(records, {
      getItem: { value: key => records[key] ?? null }, setItem: { value: (key, value) => { records[key] = value; } },
      removeItem: { value: key => { delete records[key]; } },
    });
    vi.stubGlobal('localStorage', records);
    const original = { ...draft, captureId: 'same-id', writer: 'original' };
    const newer = { ...original, fields: bodyFields(row(78)) };
    writeBodyDraft(original.owner, day, original);
    let finish;
    supabase.rpc.mockReturnValue(new Promise(resolve => { finish = resolve; }));
    const recovery = recoverUnseenBodyDrafts(original.owner);
    writeBodyDraft(newer.owner, day, newer);
    finish({ error: null });
    await recovery;
    expect(readBodyDraft(newer.owner, day)).toEqual({ ...newer, base: original.fields, captureId: undefined });
    expect(supabase.rpc).toHaveBeenCalledTimes(1);
  });

  it('keeps a newer measurement and never overwrites it with a recovered draft', async () => {
    readBodyDay.mockResolvedValue({ data: row(80) });
    await expect(saveBodyDraft(draft)).rejects.toBeInstanceOf(BodyDraftConflict);
    expect(supabase.from).not.toHaveBeenCalled();
  });

  it('does not repeat an update already confirmed remotely after a lost response', async () => {
    readBodyDay.mockResolvedValue({ data: row(77.4) });
    await expect(saveBodyDraft(draft)).resolves.toEqual({ fields: draft.fields });
    expect(supabase.from).not.toHaveBeenCalled();
  });

  it('detects a competing write between the read and the compare-and-set', async () => {
    readBodyDay.mockResolvedValueOnce({ data: row(76.1) }).mockResolvedValueOnce({ data: row(80) });
    const updateQuery = {};
    const filtered = { select: vi.fn().mockResolvedValue({ data: [] }) };
    supabase.from.mockReturnValue({ update: vi.fn().mockReturnValue(updateQuery) });
    matchBodyRow.mockReturnValue(filtered);
    await expect(saveBodyDraft(draft)).rejects.toBeInstanceOf(BodyDraftConflict);
    expect(matchBodyRow).toHaveBeenCalledWith(updateQuery, draft.owner, day, row(76.1), ['metrics', 'note']);
    expect(filtered.select).toHaveBeenCalledTimes(1);
  });
});
