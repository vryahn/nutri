// Offline write queue for `entries`, persisted in IndexedDB.
//
// Why it exists: on a weak connection `await supabase.insert(...)` hangs for tens of
// seconds with no UI feedback, so the user taps "log" again — and again — and the three
// requests all land. Writes now commit locally before the UI renders the
// row immediately and the network happens in the background.
//
// Idempotent by construction: the row's uuid is generated on the client and travels in
// the payload, so replaying an insert that already landed collides on the primary key
// (23505) and is dropped instead of duplicating. An insert already in flight stays
// ahead of later edits/deletes, including across a reload.
//
// Day deletion has one queue op with a fixed set of IDs, making remote retries idempotent.
import { supabase } from './supabase.js';
import { directQuery, hasOfflineDependency, offlineActive, retainLegacyEntry } from './offline.js';
import { cacheGet, cacheSet } from './cache.js';
import { entryQueue } from './outboxStorage.js';

const EMPTY = [];
const listeners = new Set();
const channel = typeof window !== 'undefined' && typeof BroadcastChannel !== 'undefined' ? new BroadcastChannel('nutri.entries-outbox') : null;
let active;

function emit(summary = {}) {
  for (const fn of listeners) fn(summary);
}

/** Current account's committed queue. Stable reference until published. */
export const outboxOps = () => active?.ops ?? EMPTY;

export function onOutbox(fn) {
  listeners.add(fn);
  return () => listeners.delete(fn);
}

async function refresh(scope, summary) {
  try {
    const { ops } = await entryQueue(scope.owner);
    if (scope !== active) return;
    scope.ops = ops;
    emit(summary);
  } catch { if (scope === active) emit({ storageError: true }); }
}

if (channel) channel.onmessage = ({ data }) => {
  const scope = active;
  if (scope?.owner !== data.owner) return;
  void refresh(scope, data.summary).then(() => {
    // Another tab can close immediately after committing a local change.
    if (!data.summary && scope === active) void flushOutbox();
  });
};

/** Restore only the signed-in account's operations. Other accounts stay on disk. */
export function setOutboxOwner(uid) {
  if (active?.owner === uid) return active?.ready;
  clearTimeout(active?.timer);
  active = uid ? { owner: uid, ops: EMPTY, wait: 1000 } : undefined;
  emit();
  if (active) {
    active.ready = refresh(active);
    return active.ready;
  }
}

async function enqueue(change, uid) {
  const scope = active;
  if (!scope || (uid !== undefined && scope.owner !== uid)) return false;
  try {
    const { ops, changed } = await entryQueue(scope.owner, queue => scope === active ? change(queue, scope.owner) : queue);
    if (changed) channel?.postMessage({ owner: scope.owner });
    if (scope !== active) return false;
    scope.ops = ops;
    if (changed) emit();
    void flushOutbox();
    return true;
  } catch { return false; }
}

export function queueInsert(payload, row, uid) {
  return queueInsertMany([{ payload, row }], uid);
}

export function queueInsertMany(items, uid) {
  return enqueue((ops, owner) => [...ops, ...items.map(({ payload, row }) => ({ id: payload.id, op: 'insert', owner, payload, row }))], uid);
}

/** Patches a row. Only an insert never attempted on the network can be rewritten. */
export function queueUpdate(id, patch, row, base, uid) {
  return enqueue((ops, owner) => {
    // Only compact writes on the same side of the last move.
    const move = ops.findLastIndex(o => o.op === 'reorder' && o.payload.some(position => position.id === id));
    const same = (o, i) => i > move && o.id === id;
    const at = ops.findLastIndex(same);
    if (at >= 0 && ops[at].op === 'insert' && !ops[at].attempted) {
      const next = [...ops];
      next[at] = { ...next[at], payload: { ...next[at].payload, ...patch }, row };
      return next;
    }
    if (!base) {
      const legacy = (o, i) => same(o, i) && !o.attempted && o.op === 'update' && !o.editId;
      const patches = ops.filter(legacy).map(o => o.payload);
      return [...ops.filter((o, i) => !legacy(o, i)),
        { id, op: 'update', owner, payload: Object.assign({}, ...patches, patch), row }];
    }
    const prior = ops[at];
    if (prior?.op === 'update' && !prior.attempted && prior.editId && prior.editId === base.edit_revision) {
      const next = [...ops];
      next[at] = { ...prior, payload: { ...prior.payload, ...patch }, row: { ...row, edit_revision: prior.editId } };
      return next;
    }
    const editId = crypto.randomUUID();
    const expected = { grams: base.grams, meal_label_id: base.meal_label_id ?? null, edit_revision: base.edit_revision ?? null };
    return [...ops, { id, op: 'update', owner, payload: patch, expected, editId, row: { ...row, edit_revision: editId } }];
  }, uid);
}

/** Deletes a row. Only an insert never attempted on the network can be dropped. */
export function queueDelete(id, day, uid) {
  return enqueue((ops, owner) => {
    const first = ops.find(o => o.id === id);
    const rest = ops.filter(o => o.id !== id || o.attempted);
    return first?.op === 'insert' && !first.attempted ? rest
      : [...rest, { id, op: 'delete', owner, day, payload: null, row: null }];
  }, uid);
}

// Keep attempted writes ahead of the batch so an insert cannot arrive after
// its delete. Keep untouched writes recoverable until the batch is confirmed.
export function queueDeleteDay(day, ids, uid) {
  return enqueue((ops, owner) => {
    const pendingIds = new Set(ops.filter(o => o.op === 'delete-many' && o.day === day).flatMap(o => o.ids));
    const idsToDelete = [...new Set(ids)].filter(id => !pendingIds.has(id));
    if (!idsToDelete.length) return ops;
    const at = ops.findIndex(o => !o.attempted && o.op !== 'delete-many');
    const index = at === -1 ? ops.length : at;
    const batch = { op: 'delete-many', owner, day, ids: idsToDelete };
    return [...ops.slice(0, index), batch, ...ops.slice(index)];
  }, uid);
}

export function cachedEntryDay(day, uid) {
  return cacheGet(`entries:${day}`) ?? outboxOps().find((o) => o.op === 'reorder' && o.owner === uid && o.day === day)?.baseRows;
}

/** One durable write per gesture. The base makes an uncached day available during a reload. */
export function queueReorder(day, positions, baseRows, uid) {
  return enqueue((ops, owner) => [...ops, { op: 'reorder', owner, day, payload: positions, baseRows }], uid);
}

function sortEntries(rows) {
  return [...rows].sort((a, b) => {
    const byOrder = (a.sort_order ?? Infinity) - (b.sort_order ?? Infinity);
    return byOrder || (a.created_at ?? '\uffff').localeCompare(b.created_at ?? '\uffff');
  });
}

function applyPositions(rows, positions, pending) {
  for (const { id, ...patch } of positions) {
    const row = rows.get(id);
    if (row) rows.set(id, pending ? { ...row, ...patch, _pending: true } : { ...row, ...patch });
  }
}

/**
 * Server rows for `day` with the queue applied on top: pending inserts appended,
 * pending updates overlaid, pending single or batch deletes removed. Pending rows carry _pending so the
 * card can say so. A later update/delete wins over an insert in flight.
 * With `uid`, ops stamped by another account are ignored (left intact in the queue).
 */
export function applyOutbox(serverRows, day, queue = outboxOps(), uid) {
  if (uid !== undefined) queue = queue.filter((o) => o.owner === uid);
  if (!queue.length) return serverRows;
  const deleting = new Set(queue.filter((o) => o.op === 'delete-many' && o.day === day).flatMap((o) => o.ids));
  const merged = new Map(serverRows.filter((r) => !deleting.has(r.id)).map((r) => [r.id, r]));
  let reordered = false;
  for (const o of queue) {
    if (o.op === 'reorder' && o.day === day) {
      applyPositions(merged, o.payload, true);
      reordered = true;
    } else if (o.op === 'delete') merged.delete(o.id);
    else if (o.op === 'insert' && o.row?.day === day && !deleting.has(o.id) && !merged.has(o.id)) {
      merged.set(o.id, { ...o.row, _pending: true });
      if (o.payload.sort_order !== undefined) reordered = true;
    } else if (o.op === 'update' && o.row && merged.has(o.id)) {
      const prior = merged.get(o.id);
      merged.set(o.id, { ...prior, ...o.row, sort_order: prior.sort_order, ...o.payload, _pending: true });
    }
  }
  return reordered ? sortEntries(merged.values()) : [...merged.values()];
}

// A 5-character SQLSTATE, or a PostgREST PGRSTnnn code, means the server rejected the
// write on its merits: retrying cannot help, so the op is dropped and reported. Anything
// else (fetch failure, timeout, gateway) is transient and stays queued. Exceptions: 23505
// is the idempotent replay of an insert that already landed (= done), and the RLS/JWT
// codes are transient because the session comes back after a refresh.
const DONE = '23505';
const CONFLICT = 'PT409';
const TRANSIENT_CODES = new Set(['42501', 'PGRST301', 'PGRST302']);
const PERMANENT_CODE = /^(?:[0-9A-Z]{5}|PGRST\d{3})$/;
const isPermanent = (error) => PERMANENT_CODE.test(error.code || '') && !TRANSIENT_CODES.has(error.code);

function mutationFor(op) {
  const common = { p_id: op.operationId, p_kind: op.op, p_resource: 'entries', p_body: op.payload ?? null,
    p_filter: { id: `eq.${op.id}` }, p_expected: null, p_on_conflict: null };
  if (op.op === 'insert') return { ...common, p_filter: {} };
  if (op.op === 'update' && op.editId) return { ...common, p_kind: 'rpc', p_resource: 'edit_entry', p_filter: {},
    p_body: { p_id: op.id, p_edit_id: op.editId, p_expected: op.expected, p_changes: op.payload } };
  if (op.op === 'reorder') return { ...common, p_kind: 'rpc', p_resource: 'reorder_entries', p_filter: {},
    p_body: { p_day: op.day, p_changes: op.payload } };
  if (op.op === 'delete-many') return { ...common, p_kind: 'delete', p_filter: { id: `in.(${op.ids.join(',')})`, day: `eq.${op.day}` } };
  return common;
}

async function send(op) {
  if (offlineActive() && op.operationId) {
    const { error, data } = await directQuery(supabase.rpc('offline_mutation', mutationFor(op)), op.owner);
    return { error, data: data?.value };
  }
  if (op.op === 'insert') return directQuery(supabase.from('entries').insert({ ...op.payload, owner: op.owner }), op.owner);
  if (op.op === 'update' && op.editId) return directQuery(supabase.rpc('edit_entry', {
    p_id: op.id, p_edit_id: op.editId, p_expected: op.expected, p_changes: op.payload,
  }), op.owner);
  if (op.op === 'update') return directQuery(supabase.from('entries').update(op.payload).eq('id', op.id).eq('owner', op.owner), op.owner);
  if (op.op === 'reorder') return directQuery(supabase.rpc('reorder_entries', { p_day: op.day, p_changes: op.payload }), op.owner);
  if (op.op === 'delete-many') {
    const request = supabase.from('entries').delete().in('id', op.ids).eq('day', op.day);
    return directQuery(request.eq('owner', op.owner), op.owner);
  }
  return directQuery(supabase.from('entries').delete().eq('id', op.id).eq('owner', op.owner), op.owner);
}

// Advance the base before removing a confirmed move, a write it depends on, or
// a later edit or deletion of a cached row. The diary may go offline before it refetches.
function acknowledgePositions(op, remaining, changedDays, savedRow) {
  const laterMoves = remaining.filter((o) => o.op === 'reorder' && o.owner === op.owner);
  const day = op.day ?? op.row?.day ?? laterMoves.find((o) => o.baseRows.some((row) => row.id === op.id))?.day;
  const move = laterMoves.find((o) => o.day === day);
  const key = `entries:${day}`;
  const cached = cacheGet(key);
  const affectsCachedRow = (op.op === 'update' || op.op === 'delete') && cached?.some((row) => row.id === op.id);
  if (op.op !== 'reorder' && !move && !affectsCachedRow && !(cached && op.op === 'insert')) return remaining;
  const rows = new Map((cached ?? op.baseRows ?? move.baseRows).map((row) => [row.id, row]));
  if (op.op === 'reorder') applyPositions(rows, op.payload, false);
  else if (op.op === 'insert') {
    // A replayed insert may already be in the server snapshot, possibly edited.
    if (!rows.has(op.id)) {
      const confirmed = { ...op.row, sort_order: op.payload.sort_order ?? 0 };
      delete confirmed._pending;
      rows.set(op.id, confirmed);
    }
  } else if (op.op === 'update' && rows.has(op.id)) {
    const prior = rows.get(op.id);
    const confirmed = savedRow ?? { ...prior, ...op.row, sort_order: prior.sort_order, ...op.payload };
    delete confirmed._pending;
    rows.set(op.id, confirmed);
  } else if (op.op === 'delete') rows.delete(op.id);
  else if (op.op === 'delete-many') for (const id of op.ids) rows.delete(id);
  const baseRows = cacheSet(key, sortEntries(rows.values()), { immediate: true });
  changedDays.add(day);
  return remaining.map((o) => o.op === 'reorder' && o.owner === op.owner && o.day === day ? { ...o, baseRows } : o);
}

// Drains in order, stopping at the first transient failure.
async function drain(scope) {
  const { owner } = scope;
  while (scope === active) {
    if (globalThis.navigator?.onLine === false) return true;
    // Always select and mark the latest head before yielding to the network.
    // Another tab may have edited, deleted or moved a pending row since the last read.
    const claim = await entryQueue(owner, queue => {
      const op = queue[0];
      if (scope !== active || !op || (op.attempted && (!offlineActive() || op.operationId))) return queue;
      return [{ ...op, attempted: true, ...(offlineActive() ? { operationId: op.storageId } : {}) }, ...queue.slice(1)];
    });
    if (scope !== active) break;
    const hadOps = scope.ops.length;
    scope.ops = claim.ops;
    const op = claim.ops[0];
    if (!op) {
      if (hadOps) emit();
      break;
    }
    if (offlineActive() && await hasOfflineDependency([op.payload?.food_id, op.payload?.recipe_id, op.payload?.meal_label_id, op.id].filter(Boolean))) return true;
    if (scope !== active) break;

    let error, data;
    try { ({ error, data } = await send(op)); }
    catch (failure) { error = failure; }
    const failed = error && !(op.op === 'insert' && error.code === DONE);
    if (failed && (!isPermanent(error) || ((op.editId || op.operationId) && error.code === 'PGRST202'))) return true;
    if (failed && op.operationId && !await retainLegacyEntry(op, mutationFor(op), error)) throw new Error('Rejected entry could not be saved for review');

    const batch = op.op === 'delete-many';
    const changedDays = new Set();
    let removed = 0;
    const ack = await entryQueue(owner, queue => {
      if (queue[0]?.storageId !== op.storageId) return queue;
      let remaining = queue.slice(1);
      if (batch && !failed) {
        const ids = new Set(op.ids);
        remaining = remaining.filter(queued => !ids.has(queued.id) || (queued.row?.day && queued.row.day !== op.day));
      }
      if (failed && op.op === 'insert' && !op.operationId) remaining = remaining.filter(queued => queued.id !== op.id);
      removed = queue.length - remaining.length;
      if (!failed && scope === active) remaining = acknowledgePositions(op, remaining, changedDays, op.editId ? data : null);
      return remaining;
    });

    const conflicted = failed && op.editId && error.code === CONFLICT;
    const summary = {
      synced: !failed && !batch ? 1 : 0,
      dropped: failed && !batch && !conflicted ? removed : 0,
      ...(conflicted ? { conflicted: 1 } : {}),
      ...(changedDays.size ? { changedDays } : {}),
      ...(batch && failed ? { failedBatches: 1 } : {}),
      ...(batch && !failed ? { deletedDays: [{ day: op.day, ids: op.ids }] } : {}),
    };
    if (ack.changed) channel?.postMessage({ owner, summary: { ...summary, changedDays: undefined } });
    if (scope === active) {
      scope.ops = ack.ops;
      emit(ack.changed ? summary : undefined);
    }
  }
  return false;
}

/** Concurrent calls within a page share one drain. Web Locks serialize tabs. */
export function flushOutbox() {
  const scope = active;
  if (!scope) return Promise.resolve();
  if (!scope.inflight) {
    clearTimeout(scope.timer);
    const run = () => drain(scope);
    scope.inflight = scope.ready.then(() => globalThis.navigator?.locks && navigator.onLine !== false
      ? navigator.locks.request(`nutri.entries-outbox:${scope.owner}`, run)
      : run()).catch(() => {
      if (scope === active) emit({ storageError: true, synced: 0 });
      return true;
    }).then(stopped => {
      scope.inflight = null;
      if (scope !== active) return;
      if (stopped && typeof window !== 'undefined' && navigator.onLine !== false) {
        scope.timer = setTimeout(flushOutbox, scope.wait);
        scope.wait = Math.min(scope.wait * 2, 30000);
      } else if (!stopped) {
        scope.wait = 1000;
        // A new operation may have committed as the drain read an empty queue.
        if (scope.ops.length) void flushOutbox();
      }
    });
  }
  return scope.inflight;
}

// Retry after losing or recovering a connection and returning to the app.
if (typeof window !== 'undefined') {
  const retry = () => {
    const scope = active;
    if (!scope) return;
    void refresh(scope);
    if (scope.inflight) void scope.inflight.then(() => { if (scope === active) void flushOutbox(); });
    else void flushOutbox();
  };
  window.addEventListener('online', retry);
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'visible') retry();
  });
}
