// Offline write queue for `entries`, persisted in localStorage.
//
// Why it exists: on a weak connection `await supabase.insert(...)` hangs for tens of
// seconds with no UI feedback, so the user taps "log" again — and again — and the three
// requests all land. Writes now go here first (synchronous, instant), the UI renders the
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

const KEY = 'nutri.outbox';
const listeners = new Set();
let owner = null; // uid stamped on each op; flush skips ops of another user (see below)
let inflight = null;
let sending = null;
let retryTimer;
let retryWait = 1000;

function read() {
  try { return JSON.parse(localStorage.getItem(KEY) || '[]'); }
  catch { return []; }
}

let ops = read();

function write(next) {
  try {
    localStorage.setItem(KEY, JSON.stringify(next));
    ops = next;
    return true;
  } catch {
    return false;
  }
}

function emit(summary = {}) {
  for (const fn of listeners) fn(summary);
}

/** Current queue. Stable reference until it changes (safe as React state). */
export const outboxOps = () => ops;

/** Subscribe to queue changes. The callback receives { synced, dropped }. */
export function onOutbox(fn) {
  listeners.add(fn);
  return () => listeners.delete(fn);
}

/** The signed-in user's uid. Ops are stamped with it so a queue left behind by one
 *  account is never written under another's (entries.owner defaults to auth.uid()). */
export function setOutboxOwner(uid) {
  if (owner === uid) return;
  owner = uid;
  clearTimeout(retryTimer);
  retryWait = 1000;
}

function enqueue(next) {
  if (!owner || !write(next)) return false;
  emit();
  flushOutbox();
  return true;
}

export function queueInsert(payload, row) {
  return queueInsertMany([{ payload, row }]);
}

export function queueInsertMany(items) {
  return enqueue([...ops, ...items.map(({ payload, row }) => ({ id: payload.id, op: 'insert', owner, payload, row }))]);
}

/** Patches a row. Only an insert never attempted on the network can be rewritten. */
export function queueUpdate(id, patch, row, base) {
  // An edit after a move must stay behind it, including when the insert has
  // never reached the server. Only compact writes on the same side of the move.
  const move = ops.findLastIndex((o) => o.owner === owner && o.op === 'reorder'
    && o.payload.some((position) => position.id === id));
  const same = (o, i) => i > move && o.owner === owner && o.id === id;
  const at = ops.findLastIndex(same);
  if (at >= 0 && ops[at].op === 'insert' && !ops[at].attempted && ops[at] !== sending) {
    const next = [...ops];
    next[at] = { ...next[at], payload: { ...next[at].payload, ...patch }, row };
    return enqueue(next);
  }
  if (!base) {
    const legacy = (o, i) => same(o, i) && o !== sending && o.op === 'update' && !o.editId;
    const patches = ops.filter(legacy).map((o) => o.payload);
    return enqueue([...ops.filter((o, i) => !legacy(o, i)),
      { id, op: 'update', owner, payload: Object.assign({}, ...patches, patch), row }]);
  }
  const prior = ops[at];
  if (prior?.op === 'update' && !prior.attempted && prior !== sending
    && prior.editId && prior.editId === base.edit_revision) {
    const next = [...ops];
    next[at] = { ...prior, payload: { ...prior.payload, ...patch }, row: { ...row, edit_revision: prior.editId } };
    return enqueue(next);
  }
  const editId = crypto.randomUUID();
  const expected = { grams: base.grams, meal_label_id: base.meal_label_id ?? null, edit_revision: base.edit_revision ?? null };
  return enqueue([...ops, { id, op: 'update', owner, payload: patch, expected, editId, row: { ...row, edit_revision: editId } }]);
}

/** Deletes a row. Only an insert never attempted on the network can be dropped. */
export function queueDelete(id, day) {
  const same = (o) => o.owner === owner && o.id === id;
  const first = ops.find(same);
  const rest = ops.filter((o) => !same(o) || o === sending || (o.op === 'insert' && o.attempted));
  return enqueue(first?.op === 'insert' && !first.attempted && first !== sending ? rest
    : [...rest, { id, op: 'delete', owner, day, payload: null, row: null }]);
}

// Keep attempted writes ahead of the batch so an insert cannot arrive after
// its delete. Keep untouched writes recoverable until the batch is confirmed.
export function queueDeleteDay(day, ids) {
  const pendingIds = new Set(ops.filter((o) => o.op === 'delete-many' && o.owner === owner && o.day === day).flatMap((o) => o.ids));
  const idsToDelete = [...new Set(ids)].filter((id) => !pendingIds.has(id));
  if (!idsToDelete.length) return true;
  const at = ops.findIndex((o) => o.owner === owner && o !== sending && !o.attempted && o.op !== 'delete-many');
  const index = at === -1 ? ops.length : at;
  const batch = { op: 'delete-many', owner, day, ids: idsToDelete };
  return enqueue([...ops.slice(0, index), batch, ...ops.slice(index)]);
}

export function cachedEntryDay(day, uid) {
  return cacheGet(`entries:${day}`) ?? ops.find((o) => o.op === 'reorder' && o.owner === uid && o.day === day)?.baseRows;
}

/** One durable write per gesture. The base makes an uncached day available during a reload. */
export function queueReorder(day, positions, baseRows) {
  return enqueue([...ops, { op: 'reorder', owner, day, payload: positions, baseRows }]);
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
export function applyOutbox(serverRows, day, queue = ops, uid) {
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
  if (op.op === 'insert') return directQuery(supabase.from('entries').insert({ ...op.payload, owner: op.owner }));
  if (op.op === 'update' && op.editId) return supabase.rpc('edit_entry', {
    p_id: op.id, p_edit_id: op.editId, p_expected: op.expected, p_changes: op.payload,
  });
  if (op.op === 'update') return directQuery(supabase.from('entries').update(op.payload).eq('id', op.id).eq('owner', op.owner));
  if (op.op === 'reorder') return supabase.rpc('reorder_entries', { p_day: op.day, p_changes: op.payload });
  if (op.op === 'delete-many') {
    const request = supabase.from('entries').delete().in('id', op.ids).eq('day', op.day);
    return directQuery(request.eq('owner', op.owner));
  }
  return directQuery(supabase.from('entries').delete().eq('id', op.id).eq('owner', op.owner));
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

// Drains the queue in order, stopping at the first transient failure (whatever is
// behind it is almost certainly offline too). Never throws.
async function drain() {
  let synced = 0;
  let dropped = 0;
  let conflicted = 0;
  let stopped = false;
  let storageError = false;
  let failedBatches = 0;
  const deletedDays = [];
  const changedDays = new Set();
  const started = owner;
  while (started && owner === started) {
    const at = ops.findIndex((op) => op.owner === started);
    if (at === -1) break;
    let op = ops[at];
    if (typeof window !== 'undefined' && globalThis.navigator?.onLine === false) { stopped = true; break; }
    if (offlineActive() && await hasOfflineDependency([op.payload?.food_id, op.payload?.recipe_id, op.payload?.meal_label_id, op.id].filter(Boolean))) { stopped = true; break; }
    if (owner !== started) break;
    if (ops[at] !== op) continue;
    // Persist the attempted flag before sending. A timeout may follow a commit.
    if (!op.attempted || offlineActive() && !op.operationId) {
      op = { ...op, attempted: true, ...(offlineActive() ? { operationId: op.operationId ?? crypto.randomUUID() } : {}) };
      if (!write(ops.map((queued, i) => i === at ? op : queued))) {
        storageError = true;
        break;
      }
    }
    let error, data;
    sending = op;
    try {
      ({ error, data } = await send(op));
    } catch (e) {
      error = e; // network failure: no SQLSTATE, therefore transient
    }
    sending = null;
    const failed = error && !(op.op === 'insert' && error.code === DONE);
    if (failed && (!isPermanent(error) || ((op.editId || op.operationId) && error.code === 'PGRST202'))) { stopped = true; break; }
    if (failed && op.operationId && !await retainLegacyEntry(op, mutationFor(op), error)) { storageError = true; break; }
    let remaining = ops.filter((queued) => queued !== op);
    const batch = op.op === 'delete-many';
    if (batch && !failed) {
      const ids = new Set(op.ids);
      remaining = remaining.filter((queued) => queued.owner !== started || !ids.has(queued.id)
        || (queued.row?.day && queued.row.day !== op.day));
    }
    if (failed && op.op === 'insert' && !op.operationId) {
      remaining = remaining.filter((queued) => queued.owner !== started || queued.id !== op.id);
    }
    const removed = ops.length - remaining.length;
    if (!failed && started === owner) remaining = acknowledgePositions(op, remaining, changedDays, op.editId ? data : null);
    if (!write(remaining)) { storageError = true; break; }
    if (batch && failed) failedBatches++;
    else if (batch) deletedDays.push({ day: op.day, ids: op.ids });
    else if (failed && op.editId && error.code === CONFLICT) conflicted++;
    else if (failed) dropped += removed;
    else synced++;
  }
  if (started === owner && (synced || dropped || conflicted || failedBatches || deletedDays.length || storageError)) {
    emit({ synced, dropped, ...(conflicted ? { conflicted } : {}), ...(changedDays.size ? { changedDays } : {}), ...(failedBatches ? { failedBatches } : {}), ...(deletedDays.length ? { deletedDays } : {}), ...(storageError ? { storageError } : {}) });
  }
  return started === owner && (stopped || storageError);
}

/** Sends the queue. Concurrent calls share the in-flight drain. Never throws. */
export function flushOutbox() {
  if (!inflight) {
    clearTimeout(retryTimer);
    inflight = drain().then((stopped) => {
      inflight = null;
      if (typeof window !== 'undefined' && owner && stopped && navigator.onLine !== false) {
        retryTimer = setTimeout(flushOutbox, retryWait);
        retryWait = Math.min(retryWait * 2, 30000);
      } else if (!stopped) retryWait = 1000;
      // Queued while draining, right after the loop saw an empty queue.
      if (!stopped && owner && ops.some((op) => op.owner === owner)) flushOutbox();
    });
  }
  return inflight;
}

// Retry points: regained connectivity and returning to the app. main.jsx already uses
// these same two events to check for a new service worker.
if (typeof window !== 'undefined') {
  // A connection can recover before the previous request reports its failure.
  // Retry after that drain rather than sharing only its failed promise.
  const retry = () => { if (inflight) void inflight.then(flushOutbox); else void flushOutbox(); };
  window.addEventListener('online', retry);
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'visible') retry();
  });
}
