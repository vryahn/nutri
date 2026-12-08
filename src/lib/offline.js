import { bodyCaptureEffect, filtersFrom, getProjection, insertedEntryRows, matchesOfflineFilter, readFilters, rebaseBodyCapture, recipeEffects, rowsOf, selectRows, targetEffects } from './offlineProjection.js';

const TABLES = new Set(['foods', 'entries', 'recipes', 'recipe_items', 'targets', 'body_metrics', 'meal_labels']);
const WRITE_RPCS = new Set(['merge_prefs', 'save_recipe_checked', 'delete_recipe_with_snapshot', 'restore_recipe',
  'offline_body_capture', 'save_target_phase_checked', 'save_target_override_checked', 'delete_target_override', 'restore_target_override', 'save_targets_wizard']);
const READ_RPCS = new Set(['target_edit_rows', 'targets_wizard_snapshot', 'recipe_edit_snapshot']);
const READ_TABLES = new Set([...TABLES, 'prefs', 'entry_nutrients', 'recipe_per_100g', 'daily_totals']);
const MAX_SNAPSHOTS = 128;
const CACHE_MISS = 'LOCAL_CACHE_MISS';
const BODY_CAPTURE = 'offline_body_capture';
const BYPASS = 'x-nutri-direct';
const BASELINE = 'x-nutri-baseline';
const DIRECT_OWNER = 'x-nutri-direct-owner';
const LISTENERS = new Set();
let database;
let active;
let snapshot = { pending: [], blocked: [], storageError: false };
let prepareAttachment;
let confirmedAttachment;
function projectEntryView(base, params, ops) {
  const rows = new Map(rowsOf(base).map(row => [row.id, row]));
  for (const op of ops) for (const row of op.entryRows || []) {
    if (matchesOfflineFilter(row, readFilters(params))) rows.set(row.id, rows.get(row.id) ?? { ...row, ...(op.result ? {} : { _pending: true }) });
  }
  return selectRows([...rows.values()], params, { paginate: false });
}

export function configureOffline({ prepare, complete } = {}) {
  if (prepare) prepareAttachment = prepare;
  if (complete) confirmedAttachment = complete;
}

export const offlineState = () => snapshot;
export function subscribeOffline(listener) {
  LISTENERS.add(listener);
  return () => LISTENERS.delete(listener);
}
export const offlineActive = () => !!active;
export const getOfflineAvatar = (path) => active?.operations.findLast(op => op.attachment?.path === path)?.attachment?.blob ?? null;
export const withOfflineOwner = (query, owner) => query.setHeader ? query.setHeader(DIRECT_OWNER, owner) : query;
export const withOfflineBaseline = (query, row) => query.setHeader(BASELINE, encodeURIComponent(JSON.stringify(row)));
export function directQuery(query, owner) {
  if (!query.setHeader) return query;
  query.setHeader(BYPASS, '1');
  if (owner) query.setHeader(DIRECT_OWNER, owner);
  return query;
}

function publish(scope, change) {
  if (scope !== active) return;
  const operations = scope?.operations ?? [];
  snapshot = {
    pending: operations.filter(op => !op.error), blocked: operations.filter(op => op.error),
    storageError: !!scope?.storageError,
  };
  for (const listener of LISTENERS) listener(change);
}

function openDatabase() {
  if (!database) database = new Promise((resolve, reject) => {
    const request = indexedDB.open('nutri.offline', 1);
    request.onupgradeneeded = () => {
      const journal = request.result.createObjectStore('journal', { autoIncrement: true, keyPath: 'order' });
      journal.createIndex('owner', 'owner');
      const reads = request.result.createObjectStore('reads', { keyPath: ['owner', 'key'] });
      reads.createIndex('owner', 'owner');
    };
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
  }).catch(error => { database = null; throw error; });
  return database;
}

async function transaction(stores, mode, action) {
  const db = await openDatabase();
  return new Promise((resolve, reject) => {
    const tx = db.transaction(stores, mode, mode === 'readwrite' ? { durability: 'strict' } : undefined);
    tx.oncomplete = () => resolve(request?.result);
    tx.onabort = () => reject(tx.error || new Error('Local transaction aborted'));
    let request;
    try { request = action(tx); } catch (error) { tx.abort(); reject(error); }
  });
}

function safeStorageError(scope) {
  scope.storageError = true;
  publish(scope);
}

const getOwnerRecords = (store, owner) => transaction([store], 'readonly', tx => tx.objectStore(store).index('owner').getAll(owner));
const readOps = async (scope) => {
  scope.operations = await getOwnerRecords('journal', scope.owner);
  scope.storageError = false;
  publish(scope);
};

const channel = typeof window !== 'undefined' && typeof BroadcastChannel !== 'undefined' ? new BroadcastChannel('nutri.offline') : null;
if (channel) channel.onmessage = ({ data: owner }) => {
  const scope = active;
  if (scope?.owner !== owner) return;
  void Promise.all([readOps(scope), loadReads(scope)]).then(() => retryOffline()).catch(() => safeStorageError(scope));
};

async function loadReads(scope) {
  scope.reads = new Map((await getOwnerRecords('reads', scope.owner)).map(record => [record.key, record]));
}

export function setOfflineSession(session) {
  const owner = session?.user?.id;
  if (active?.owner === owner && active) {
    active.token = session.access_token;
    return;
  }
  const previous = active;
  previous?.controller.abort();
  clearTimeout(previous?.timer);
  active = owner ? {
    owner, token: session.access_token, reads: new Map(), operations: [], controller: new AbortController(),
    waiters: new Map(), running: null, wait: 1000, version: 0,
  } : undefined;
  const scope = active;
  publish(scope);
  if (scope) {
    scope.ready = Promise.all([readOps(scope), loadReads(scope)]).catch(() => safeStorageError(scope));
    void scope.ready.then(() => { if (scope === active) retryOffline(); });
  }
}

function localResponse(data, status = 200, options) {
  return new Response(status === 204 ? null : JSON.stringify(data), { status, headers: { 'Content-Type': 'application/json', ...options } });
}
const errorResponse = (code, message, status = 409) => localResponse({ code, message, details: null, hint: null }, status);
const sessionError = () => errorResponse('LOCAL_SESSION_CHANGED', 'Session changed before local save');
const storageError = () => errorResponse('LOCAL_STORAGE_ERROR', 'Unable to durably save this change on the device');
const cacheError = () => errorResponse(CACHE_MISS, 'Open this record online to download its current data');
const canNetwork = () => globalThis.navigator?.onLine !== false;
const optimistic = (scope) => scope.operations.filter(op => !op.error);
export const isOfflineCacheMiss = error => error?.code === CACHE_MISS;
export const hasPendingBodyCapture = (owner, day) => active?.owner === owner && optimistic(active).some(op =>
  op.mutation.p_resource === BODY_CAPTURE && op.mutation.p_body.p_day === day);


function byResource(scope, resource) {
  return [...scope.reads.values()].filter(record => record.resource === resource);
}

function fillEquality(row, params) {
  const filled = { ...row };
  for (const [key, expression] of Object.entries(filtersFrom(params))) {
    if (!(key in filled) && expression.startsWith('eq.')) filled[key] = expression.slice(3);
    if (!(key in filled) && expression === 'is.null') filled[key] = null;
  }
  return filled;
}

function normalizeRead(data, resource, params) {
  return Array.isArray(data) && READ_TABLES.has(resource) ? data.map(row => fillEquality(row, params)) : data;
}

function knownRows(scope, resource) {
  const rows = new Map();
  for (const { data, params } of byResource(scope, resource).sort((a, b) => a.updated - b.updated)) {
    const search = new URLSearchParams(params);
    for (const item of rowsOf(data)) {
      const row = fillEquality(item, search);
      const id = row.id ?? row.recipe_id ?? row.day;
      if (id != null) rows.set(id, { ...rows.get(id), ...row });
    }
  }
  return [...rows.values()];
}

function comparisonOnId(params) {
  const filters = filtersFrom(params);
  return Object.keys(filters).length === 1 && (filters.id?.startsWith('eq.') || filters.recipe_id?.startsWith('eq.'));
}

function filterContains(name, source, requested) {
  if (source === requested) return true;
  if (name !== 'day' || !requested) return false;
  const [operator, boundary] = source.split('.');
  if (!['gte', 'lte'].includes(operator)) return false;
  const inside = (day) => operator === 'gte' ? day >= boundary : day <= boundary;
  if (requested.startsWith('eq.')) return inside(requested.slice(3));
  if (requested.startsWith('in.(')) return requested.slice(4, -1).split(',').every(inside);
  return requested.startsWith(`${operator}.`) && inside(requested.slice(4));
}

function cachedBase(scope, resource, key, params) {
  const exact = scope.reads.get(key);
  if (exact) return normalizeRead(exact.data, resource, params);
  if (READ_RPCS.has(resource)) return undefined;
  if (resource === 'targets') return byResource(scope, 'target_edit_rows').at(-1)?.data;
  const requested = filtersFrom(params);
  if (Object.keys(requested).length !== readFilters(params).length) return undefined;
  const broad = byResource(scope, resource).filter(record => record.complete).filter(({ params: original }) => {
    const originalParams = new URLSearchParams(original);
    const filters = filtersFrom(originalParams);
    if (Object.keys(filters).length !== readFilters(originalParams).length) return false;
    return Object.entries(filters).every(([name, value]) => filterContains(name, value, requested[name]));
  });
  const keys = params.get('select')?.split(',') ?? [];
  for (const record of broad.sort((a,b) => b.updated - a.updated)) {
    const search = new URLSearchParams(record.params);
    const rows = rowsOf(record.data).map(row => fillEquality(row, search));
    const columns = new Set([...(search.get('select')?.split(',') ?? []), ...Object.keys(filtersFrom(search))]);
    if (!columns.has('*') && Object.keys(requested).some(key => !columns.has(key))) continue;
    const matching = rows.filter(row => matchesOfflineFilter(row, requested));
    if (!matching.length) return matching;
    if (!columns.has('*') && keys.some(key => !columns.has(key))) continue;
    return matching;
  }
  if (comparisonOnId(params)) {
    const [field, expression] = Object.entries(requested)[0];
    const found = knownRows(scope, resource).find(row => `eq.${row[field]}` === expression);
    if (found && !keys.includes('*') && keys.every(key => Object.hasOwn(found, key))) return [found];
  }
  return undefined;
}

function writeSnapshot(scope, record) {
  scope.reads.set(record.key, record);
  const stale = [...scope.reads.values()].sort((a, b) => a.updated - b.updated).slice(0, Math.max(0, scope.reads.size - MAX_SNAPSHOTS));
  stale.forEach(item => scope.reads.delete(item.key));
  return transaction(['reads'], 'readwrite', tx => {
    const store = tx.objectStore('reads');
    store.put(record);
    for (const item of stale) store.delete([scope.owner, item.key]);
  });
}

async function network(input, init, signal, timeout = 5500) {
  const controller = new AbortController();
  const stop = () => controller.abort(signal?.reason);
  const stopRequest = () => controller.abort(init.signal?.reason);
  if (signal?.aborted) stop();
  if (init.signal?.aborted) stopRequest();
  signal?.addEventListener('abort', stop, { once: true });
  init.signal?.addEventListener('abort', stopRequest, { once: true });
  const timer = setTimeout(() => controller.abort(), timeout);
  try { return await fetch(input, { ...init, signal: controller.signal }); }
  finally {
    clearTimeout(timer);
    signal?.removeEventListener('abort', stop);
    init.signal?.removeEventListener('abort', stopRequest);
  }
}

function organizeRead(resource, url, init) {
  const params = new URLSearchParams(url.search);
  if (READ_RPCS.has(resource) && init.body) params.set('arguments', init.body);
  params.sort();
  return { params, key: `${resource}?${params}` };
}

async function read(scope, resource, url, init) {
  const { key, params } = organizeRead(resource, url, init);
  const atStart = scope.version;
  const actions = optimistic(scope);
  const object = new Headers(init.headers).get('Accept')?.includes('application/vnd.pgrst.object+json');
  const render = (value) => object
    ? rowsOf(value).length === 1 ? localResponse(rowsOf(value)[0]) : errorResponse('PGRST116', 'Expected exactly one matching record', 406)
    : localResponse(value);
  const projection = (base, ops) => {
    const value = getProjection(normalizeRead(base, resource, params), resource, params, ops);
    return resource === 'entry_nutrients' ? projectEntryView(value, params, ops) : value;
  };
  const fromCache = () => {
    const base = cachedBase(scope, resource, key, params);
    const current = optimistic(scope);
    const value = projection(base, current);
    const bodyDay = resource === 'body_metrics' && params.get('day')?.startsWith('eq.') && params.get('owner') === `eq.${scope.owner}`;
    if (base !== undefined || (value != null && !Array.isArray(value)) || ((comparisonOnId(params) || bodyDay) && value?.length)) return render(value);
    return cacheError();
  };
  if (!canNetwork()) return fromCache();
  if (actions.length) {
    const cached = fromCache();
    if (cached.ok) return cached;
  }
  try {
    const response = await network(url, init, scope.controller.signal);
    if (scope !== active) return sessionError();
    if (!response.ok) return response.status >= 500 || response.status === 429 ? fromCache() : response;
    const payload = await response.clone().json();
    const data = object && !READ_RPCS.has(resource) ? rowsOf(payload) : payload;
    if (scope !== active) return sessionError();
    if (scope.version !== atStart) {
      const cached = fromCache();
      if (cached.ok) return cached;
      return render(projection(data, [...actions, ...optimistic(scope)].filter((op, i, all) => all.findLastIndex(other => other.id === op.id) === i)));
    }
    const complete = !params.has('limit') && !params.has('offset') && (!Array.isArray(data) || data.length < 1000);
    void writeSnapshot(scope, { owner: scope.owner, key, resource, params: String(params), data, complete, updated: Date.now() }).catch(() => {});
    if (!actions.length) return response;
    return render(projection(data, actions));
  } catch (error) {
    if (init.signal?.aborted) throw error;
    return scope === active ? fromCache() : sessionError();
  }
}

function defaults(resource, owner, row) {
  if (resource === 'recipe_items') return row;
  const values = {
    foods: { brand: null, kcal: 0, protein_g: 0, carbs_g: 0, fat_g: 0, micros: {}, source: 'manual', reviewed_at: null, portions: [], density_g_ml: null },
    entries: { sort_order: 0, meal_label_id: null, food_id: null, recipe_id: null, edit_revision: null, created_at: new Date().toISOString() },
    meal_labels: { sort_order: 0, archived_at: null },
    body_metrics: { metrics: {}, note: null, photo_paths: [] },
  }[resource];
  return { ...values, ...row, id: row.id ?? crypto.randomUUID(), owner: row.owner ?? owner };
}

function parseMutation(resource, rpc, url, init, owner) {
  const headers = new Headers(init.headers);
  const prefs = headers.get('Prefer') || '';
  const method = init.method;
  const kind = rpc ? 'rpc' : method === 'POST' ? (prefs.includes('resolution=merge-duplicates') ? 'upsert' : 'insert')
    : method === 'PATCH' ? 'update' : 'delete';
  let body = JSON.parse(init.body || 'null');
  if (kind === 'upsert' && resource === 'body_metrics') {
    // Conflict key owner/day preserves the existing UUID and any photo metadata.
    body = rowsOf(body).map(row => ({ ...row, id: row.id ?? crypto.randomUUID(), owner: row.owner ?? owner }));
  } else if (kind === 'insert' || kind === 'upsert') {
    body = Array.isArray(body) ? body.map(row => defaults(resource, owner, row)) : defaults(resource, owner, body);
  }
  return {
    p_id: crypto.randomUUID(), p_kind: kind, p_resource: resource, p_body: body,
    p_filter: rpc ? {} : filtersFrom(url.searchParams), p_expected: null, p_on_conflict: url.searchParams.get('on_conflict'),
  };
}

function exactBase(scope, url, resource) {
  const source = resource === 'targets' ? byResource(scope, 'target_edit_rows').at(-1)?.data ?? knownRows(scope, resource) : knownRows(scope, resource);
  const filters = filtersFrom(url.searchParams);
  const select = new URLSearchParams(Object.entries(filters));
  if (!Object.keys(filters).length) return knownRows(scope, resource);
  // Project a synthetic insert of only known server rows to apply the existing query predicates.
  return getProjection([], resource, select, [{ mutation: { p_kind: 'insert', p_resource: resource, p_body: source } }, ...optimistic(scope)]);
}

function prepareRpc(scope, op, baseline) {
  const { p_resource: resource, p_body: body } = op.mutation;
  if (resource === BODY_CAPTURE) {
    if (typeof body.p_id !== 'string' || typeof body.p_day !== 'string') return CACHE_MISS;
    const row = { id: body.p_id, owner: scope.owner, day: body.p_day, metrics: body.p_metrics };
    if (body.p_note != null) row.note = body.p_note;
    op.localResult = [row];
    op.provides = [row.id];
    op.effects = [bodyCaptureEffect(row)];
    return;
  }
  if (resource === 'merge_prefs') {
    const base = byResource(scope, 'prefs').sort((a, b) => a.updated - b.updated).at(-1);
    if (base) {
      const current = rowsOf(getProjection(base.data, 'prefs', new URLSearchParams(), optimistic(scope)))[0]?.data;
      op.mutation.p_expected = Object.fromEntries(Object.keys(body.patch).map(key => [key, current?.[key] ?? null]));
    }
    return;
  }
  const args = new URLSearchParams({ arguments: JSON.stringify({ p_recipe_id: body.p_recipe_id }) });
  const all = optimistic(scope);
  if (resource.includes('recipe')) {
    const base = getProjection(byResource(scope, 'recipe_edit_snapshot').find(record => new URLSearchParams(record.params).get('arguments') === args.get('arguments'))?.data,
      'recipe_edit_snapshot', args, all);
    if (resource === 'delete_recipe_with_snapshot') {
      if (!base?.recipe) return CACHE_MISS;
      op.localResult = { ...base, undo: JSON.stringify(base) };
      op.mutation.p_expected = { revision: base.revision };
      op.references = [body.p_recipe_id];
    } else if (resource === 'restore_recipe') {
      op.recipeSnapshot = JSON.parse(body.p_snapshot);
      op.recipeSnapshot.revision = `offline:${op.id}`;
      op.localResult = op.recipeSnapshot.recipe.id;
      op.provides = [op.localResult];
    } else {
      const id = body.p_recipe_id ?? body.p_creation_id;
      if (!id || (body.p_recipe_id && !base?.recipe)) return CACHE_MISS;
      const available = [...knownRows(scope, 'foods'), ...rowsOf(base?.items).map(item => item.foods).filter(Boolean), ...rowsOf(body.p_new_foods), ...rowsOf(baseline)];
      const foods = getProjection(available, 'foods', new URLSearchParams(), all);
      op.recipeSnapshot = {
        recipe: { ...base?.recipe, id, owner: scope.owner, created_at: base?.recipe?.created_at ?? new Date().toISOString(),
          name: body.p_name.trim(), cooked_weight_g: body.p_cooked_weight_g, portions: body.p_portions, source: body.p_source },
        items: body.p_items.map(item => ({ recipe_id: id, ...item, foods: foods.find(food => food.id === item.food_id) })),
        revision: `offline:${op.id}`,
      };
      op.localResult = id;
      op.provides = [id, ...rowsOf(body.p_new_foods).map(food => food.id)];
      op.references = body.p_items.map(item => item.food_id);
    }
    op.effects = recipeEffects(op, scope.owner);
  } else {
    const base = byResource(scope, 'target_edit_rows').at(-1)?.data ?? knownRows(scope, 'targets');
    const rows = getProjection(base, 'target_edit_rows', new URLSearchParams(), all);
    if (resource === 'delete_target_override') {
      const target = rows.find(row => row.id === body.p_id && row.day != null);
      if (!target) return CACHE_MISS;
      const { _revision: _ignored, ...row } = target;
      op.localResult = JSON.stringify(row);
      op.mutation.p_expected = Object.fromEntries(['day', 'label', 'kcal', 'protein_g', 'carbs_g', 'fat_g', 'micros', 'bounds']
        .filter(key => Object.hasOwn(row, key)).map(key => [key, row[key]]));
    }
    op.effects = targetEffects(op, rows, scope.owner);
  }
}

function resultResponse(op, result, url, headers, pending = false) {
  if (op.mutation.p_kind === 'rpc') return localResponse(result ?? null, 200, pending ? { 'x-nutri-pending': '1' } : {});
  if (!headers.get('Prefer')?.includes('return=representation')) return localResponse(null, 204);
  const rows = selectRows(rowsOf(result), url.searchParams);
  if (headers.get('Accept')?.includes('application/vnd.pgrst.object+json')) {
    if (rows.length !== 1) return errorResponse('PGRST116', 'Expected exactly one matching record', 406);
    return localResponse(rows[0]);
  }
  return localResponse(rows);
}

async function save(scope, resource, rpc, url, init, attachment) {
  if (scope !== active) return sessionError();
  const mutation = parseMutation(resource, rpc, url, init, scope.owner);
  const op = { id: resource === BODY_CAPTURE ? mutation.p_body?.p_id : mutation.p_id, owner: scope.owner, mutation, created: Date.now(), endpoint: `${url.origin}/rest/v1/rpc/${resource === BODY_CAPTURE ? BODY_CAPTURE : 'offline_mutation'}`,
    apiKey: new Headers(init.headers).get('apikey'), attachment };
  const headers = new Headers(init.headers);
  if (rpc) {
    const baseline = headers.get(BASELINE);
    try { if (prepareRpc(scope, op, baseline && JSON.parse(decodeURIComponent(baseline)))) return cacheError(); }
    catch { return cacheError(); }
  } else {
    const { p_kind: kind, p_body: body, p_filter: filters } = mutation;
    const provided = headers.get(BASELINE);
    const base = provided ? rowsOf(JSON.parse(decodeURIComponent(provided))) : ['update', 'delete'].includes(kind) ? exactBase(scope, url, resource) : [];
    if (kind === 'update' && base.length) op.baseline = base;
    if (resource === 'entries' && kind === 'insert') {
      op.entryRows = insertedEntryRows(rowsOf(body), getProjection(knownRows(scope, 'foods'), 'foods', new URLSearchParams(), optimistic(scope)),
        getProjection(knownRows(scope, 'recipes'), 'recipes', new URLSearchParams(), optimistic(scope)).map(row => ({
          ...row, ...getProjection(knownRows(scope, 'recipe_per_100g'), 'recipe_per_100g', new URLSearchParams(), optimistic(scope)).find(meta => meta.recipe_id === row.id),
        })), getProjection(knownRows(scope, 'meal_labels'), 'meal_labels', new URLSearchParams(), optimistic(scope)));
    }
    if ((kind === 'update' || kind === 'delete') && TABLES.has(resource) && base.length) {
      const expected = base.map(row => {
        const keys = (kind === 'update' ? Object.keys(body) : Object.keys(row)).filter(key =>
          Object.hasOwn(row, key) && !['id', 'owner', 'embedding', 'created_at', '_revision'].includes(key));
        return Object.fromEntries(keys.map(key => [key, row[key]]));
      });
      if (filters.id?.startsWith('eq.') && base.length === 1) mutation.p_expected = expected[0];
      else if (resource === 'targets' && base.every(row => row.id)) mutation.p_expected = expected.map((value, index) => ({ id: base[index].id, ...value }));
    }
    op.localResult = kind === 'delete' ? base : kind === 'update' ? base.map(row => ({ ...row, ...body })) : rowsOf(body);
    if (['insert', 'upsert'].includes(kind)) op.provides = rowsOf(body).map(row => row.id).filter(Boolean);
    if (resource === 'entries') op.references = rowsOf(body).flatMap(row => [row.food_id, row.recipe_id, row.meal_label_id]).filter(Boolean);
    if (headers.get('Prefer')?.includes('return=representation') && !op.localResult.length) {
      return cacheError();
    }
  }
  // The first surviving durable copy is the operation itself. UI changes only after commit.
  try {
    if (resource === BODY_CAPTURE) {
      let existing;
      await transaction(['journal'], 'readwrite', tx => {
        const store = tx.objectStore('journal');
        const find = store.index('owner').getAll(scope.owner);
        find.onsuccess = () => {
          existing = find.result.find(row => row.id === op.id);
          if (existing) return;
          const add = store.add(op);
          add.onsuccess = () => { op.order = add.result; };
        };
      });
      if (existing) {
        if (scope !== active) return sessionError();
        if (JSON.stringify(existing.mutation.p_body) !== JSON.stringify(op.mutation.p_body)) return errorResponse('PT409', 'Capture identifier already used');
        if (existing.error) return localResponse(existing.error, 409);
        return resultResponse(existing, existing.localResult, url, headers, true);
      }
    } else op.order = await transaction(['journal'], 'readwrite', tx => tx.objectStore('journal').add(op));
  } catch { safeStorageError(scope); return storageError(); }
  if (scope !== active) return sessionError();
  scope.version++;
  scope.operations.push(op);
  scope.storageError = false;
  publish(scope, { type: 'queued', op });
  channel?.postMessage(scope.owner);
  if (canNetwork()) {
    const attempt = new Promise(resolve => scope.waiters.set(op.id, resolve));
    retryOffline();
    let timer;
    const outcome = await Promise.race([attempt, new Promise(resolve => { timer = setTimeout(resolve, 850); })]);
    clearTimeout(timer);
    scope.waiters.delete(op.id);
    if (scope !== active) return sessionError();
    if (outcome?.error) return localResponse(outcome.error, 409);
    if (outcome) return resultResponse(op, outcome.result, url, headers);
  }
  return resultResponse(op, op.localResult, url, headers, true);
}

export async function offlineFetch(input, init = {}) {
  const url = new URL(input);
  const [, type, resource] = /^\/rest\/v1\/(?:(rpc)\/)?([^/]+)$/.exec(url.pathname) || [];
  const headers = new Headers(init.headers);
  if (headers.has(BYPASS)) {
    const owner = headers.get(DIRECT_OWNER);
    const scope = active;
    if (owner && scope?.owner !== owner) return sessionError();
    headers.delete(BYPASS);
    headers.delete(DIRECT_OWNER);
    if (owner) headers.set('Authorization', `Bearer ${scope.token}`);
    return network(input, { ...init, headers }, owner ? scope.controller.signal : undefined);
  }
  const scope = active;
  if (!resource) return url.pathname.startsWith('/storage/v1/') ? network(input, init, undefined, 10000) : fetch(input, init);
  if (headers.has(DIRECT_OWNER) && scope?.owner !== headers.get(DIRECT_OWNER)) return sessionError();
  if (!scope) {
    if ((!type && TABLES.has(resource) && ['POST', 'PATCH', 'DELETE'].includes(init.method)) || WRITE_RPCS.has(resource)) return sessionError();
    return fetch(input, init);
  }
  const method = init.method || 'GET';
  const readRequest = (method === 'GET' && READ_TABLES.has(resource)) || (type && READ_RPCS.has(resource));
  const writeRequest = type ? WRITE_RPCS.has(resource) : TABLES.has(resource) && ['POST', 'PATCH', 'DELETE'].includes(method);
  if (!readRequest && !writeRequest) return fetch(input, init);
  const token = headers.get('Authorization');
  if (token && token !== `Bearer ${scope.token}`) {
    // An old JWT from an in-flight request must never use a different active account.
    try {
      const part = token.split('.')[1].replace(/-/g, '+').replace(/_/g, '/');
      if (JSON.parse(atob(part)).sub !== scope.owner) return sessionError();
    } catch { return sessionError(); }
  }
  await scope.ready;
  if (scope !== active) return sessionError();
  if (readRequest) return read(scope, resource, url, init);
  return save(scope, resource, !!type, url, { ...init, method });
}

export async function queueAvatarMutation({ endpoint, apiKey, profile, attachment }) {
  const scope = active;
  if (!scope) return { error: { code: 'LOCAL_SESSION_CHANGED' } };
  await scope.ready;
  const response = await save(scope, 'merge_prefs', true, new URL('/rest/v1/rpc/merge_prefs', endpoint), {
    method: 'POST', headers: { apikey: apiKey }, body: JSON.stringify({ patch: { profile } }),
  }, attachment);
  return response.ok ? { error: null } : { error: await response.json() };
}

function changesWithReceipt(op, receipt) {
  const result = op.mutation.p_resource === 'targets' && op.mutation.p_kind === 'update'
    ? rowsOf(receipt.value).map(row => receipt.snapshots?.targets?.find(target => target.id === row.id) ?? row) : receipt.value;
  const confirmed = { ...op, result, confirmation: receipt.snapshots };
  if (op.mutation.p_resource === BODY_CAPTURE) confirmed.effects = rowsOf(result).map(row => bodyCaptureEffect(row, { confirmed: true }));
  if (receipt.snapshots?.recipe?.recipe && op.recipeSnapshot) {
    confirmed.effects = recipeEffects({ ...confirmed, recipeSnapshot: receipt.snapshots.recipe }, op.owner);
  }
  const targets = receipt.snapshots?.targets;
  if (Array.isArray(targets)) {
    confirmed.effects = (op.effects || []).filter(effect => effect.kind === 'delete');
    for (const row of targets) confirmed.effects.push({ kind: 'upsert', resource: 'targets', body: row,
      keys: row.day != null ? ['day'] : ['dow', 'valid_from'], replaceId: true });
  }
  return confirmed;
}

function rebaseAfter(confirmed, candidate) {
  const { mutation, confirmation, localResult, result, id } = confirmed;
  const body = candidate.mutation.p_body;
  const next = { ...candidate, mutation: { ...candidate.mutation, p_body: Array.isArray(body) ? body : body && { ...body } } };
  const from = next.mutation.p_body;
  const revision = `offline:${id}`;
  let updated = false;
  if (from && typeof from.p_expected === 'string' && from.p_expected === revision && confirmation?.recipe) {
    from.p_expected = confirmation.recipe.revision;
    updated = true;
  }
  if (mutation.p_resource === 'delete_recipe_with_snapshot' && from?.p_snapshot === localResult?.undo && result?.undo) {
    from.p_snapshot = result.undo;
    updated = true;
  }
  if (mutation.p_resource === 'delete_target_override' && from?.p_snapshot === localResult && typeof result === 'string') {
    from.p_snapshot = result;
    updated = true;
  }
  if (candidate.attempted) return candidate;
  if (next.mutation.p_expected?.revision === revision && confirmation?.recipe) {
    next.mutation.p_expected = { revision: confirmation.recipe.revision };
    updated = true;
  }
  if (confirmation?.targets?.length) {
    const oldTargets = (confirmed.effectsBefore || []).filter(effect => effect.resource === 'targets' && effect.kind === 'upsert').flatMap(effect => rowsOf(effect.body));
    const byTemp = new Map(oldTargets.map(row => [row.id, confirmation.targets.find(target => row.day != null ? target.day === row.day
      : target.dow === row.dow && target.valid_from === row.valid_from)]).filter(([, row]) => row));
    if (byTemp.has(from?.p_id)) { from.p_id = byTemp.get(from.p_id).id; updated = true; }
    if (from?.p_expected?._revision === revision && byTemp.has(from.p_expected.id)) {
      const row = byTemp.get(from.p_expected.id);
      from.p_expected = { id: row.id, _revision: row._revision };
      updated = true;
    }
    if (Array.isArray(from?.p_expected) && from.p_expected.includes(revision)) {
      const affected = confirmation.targets.filter(row => next.mutation.p_resource === 'save_targets_wizard'
        ? row.dow != null && row.valid_from === from.p_valid_from || from.p_exceptions.some(item => item.day === row.day)
        : row.dow != null && row.valid_from === from.p_old_valid_from);
      from.p_expected = [...from.p_expected.filter(value => value !== revision), ...affected.map(row => row._revision)];
      updated = true;
    }
    if (Array.isArray(next.mutation.p_expected) && next.mutation.p_expected.some(value => byTemp.has(value.id))) {
      next.mutation.p_expected = next.mutation.p_expected.map(value => byTemp.has(value.id) ? { ...value, id: byTemp.get(value.id).id } : value);
      updated = true;
    }
    const targetId = next.mutation.p_filter?.id?.split('.')[1];
    if (byTemp.has(targetId)) {
      next.mutation.p_filter = { ...next.mutation.p_filter, id: `eq.${byTemp.get(targetId).id}` };
      updated = true;
    }
    if (updated) {
      next.effects = next.effects?.map(effect => {
        const changed = rowsOf(effect.body).map(row => byTemp.has(row.id) ? { ...row, id: byTemp.get(row.id).id } : row);
        const filtered = effect.filter?.id?.split('.')[1];
        return { ...effect, ...(effect.body ? { body: Array.isArray(effect.body) ? changed : changed[0] } : {}),
          ...(byTemp.has(filtered) ? { filter: { ...effect.filter, id: `eq.${byTemp.get(filtered).id}` } } : {}) };
      });
    }
  }
  return updated ? next : candidate;
}

async function acknowledge(scope, op, receipt) {
  const confirmed = { ...changesWithReceipt(op, receipt), effectsBefore: op.effects };
  const reads = [];
  const updates = [];
  await transaction(['journal', 'reads'], 'readwrite', tx => {
    const journal = tx.objectStore('journal');
    const store = tx.objectStore('reads');
    const allReads = store.index('owner').getAll(scope.owner);
    const allOps = journal.index('owner').getAll(scope.owner);
    allReads.onsuccess = () => {
      for (const record of allReads.result) {
        const params = new URLSearchParams(record.params);
        let data = getProjection(normalizeRead(record.data, record.resource, params), record.resource, params, [confirmed]);
        if (record.resource === 'entry_nutrients') data = projectEntryView(data, params, [confirmed]);
        if (JSON.stringify(data) === JSON.stringify(record.data)) continue;
        const next = { ...record, data };
        store.put(next);
        reads.push(next);
      }
      if (op.mutation.p_resource === BODY_CAPTURE && confirmed.result?.[0]) {
        const row = confirmed.result[0];
        const params = new URLSearchParams({ day: `eq.${row.day}`, owner: `eq.${scope.owner}`, select: '*' });
        const record = { owner: scope.owner, resource: 'body_metrics', key: `body_metrics?${params}`, params: String(params),
          data: [row], complete: true, updated: Date.now() };
        store.put(record);
        reads.push(record);
      }
      if (confirmed.recipeSnapshot?.recipe?.id && receipt.snapshots?.recipe) {
        const params = new URLSearchParams({ arguments: JSON.stringify({ p_recipe_id: confirmed.recipeSnapshot.recipe.id }) });
        const record = { owner: scope.owner, resource: 'recipe_edit_snapshot', key: `recipe_edit_snapshot?${params}`, params: String(params),
          data: receipt.snapshots.recipe, complete: true, updated: Date.now() };
        store.put(record);
        reads.push(record);
      }
    };
    allOps.onsuccess = () => {
      let bodyRow = op.mutation.p_resource === BODY_CAPTURE ? confirmed.result?.[0] : null;
      for (const candidate of allOps.result.filter(candidate => candidate.order > op.order)) {
        let next = rebaseAfter(confirmed, candidate);
        if (bodyRow) ({ candidate: next, actual: bodyRow } = rebaseBodyCapture(next, op.mutation.p_body.p_id, bodyRow));
        if (next === candidate) continue;
        journal.put(next);
        updates.push(next);
      }
    };
    journal.delete(op.order);
  });
  for (const row of reads) scope.reads.set(row.key, row);
  scope.operations = scope.operations.filter(candidate => candidate.id !== op.id).map(candidate => updates.find(update => update.id === candidate.id) ?? candidate);
  scope.version++;
  publish(scope, { type: 'confirmed', op: confirmed });
  channel?.postMessage(scope.owner);
}

function dependencyOn(op, previous) {
  const before = previous.mutation;
  const after = op.mutation;
  const relatedIds = new Set([...(previous.provides || []), ...(previous.references || []),
    ...rowsOf(before.p_body).map(row => row.id), before.p_filter?.id?.split('.')[1], before.p_body?.p_id].filter(Boolean));
  const ids = [...(op.references || []), ...(op.provides || []), after.p_filter?.id?.split('.')[1], after.p_body?.p_id].filter(Boolean);
  if (ids.some(value => relatedIds.has(value))) return true;
  if (after.p_resource === 'restore_recipe' && after.p_body.p_snapshot === previous.localResult?.undo) return true;
  if (after.p_resource === 'restore_target_override' && after.p_body.p_snapshot === previous.localResult) return true;
  if (JSON.stringify(after.p_body?.p_expected)?.includes(`offline:${previous.id}`)) return true;
  if (after.p_resource === 'merge_prefs' && before.p_resource === 'merge_prefs') {
    return Object.keys(after.p_body.patch).some(key => Object.hasOwn(before.p_body.patch, key));
  }
  return false;
}

async function markBlocked(scope, op, error) {
  const next = { ...op, error };
  await transaction(['journal'], 'readwrite', tx => tx.objectStore('journal').put(next));
  scope.operations = scope.operations.map(row => row.id === op.id ? next : row);
  scope.version++;
  publish(scope, { type: 'blocked', op: next });
  channel?.postMessage(scope.owner);
}

export async function retainLegacyEntry(op, mutation, error) {
  const scope = active;
  if (!scope || scope.owner !== op.owner) return false;
  const kept = { id: mutation.p_id, owner: op.owner, mutation, error, attempted: true, created: Date.now(),
    endpoint: new URL('/rest/v1/rpc/offline_mutation', import.meta.env.VITE_SUPABASE_URL).href,
    apiKey: import.meta.env.VITE_SUPABASE_ANON_KEY, localResult: op.row, provides: op.op === 'insert' ? [op.id] : [],
    references: [op.payload?.food_id, op.payload?.recipe_id, op.payload?.meal_label_id].filter(Boolean),
  };
  try {
    await scope.ready;
    const existing = await getOwnerRecords('journal', scope.owner);
    if (existing.some(item => item.id === kept.id)) return true;
    kept.order = await transaction(['journal'], 'readwrite', tx => tx.objectStore('journal').add(kept));
    scope.operations.push(kept);
    publish(scope, { type: 'blocked', op: kept });
    channel?.postMessage(scope.owner);
    return true;
  } catch { safeStorageError(scope); return false; }
}

export async function hasOfflineDependency(values) {
  const scope = active;
  if (!scope) return false;
  await scope.ready;
  return scope === active && scope.operations.some(op => op.provides?.some(id => values.includes(id)));
}

export async function resolveOfflineOperation(id, retry) {
  const scope = active;
  if (!scope) return;
  await scope.ready;
  const op = scope.operations.find(value => value.id === id && value.error);
  if (!op) return;
  try {
    const next = { ...op };
    delete next.error;
    await transaction(['journal'], 'readwrite', tx => retry ? tx.objectStore('journal').put(next) : tx.objectStore('journal').delete(op.order));
    scope.version++;
    scope.operations = scope.operations.flatMap(value => value.id === id ? retry ? [next] : [] : [value]);
    publish(scope, { type: retry ? 'queued' : 'discarded', op });
    channel?.postMessage(scope.owner);
    retryOffline();
  } catch { safeStorageError(scope); }
}

async function drain(scope) {
  await readOps(scope);
  if (scope !== active || !canNetwork()) return false;
  for (const id of scope.operations.map(op => op.id)) {
    if (scope !== active) return false;
    let op = scope.operations.find(value => value.id === id);
    if (!op) continue;
    if (op.error || scope.operations.some(previous => previous.order < op.order && previous.error && dependencyOn(op, previous))) continue;
    if (!op.attempted) {
      op = { ...op, attempted: true };
      const attempted = op;
      await transaction(['journal'], 'readwrite', tx => tx.objectStore('journal').put(attempted));
      scope.operations = scope.operations.map(current => current.id === op.id ? op : current);
    }
    let response;
    const checkActive = () => {
      if (scope !== active) throw new Error('Session changed');
    };
    try {
      if (op.attachment) await prepareAttachment?.(op, checkActive);
      if (scope !== active) return false;
      response = await network(op.endpoint, {
        method: 'POST', headers: { 'Content-Type': 'application/json', 'Content-Profile': 'nutri',
          apikey: op.apiKey, Authorization: `Bearer ${scope.token}` }, body: JSON.stringify(op.mutation.p_resource === BODY_CAPTURE ? op.mutation.p_body : op.mutation),
      }, scope.controller.signal);
    } catch { return true; }
    if (scope !== active) return false;
    if (response.ok) {
      const receipt = await response.json();
      try {
        if (op.attachment) await confirmedAttachment?.(op, checkActive);
      } catch { return scope === active; }
      if (scope !== active) return false;
      await acknowledge(scope, op, receipt);
      scope.waiters.get(op.id)?.({ result: receipt.value });
      continue;
    }
    if ([401, 429].includes(response.status) || response.status >= 500) return true;
    const error = await response.json().catch(() => ({ code: 'LOCAL_SYNC_REJECTED', message: response.statusText }));
    if (['PGRST202', 'PGRST301', 'PGRST302', '40001', '40P01'].includes(error.code)) return true;
    await markBlocked(scope, op, error);
    scope.waiters.get(op.id)?.({ error });
  }
  return false;
}

export function retryOffline() {
  const scope = active;
  if (!scope || !canNetwork()) return;
  clearTimeout(scope.timer);
  if (scope.running) { scope.again = true; return; }
  const run = () => drain(scope);
  scope.running = scope.ready.then(() => navigator.locks
    ? navigator.locks.request(`nutri.offline:${scope.owner}`, run)
    : run()).catch(() => { safeStorageError(scope); return true; }).then(transient => {
    scope.running = null;
    if (scope !== active) return;
    if (scope.again) {
      scope.again = false;
      if (!transient) { retryOffline(); return; }
    }
    if (!transient) { scope.wait = 1000; return; }
    scope.timer = setTimeout(retryOffline, scope.wait);
    scope.wait = Math.min(scope.wait * 2, 30000);
  });
}

if (typeof window !== 'undefined') {
  window.addEventListener('online', retryOffline);
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'visible') retryOffline();
  });
}
