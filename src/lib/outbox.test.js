import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest';
import { todayISO } from './domain.js';

// The queue is module state: each test re-imports it fresh with its own fake client.
const calls = [];
let responder = () => ({ error: null });
const disk = new Map();
let rejectWrite = false;

vi.mock('./outboxStorage.js', () => ({
  entryQueue: async (owner, change) => {
    const current = structuredClone(disk.get(owner) ?? []);
    if (!change) return { ops: current, changed: false };
    if (rejectWrite) throw new Error('IndexedDB transaction aborted');
    const next = change(current);
    if (next === current) return { ops: current, changed: false };
    const ops = next.map((op, position) => ({ ...op, storageId: op.storageId ?? crypto.randomUUID(), position }));
    disk.set(owner, structuredClone(ops));
    return { ops, changed: true };
  },
}));

vi.mock('./supabase.js', () => {
  const chain = (op) => {
    const run = (payload) => {
      const p = Promise.resolve().then(() => {
        calls.push({ op, payload });
        return responder({ op, payload });
      });
      p.eq = (col, value) => { payload[col] = value; return p; };
      p.in = (_col, ids) => { payload.ids = ids; return p; };
      return p;
    };
    return run;
  };
  return {
    supabase: {
      rpc: (name, args) => chain(name)({ ...args }),
      from: () => ({
        insert: (row) => chain('insert')({ ...row }),
        update: (patch) => chain('update')({ ...patch }),
        delete: () => chain('delete')({}),
      }),
    },
  };
});

beforeEach(() => {
  disk.clear();
  rejectWrite = false;
  const storage = new Map();
  vi.stubGlobal('BroadcastChannel', undefined);
  vi.stubGlobal('localStorage', {
    getItem: (key) => storage.get(key) ?? null,
    setItem: (key, value) => storage.set(key, value),
    removeItem: (key) => storage.delete(key),
  });
});

afterEach(() => vi.unstubAllGlobals());

async function fresh() {
  calls.length = 0;
  responder = () => ({ error: null });
  vi.resetModules();
  const outbox = await import('./outbox.js');
  (await import('./cache.js')).setCacheOwner('fixture-user');
  await outbox.setOutboxOwner('fixture-user');
  return outbox;
}

const row = (id, day = '2026-09-05') => ({ id, day, grams: 100, kcal: 50 });

describe('outbox queue', () => {
  beforeEach(() => { calls.length = 0; });

  it('replays the same edit revision after reload and chains a later local edit', async () => {
    const ob = await fresh();
    const day = todayISO();
    const original = { ...row('a', day), grams: 100, meal_label_id: null };
    (await import('./cache.js')).cacheSet(`entries:${day}`, [original], { immediate: true });
    responder = () => ({ error: new TypeError('lost response') });
    await ob.queueUpdate('a', { grams: 175 }, { ...original, grams: 175 }, original);
    await ob.flushOutbox();
    const first = ob.outboxOps()[0];
    const projected = ob.applyOutbox([original], day)[0];
    await ob.queueUpdate('a', { grams: 190 }, { ...projected, grams: 190 }, projected);
    await ob.flushOutbox();

    const reloaded = await fresh();
    responder = ({ op, payload }) => {
      expect(op).toBe('edit_entry');
      return { data: { ...original, ...payload.p_changes, edit_revision: payload.p_edit_id }, error: null };
    };
    await reloaded.flushOutbox();
    expect(calls).toHaveLength(2);
    expect(calls[0].payload).toMatchObject({ p_edit_id: first.editId, p_expected: { grams: 100, edit_revision: null }, p_changes: { grams: 175 } });
    expect(calls[1].payload).toMatchObject({ p_expected: { grams: 175, edit_revision: first.editId }, p_changes: { grams: 190 } });
    expect(reloaded.cachedEntryDay(day, 'fixture-user')[0]).toMatchObject({ grams: 190, edit_revision: calls[1].payload.p_edit_id });
    expect(reloaded.outboxOps()).toHaveLength(0);
  });

  it('reports a stale editor without retrying or acknowledging its optimistic value', async () => {
    const ob = await fresh();
    const day = todayISO();
    const original = row('a', day);
    const confirmed = { ...original, grams: 175, edit_revision: 'confirmed' };
    (await import('./cache.js')).cacheSet(`entries:${day}`, [confirmed], { immediate: true });
    const summaries = [];
    ob.onOutbox((summary) => summaries.push(summary));
    responder = () => ({ error: { code: 'PT409' } });
    await ob.queueUpdate('a', { grams: 160 }, { ...original, grams: 160 }, original);
    await ob.flushOutbox();
    expect(summaries.at(-1)).toMatchObject({ conflicted: 1, dropped: 0 });
    expect(calls).toHaveLength(1);
    expect(ob.cachedEntryDay(day, 'fixture-user')).toEqual([confirmed]);
    expect(ob.outboxOps()).toHaveLength(0);
  });

  it('keeps delete after an attempted insert whose network response was lost', async () => {
    const ob = await fresh();
    responder = () => ({ error: new TypeError('offline') });
    await ob.queueInsert({ id: 'a', day: '2026-09-05', grams: 100 }, row('a'));
    await ob.flushOutbox();
    await ob.queueDelete('a');
    expect(ob.outboxOps().map((o) => o.op)).toEqual(['insert', 'delete']);
  });

  it('keeps update after an attempted insert whose network response was lost', async () => {
    const ob = await fresh();
    responder = () => ({ error: new TypeError('offline') });
    await ob.queueInsert({ id: 'a', day: '2026-09-05', grams: 100 }, row('a'));
    await ob.flushOutbox();
    await ob.queueUpdate('a', { grams: 250 }, { ...row('a'), grams: 250 });
    const ops = ob.outboxOps();
    expect(ops).toHaveLength(2);
    expect(ops[0].op).toBe('insert');
    expect(ops[0].payload.grams).toBe(100);
    expect(ops[1].payload.grams).toBe(250);
  });

  it('keeps an in-flight update before a later delete', async () => {
    const ob = await fresh();
    responder = () => ({ error: new TypeError('offline') });
    await ob.queueUpdate('b', { grams: 10 }, row('b'));
    await ob.flushOutbox();
    await ob.queueUpdate('b', { grams: 20 }, row('b'));
    await ob.queueDelete('b');
    expect(ob.outboxOps().map((o) => o.op)).toEqual(['update', 'delete']);
  });

  it('applyOutbox adds pending inserts of the day, overlays updates and hides deletes', async () => {
    const ob = await fresh();
    const server = [row('s1'), row('s2')];
    const queue = [
      { id: 'p1', op: 'insert', row: row('p1'), payload: {} },
      { id: 'p2', op: 'insert', row: row('p2', '2026-09-04'), payload: {} },
      { id: 's1', op: 'update', row: { ...row('s1'), grams: 999 }, payload: {} },
      { id: 's2', op: 'delete', row: null, payload: null },
    ];
    const out = ob.applyOutbox(server, '2026-09-05', queue);
    expect(out.map((e) => e.id)).toEqual(['s1', 'p1']); // s2 deleted, p2 is another day
    expect(out[0].grams).toBe(999);
    expect(out[0]._pending).toBe(true);
    expect(out[1]._pending).toBe(true);
  });

  it('a server row already carrying the id wins over its pending insert (no duplicate)', async () => {
    const ob = await fresh();
    const queue = [{ id: 'a', op: 'insert', row: row('a'), payload: {} }];
    expect(ob.applyOutbox([row('a')], '2026-09-05', queue).map((e) => e.id)).toEqual(['a']);
  });

  it('restores two moves of a pending insert and sends each atomic batch after the insert replay', async () => {
    const ob = await fresh();
    const day = '2026-09-05';
    const base = [{ ...row('b'), meal_label_id: 'dinner', sort_order: 0 }];
    const incoming = { ...row('a'), meal_label_id: null, sort_order: null, grams: 137.4, kcal: 120.6 };
    const server = new Map(base.map((entry) => [entry.id, entry]));
    responder = ({ op }) => {
      if (op === 'insert') server.set('a', { ...incoming, sort_order: 0 });
      return { error: new TypeError('response lost') };
    };
    await ob.queueInsert({ id: 'a', day, meal_label_id: null, grams: 137.4 }, incoming);
    await ob.flushOutbox();
    await ob.queueReorder(day, [
      { id: 'a', sort_order: 0, meal_label_id: 'dinner' },
      { id: 'b', sort_order: 1 },
    ], base);
    await ob.queueReorder(day, [{ id: 'b', sort_order: 0 }, { id: 'a', sort_order: 1 }], base);
    await ob.flushOutbox();

    const reloaded = await fresh();
    const pending = reloaded.applyOutbox(reloaded.cachedEntryDay(day, 'fixture-user'), day);
    expect(pending.map((entry) => entry.id)).toEqual(['b', 'a']);
    expect(pending[1]).toMatchObject({ grams: 137.4, kcal: 120.6, meal_label_id: 'dinner', _pending: true });
    expect(reloaded.cachedEntryDay(day, 'other-user')).toBeUndefined();

    responder = ({ op, payload }) => {
      if (op === 'insert') return { error: { code: '23505' } };
      expect(op).toBe('reorder_entries');
      expect(payload.p_day).toBe(day);
      for (const { id, ...patch } of payload.p_changes) server.set(id, { ...server.get(id), ...patch });
      return { error: null };
    };
    await reloaded.flushOutbox();
    await reloaded.flushOutbox();
    expect(calls.map((call) => call.op)).toEqual(['insert', 'reorder_entries', 'reorder_entries']);
    expect(reloaded.outboxOps()).toEqual([]);
    expect(server.size).toBe(2);
    expect(server.get('a')).toMatchObject({ id: 'a', grams: 137.4, kcal: 120.6, meal_label_id: 'dinner', sort_order: 1 });
    expect(reloaded.cachedEntryDay(day, 'fixture-user').map((entry) => entry.id)).toEqual(['b', 'a']);
  });

  it('shows the confirmed insert when the move is still offline, then applies a later edit in order', async () => {
    const ob = await fresh();
    const day = '2026-09-05';
    const incoming = { ...row('a'), meal_label_id: 'breakfast' };
    responder = ({ op }) => op === 'insert' ? { error: null } : { error: new TypeError('offline') };
    await ob.queueInsert({ id: 'a', day, meal_label_id: 'breakfast', grams: 100 }, incoming);
    await ob.queueReorder(day, [{ id: 'a', sort_order: 0, meal_label_id: null }], []);
    await ob.queueUpdate('a', { grams: 175 }, { ...incoming, grams: 175, meal_label_id: null });
    await ob.flushOutbox();
    const reloaded = await fresh();
    expect(reloaded.outboxOps().map((op) => op.op)).toEqual(['reorder', 'update']);
    const pending = reloaded.applyOutbox(reloaded.cachedEntryDay(day, 'fixture-user'), day);
    expect(pending).toEqual([{ ...incoming, grams: 175, meal_label_id: null, sort_order: 0, _pending: true }]);
    responder = () => ({ error: null });
    await reloaded.flushOutbox();
    expect(calls.map((call) => call.op)).toEqual(['reorder_entries', 'update']);
    expect(calls[1].payload.grams).toBe(175);
  });

  it.each(['update', 'delete'])('restores a confirmed %s after the move and an offline reload', async (action) => {
    const ob = await fresh();
    const day = todayISO();
    const original = { ...row('a', day), meal_label_id: 'breakfast' };
    responder = () => ({ error: new TypeError('offline') });
    await ob.queueInsert(original, original);
    await ob.flushOutbox();
    await ob.queueReorder(day, [{ id: 'a', sort_order: 0, meal_label_id: 'dinner' }], []);
    if (action === 'update') {
      const patch = { grams: 175, meal_label_id: 'dinner' };
      await ob.queueUpdate('a', patch, { ...original, ...patch, kcal: 87.5, _pending: true });
    } else await ob.queueDelete('a', day);
    await ob.flushOutbox();

    responder = () => ({ error: null });
    await ob.flushOutbox();
    expect(calls.slice(-3).map(({ op }) => op)).toEqual(['insert', 'reorder_entries', action]);
    const reloaded = await fresh();
    expect(reloaded.outboxOps()).toEqual([]);
    expect(reloaded.cachedEntryDay(day, 'fixture-user')).toEqual(action === 'update'
      ? [{ ...original, meal_label_id: 'dinner', grams: 175, kcal: 87.5, sort_order: 0 }]
      : []);
  });

  it('keeps an edit queued during a confirmed edit without resetting the moved position', async () => {
    const ob = await fresh();
    const day = todayISO();
    const original = { ...row('a', day), meal_label_id: 'breakfast', sort_order: 0 };
    responder = () => ({ error: new TypeError('offline') });
    await ob.queueReorder(day, [{ id: 'a', sort_order: 1, meal_label_id: 'dinner' }], [original]);
    await ob.flushOutbox();
    const moved = { ...original, sort_order: 1, meal_label_id: 'dinner' };
    await ob.queueUpdate('a', { grams: 175 }, { ...moved, grams: 175 });
    await ob.flushOutbox();

    responder = async ({ op, payload }) => {
      if (op !== 'update') return { error: null };
      if (payload.grams === 225) return { error: new TypeError('offline again') };
      await ob.queueUpdate('a', { grams: 225 }, { ...moved, grams: 225, sort_order: null, _pending: true });
      return { error: null };
    };
    await ob.flushOutbox();
    const reloaded = await fresh();
    const confirmed = reloaded.cachedEntryDay(day, 'fixture-user');
    expect(confirmed).toEqual([{ ...moved, grams: 175 }]);
    expect(reloaded.applyOutbox(confirmed, day, reloaded.outboxOps(), 'fixture-user')).toEqual([
      { ...moved, grams: 225, _pending: true },
    ]);
  });

  it('preserves a confirmed move when an older read returns before the next write is acknowledged', async () => {
    const ob = await fresh();
    const { cacheGet, cacheSet, cacheSetIfCurrent } = await import('./cache.js');
    const day = todayISO();
    const key = `entries:${day}`;
    const original = { ...row('a', day), meal_label_id: 'breakfast', sort_order: 0 };
    const previous = cacheSet(key, [original], { immediate: true });
    const moved = { ...original, sort_order: 1, meal_label_id: 'dinner' };
    responder = () => ({ error: new TypeError('offline') });
    await ob.queueReorder(day, [{ id: 'a', sort_order: 1, meal_label_id: 'dinner' }], previous);
    await ob.queueUpdate('a', { grams: 175 }, { ...moved, grams: 175 });
    await ob.flushOutbox();

    let staleRead;
    responder = ({ op }) => {
      if (op === 'update') staleRead = cacheSetIfCurrent(key, previous, [original]);
      return { error: null };
    };
    await ob.flushOutbox();
    expect(staleRead).toEqual([moved]);
    expect(ob.outboxOps()).toEqual([]);
    const confirmed = cacheGet(key);
    expect(confirmed).toEqual([{ ...moved, grams: 175 }]);
    const freshRows = [{ ...moved, grams: 175, kcal: 87.5 }];
    expect(cacheSetIfCurrent(key, confirmed, freshRows)).toBe(freshRows);
    expect(cacheGet(key)).toBe(freshRows);
  });

  it('keeps a move on lost RPC response and retries the same absolute positions', async () => {
    const ob = await fresh();
    const day = '2026-09-05';
    const base = [{ ...row('a'), meal_label_id: 'breakfast', sort_order: 0 }];
    const patches = [{ id: 'a', meal_label_id: null, sort_order: 0 }];
    responder = () => ({ error: new TypeError('response lost') });
    await ob.queueReorder(day, patches, base);
    await ob.flushOutbox();
    expect(ob.outboxOps()).toHaveLength(1);
    responder = () => ({ error: null });
    await ob.flushOutbox();
    expect(calls).toEqual([1, 2].map(() => ({
      op: 'reorder_entries', payload: { p_day: day, p_changes: patches },
    })));
    expect(ob.outboxOps()).toEqual([]);
  });

  it('does not apply a move that cannot be stored or that the server rejects', async () => {
    const ob = await fresh();
    const day = '2026-09-05';
    const base = [{ ...row('a'), meal_label_id: 'breakfast', sort_order: 0 }];
    const changes = [{ id: 'a', meal_label_id: 'missing-label', sort_order: 0 }];
    rejectWrite = true;
    expect(await ob.queueReorder(day, changes, base)).toBe(false);
    expect(ob.applyOutbox(base, day)).toBe(base);
    expect(calls).toEqual([]);
    rejectWrite = false;
    const onDrain = vi.fn();
    ob.onOutbox(onDrain);
    responder = () => ({ error: { code: '22023' } });
    expect(await ob.queueReorder(day, changes, base)).toBe(true);
    await ob.flushOutbox();
    expect(ob.applyOutbox(base, day)).toBe(base);
    expect(onDrain).toHaveBeenLastCalledWith({ synced: 0, dropped: 1 });
  });
});

describe('outbox flush', () => {
  for (const action of ['update', 'delete']) {
    it(`keeps an ${action} queued behind an insert already in flight`, async () => {
      const ob = await fresh();
      const server = new Map();
      let release;
      const held = new Promise((resolve) => { release = resolve; });
      responder = async ({ op, payload }) => {
        if (op === 'insert') {
          await held;
          if (server.has(payload.id)) return { error: { code: '23505' } };
          server.set(payload.id, { ...payload });
        } else if (op === 'update') server.set(payload.id, { ...server.get(payload.id), ...payload });
        else server.delete(payload.id);
        return { error: null };
      };
      await ob.setOutboxOwner('user-1');
      await ob.queueInsert({ id: 'a', day: '2026-09-05', grams: 100 }, row('a'));
      await vi.waitFor(() => expect(calls[0]?.op).toBe('insert'));
      if (action === 'update') await ob.queueUpdate('a', { grams: 250 }, { ...row('a'), grams: 250 });
      else await ob.queueDelete('a');
      expect(ob.outboxOps().map((o) => o.op)).toEqual(['insert', action]);
      expect(ob.outboxOps().every((o) => o.owner === 'user-1')).toBe(true);
      expect(ob.applyOutbox([], '2026-09-05').map((r) => r.grams)).toEqual(action === 'update' ? [250] : []);
      release();
      await ob.flushOutbox();
      expect(server.get('a')?.grams).toBe(action === 'update' ? 250 : undefined);
      expect(ob.outboxOps()).toEqual([]);
    });
  }

  for (const action of ['update', 'delete']) {
    it(`keeps the latest ${action} after reload and a 23505 insert replay`, async () => {
    const storage = new Map();
    vi.stubGlobal('localStorage', {
      getItem: (key) => storage.get(key) ?? null,
      setItem: (key, value) => storage.set(key, value),
    removeItem: (key) => storage.delete(key),
    });
    try {
      const ob = await fresh();
      responder = () => ({ error: new TypeError('lost insert response') });
      await ob.setOutboxOwner('user-1');
      await ob.queueInsert({ id: 'a', day: '2026-09-05', grams: 100 }, row('a'));
      await ob.flushOutbox();
      await ob.queueUpdate('a', { grams: 250 }, { ...row('a'), grams: 250 });
      expect(disk.get('user-1').map((o) => o.op)).toEqual(['insert', 'update']);
      await ob.flushOutbox();
      calls.length = 0;
      vi.resetModules();
      const reloaded = await import('./outbox.js');
      const server = new Map([['a', { id: 'a', grams: 100 }]]);
      responder = ({ op, payload }) => {
        if (op === 'insert') return { error: { code: '23505' } };
        if (op === 'update') server.set(payload.id, { ...server.get(payload.id), ...payload });
        if (op === 'delete') server.delete(payload.id);
        return { error: null };
      };
      await reloaded.flushOutbox(); // owner has not been restored: must not send
      expect(calls).toEqual([]);
      expect(reloaded.outboxOps()).toEqual([]);
      await reloaded.setOutboxOwner('user-1');
      expect(reloaded.outboxOps()[0].payload.grams).toBe(100);
      if (action === 'update') await reloaded.queueUpdate('a', { grams: 300 }, { ...row('a'), grams: 300 });
      else await reloaded.queueDelete('a');
      expect(reloaded.outboxOps().map((o) => o.op)).toEqual(['insert', action]);
      await reloaded.flushOutbox();
      expect(calls.map((c) => c.op)).toEqual(['insert', action]);
      expect(server.get('a')?.grams).toBe(action === 'update' ? 300 : undefined);
      expect(reloaded.outboxOps()).toEqual([]);
    } finally {
      vi.unstubAllGlobals();
    }
    });
  }

  it('preserves an attempted update and merges untouched patches after a reload', async () => {
    const storage = new Map();
    vi.stubGlobal('localStorage', {
      getItem: (key) => storage.get(key) ?? null,
      setItem: (key, value) => storage.set(key, value),
    removeItem: (key) => storage.delete(key),
    });
    try {
      const ob = await fresh();
      responder = () => ({ error: new TypeError('lost update response') });
      await ob.setOutboxOwner('user-1');
      await ob.queueUpdate('a', { food_id: 'food-1' }, row('a'));
      await ob.flushOutbox();
      await ob.queueUpdate('a', { grams: 250 }, { ...row('a'), grams: 250 });
      await ob.flushOutbox();
      vi.resetModules();
      const reloaded = await import('./outbox.js');
      const before = calls.length;
      await reloaded.flushOutbox(); // signed-in owner is not restored yet
      expect(calls).toHaveLength(before);
      await reloaded.setOutboxOwner('user-1');
      responder = () => ({ error: null });
      await reloaded.queueUpdate('a', { meal_label_id: 'label-1' }, { ...row('a'), grams: 250 });
      expect(reloaded.outboxOps()).toHaveLength(2);
      expect(reloaded.outboxOps()[0].payload).toEqual({ food_id: 'food-1' });
      expect(reloaded.outboxOps()[1].payload).toEqual({ grams: 250, meal_label_id: 'label-1' });
      await reloaded.flushOutbox();
      expect(reloaded.outboxOps()).toEqual([]);
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it('does not send an edit queued during insert after the account changes', async () => {
    const ob = await fresh();
    let release;
    const held = new Promise((resolve) => { release = resolve; });
    responder = ({ op }) => op === 'insert' ? held : { error: null };
    await ob.setOutboxOwner('user-1');
    await ob.queueInsert({ id: 'a', day: '2026-09-05', grams: 100 }, row('a'));
    await vi.waitFor(() => expect(calls.length).toBeGreaterThan(0));
    await ob.queueUpdate('a', { grams: 250 }, { ...row('a'), grams: 250 });
    const oldDrain = ob.flushOutbox();
    await ob.setOutboxOwner('user-2');
    release({ error: null });
    await oldDrain;
    await ob.flushOutbox();
    expect(calls.map((c) => c.op)).toEqual(['insert']);
    expect(ob.outboxOps()).toEqual([]);
    await ob.setOutboxOwner('user-1');
    expect(ob.outboxOps().map((o) => [o.op, o.owner])).toEqual([['update', 'user-1']]);
  });

  it('sends the ops in order and empties the queue', async () => {
    const ob = await fresh();
    await ob.queueInsert({ id: 'a', day: '2026-09-05', grams: 100 }, row('a'));
    await ob.queueDelete('z');
    await ob.flushOutbox();
    expect(calls.map((c) => c.op)).toEqual(['insert', 'delete']);
    expect(ob.outboxOps()).toEqual([]);
  });

  it('a duplicate primary key means the write already landed: the op is done, not retried', async () => {
    const ob = await fresh();
    responder = () => ({ error: { code: '23505', message: 'duplicate key' } });
    await ob.queueInsert({ id: 'a', day: '2026-09-05', grams: 100 }, row('a'));
    await ob.flushOutbox();
    expect(ob.outboxOps()).toEqual([]);
  });

  it('does not treat a 23505 update error as a successful insert replay', async () => {
    const ob = await fresh();
    responder = () => ({ error: { code: '23505', message: 'conflict' } });
    const seen = [];
    ob.onOutbox((summary) => seen.push(summary));
    await ob.queueUpdate('a', { grams: 250 }, { ...row('a'), grams: 250 });
    await ob.flushOutbox();
    expect(seen.at(-1)).toEqual({ synced: 0, dropped: 1 });
  });

  it('replaying the queue is idempotent: the retried insert carries the same id', async () => {
    const ob = await fresh();
    responder = () => ({ error: new TypeError('Failed to fetch') }); // offline
    await ob.queueInsert({ id: 'a', day: '2026-09-05', grams: 100 }, row('a'));
    await ob.flushOutbox();
    expect(ob.outboxOps()).toHaveLength(1); // still queued
    responder = () => ({ error: null });
    await ob.flushOutbox();
    expect(calls.map((c) => c.payload.id)).toEqual(['a', 'a']);
    expect(ob.outboxOps()).toEqual([]);
  });

  it('stops at the first transient failure and keeps everything behind it', async () => {
    const ob = await fresh();
    responder = () => ({ error: { message: 'timeout' } }); // no SQLSTATE = transient
    await ob.queueInsert({ id: 'a', day: '2026-09-05', grams: 100 }, row('a'));
    await ob.queueInsert({ id: 'b', day: '2026-09-05', grams: 100 }, row('b'));
    await ob.flushOutbox();
    expect(calls).toHaveLength(1);
    expect(ob.outboxOps().map((o) => o.id)).toEqual(['a', 'b']);
  });

  it('drops an op the server rejected on its merits and reports it', async () => {
    const ob = await fresh();
    responder = () => ({ error: { code: '23503', message: 'foreign key violation' } });
    const seen = [];
    ob.onOutbox((s) => seen.push(s));
    await ob.queueInsert({ id: 'a', day: '2026-09-05', grams: 100 }, row('a'));
    await ob.flushOutbox();
    expect(ob.outboxOps()).toEqual([]);
    expect(seen.at(-1)).toEqual({ synced: 0, dropped: 1 });
  });

  it('reports a rejected insert and its dependent edit as dropped', async () => {
    const ob = await fresh();
    let release;
    const held = new Promise((resolve) => { release = resolve; });
    responder = ({ op }) => op === 'insert' ? held : { error: null };
    const seen = [];
    ob.onOutbox((s) => seen.push(s));
    await ob.queueInsert({ id: 'a', day: '2026-09-05', grams: 100 }, row('a'));
    await vi.waitFor(() => expect(calls.length).toBeGreaterThan(0));
    await ob.queueUpdate('a', { grams: 250 }, { ...row('a'), grams: 250 });
    release({ error: { code: '23503' } });
    await ob.flushOutbox();
    expect(calls.map((c) => c.op)).toEqual(['insert']);
    expect(ob.outboxOps()).toEqual([]);
    expect(seen.at(-1)).toEqual({ synced: 0, dropped: 2 });
  });

  it('drops a PostgREST rejection instead of jamming the queue behind it', async () => {
    const ob = await fresh();
    // 8 characters, so the SQLSTATE shape alone would have read it as transient.
    responder = () => ({ error: { code: 'PGRST204', message: "column 'x' not found" } });
    await ob.queueInsert({ id: 'a', day: '2026-09-05', grams: 100 }, row('a'));
    await ob.queueInsert({ id: 'b', day: '2026-09-05', grams: 100 }, row('b'));
    await ob.flushOutbox();
    expect(ob.outboxOps()).toEqual([]);
  });

  it('never writes a queue left behind by another account', async () => {
    const ob = await fresh();
    responder = () => ({ error: new TypeError('Failed to fetch') }); // offline: it stays queued
    await ob.setOutboxOwner('user-1');
    await ob.queueInsert({ id: 'a', day: '2026-09-05', grams: 100 }, row('a'));
    await ob.flushOutbox();
    // Another account signs in on the same device before the queue drained.
    responder = () => ({ error: null });
    await ob.setOutboxOwner('user-2');
    calls.length = 0;
    await ob.flushOutbox();
    expect(calls).toEqual([]);
    expect(ob.outboxOps()).toEqual([]);
    await ob.setOutboxOwner('user-1');
    expect(ob.outboxOps().map((o) => o.id)).toEqual(['a']);
  });
});

describe('applyOutbox owner isolation (N11)', () => {
  it('hides another account\'s pending entry, keeps it queued and shows it to its owner', async () => {
    const ob = await fresh();
    responder = () => ({ error: new TypeError('offline') });
    await ob.setOutboxOwner('user-a');
    await ob.queueInsert({ id: 'a1', day: '2026-09-05', grams: 100 }, row('a1'));
    await ob.flushOutbox();
    const ids = (uid) => ob.applyOutbox([], '2026-09-05', ob.outboxOps(), uid).map((r) => r.id);
    expect(ids('user-b')).toEqual([]);
    expect(ids('user-a')).toEqual(['a1']);
    expect(ob.outboxOps().map((o) => o.id)).toEqual(['a1']);
  });
});

describe('whole-day deletion', () => {
  it('retries when connection returns before an in-flight failure is reported', async () => {
    const lifecycle = new EventTarget();
    vi.stubGlobal('window', lifecycle);
    vi.stubGlobal('document', new EventTarget());
    try {
      const ob = await fresh();
      let finish;
      responder = () => new Promise((resolve) => { finish = resolve; });
      await ob.queueDeleteDay(row('').day, ['synced']);
      await vi.waitFor(() => expect(calls.length).toBeGreaterThan(0));
      lifecycle.dispatchEvent(new Event('online'));
      responder = () => ({ error: null });
      finish({ error: new TypeError('late network failure') });
      await vi.waitFor(() => expect(ob.outboxOps()).toEqual([]));
      expect(calls).toHaveLength(2);
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it('retains both sorts of pending food until the batch is confirmed after reconnection', async () => {
    const ob = await fresh();
    const server = new Set(['synced', 'water']);
    const notices = [];
    ob.onOutbox((event) => notices.push(event));
    await ob.setOutboxOwner('fixture-user');
    responder = ({ payload }) => {
      if (payload.id === 'attempted') server.add('attempted'); // committed before the response was lost
      return { error: new TypeError('offline') };
    };
    await ob.queueInsert(row('attempted'), row('attempted'));
    await ob.flushOutbox();
    await ob.queueInsert(row('local'), row('local'));
    await ob.queueDeleteDay(row('').day, ['synced', 'attempted', 'local']);
    await ob.flushOutbox();

    expect(ob.outboxOps().map((op) => [op.op, op.attempted ?? false])).toEqual([
      ['insert', true], ['delete-many', false], ['insert', false],
    ]);
    expect(ob.applyOutbox([row('synced'), row('water')], row('').day).map(({ id }) => id)).toEqual(['water']);

    const assertBatchScope = (payload) => expect(payload).toMatchObject({ day: row('').day, owner: 'fixture-user' });
    responder = ({ op, payload }) => {
      if (op === 'insert') return { error: server.has(payload.id) ? { code: '23505' } : null };
      assertBatchScope(payload);
      payload.ids.forEach((id) => server.delete(id));
      return { error: new TypeError('lost delete response') };
    };
    await ob.flushOutbox();
    expect(ob.outboxOps().map((op) => op.op)).toEqual(['delete-many', 'insert']);
    expect(server).toEqual(new Set(['water']));

    responder = ({ payload }) => {
      payload.ids.forEach((id) => server.delete(id));
      return { error: null };
    };
    await ob.flushOutbox();
    expect(ob.outboxOps()).toEqual([]);
    expect(calls.filter(({ op, payload }) => op === 'insert' && payload.id === 'local')).toEqual([]);
    expect(server).toEqual(new Set(['water']));
    expect(notices.at(-1).deletedDays).toEqual([{ day: row('').day, ids: ['synced', 'attempted', 'local'] }]);
  });

  it('includes newly requested IDs once while an earlier deletion is still queued', async () => {
    const ob = await fresh();
    responder = () => ({ error: new TypeError('offline') });
    await ob.queueDeleteDay(row('').day, ['a']);
    await ob.queueDeleteDay(row('').day, ['a', 'b']);
    await ob.queueDeleteDay(row('').day, ['a', 'b']);
    await ob.flushOutbox();
    expect(ob.outboxOps().map((op) => op.ids)).toEqual([['a'], ['b']]);
    expect(ob.applyOutbox([row('a'), row('b'), row('c')], row('').day).map((r) => r.id)).toEqual(['c']);
    expect(ob.applyOutbox([row('a', '2026-09-06')], '2026-09-06').map((r) => r.id)).toEqual(['a']);
  });

  it('keeps a never-sent insert recoverable if the server rejects the batch', async () => {
    const ob = await fresh();
    const server = new Set(['synced', 'water']);
    responder = () => ({ error: new TypeError('offline') });
    await ob.queueDeleteDay(row('').day, ['synced', 'local']);
    await ob.queueInsert(row('local'), row('local'));
    await ob.flushOutbox();
    expect(ob.applyOutbox([row('synced'), row('water')], row('').day).map((r) => r.id)).toEqual(['water']);
    responder = ({ op }) => op === 'delete'
      ? { error: { code: '23503' } }
      : { error: new TypeError('still offline for insert') };
    await ob.flushOutbox();
    expect(ob.outboxOps().map((op) => op.id)).toEqual(['local']);
    expect(ob.applyOutbox([row('synced'), row('water')], row('').day).map((r) => r.id)).toEqual(['synced', 'water', 'local']);
    responder = ({ payload }) => { server.add(payload.id); return { error: null }; };
    await ob.flushOutbox();
    expect(ob.outboxOps()).toEqual([]);
    expect(server).toEqual(new Set(['synced', 'water', 'local']));
  });
});

describe('durable outbox writes', () => {
  it('rejects a new operation on quota failure without projecting a row or sending it', async () => {
    const ob = await fresh();
    rejectWrite = true;
    expect(await ob.queueInsert(row('a'), row('a'))).toBe(false);
    expect(ob.outboxOps()).toEqual([]);
    expect(ob.applyOutbox([], row('a').day)).toEqual([]);
    await ob.flushOutbox();
    expect(calls).toEqual([]);
  });

  it('keeps the same attempted id if storage fails as the server confirms the insert', async () => {
    const ob = await fresh();
    responder = () => {
      rejectWrite = true;
      return { error: null };
    };
    const seen = [];
    ob.onOutbox((notice) => seen.push(notice));
    expect(await ob.queueInsert(row('a'), row('a'))).toBe(true);
    await ob.flushOutbox();
    expect(ob.outboxOps()).toMatchObject([{ id: 'a', attempted: true }]);
    expect(seen.at(-1)).toMatchObject({ storageError: true, synced: 0 });
    expect(await ob.queueUpdate('a', { grams: 200 }, row('a'))).toBe(false);
    rejectWrite = false;
    responder = () => ({ error: { code: '23505' } });
    await ob.flushOutbox();
    expect(calls.map(({ payload }) => payload.id)).toEqual(['a', 'a']);
    expect(ob.outboxOps()).toEqual([]);
  });

  it('lets the current account sync while another account has offline entries queued', async () => {
    const ob = await fresh();
    responder = () => ({ error: new TypeError('offline') });
    await ob.queueInsert(row('a'), row('a'));
    await ob.flushOutbox();
    calls.length = 0;
    responder = () => ({ error: null });
    await ob.setOutboxOwner('account-b');
    await ob.queueInsert(row('b'), row('b'));
    await ob.flushOutbox();
    expect(calls.map(({ payload }) => [payload.id, payload.owner])).toEqual([['b', 'account-b']]);
    expect(ob.outboxOps()).toEqual([]);
    await ob.setOutboxOwner('fixture-user');
    expect(ob.outboxOps()).toMatchObject([{ id: 'a', owner: 'fixture-user' }]);
  });
});
