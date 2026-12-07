import { supabase } from './supabase.js';
import { configureOffline, directQuery } from './offline.js';

const FIELDS = 'id, metrics, note, photo_paths';
const STORE = 'operations';
let database;
let session = null;
let snapshot = { owner: null, pending: [], syncing: false, storageError: false };
const listeners = new Set();

export function readBodyDay(owner, day, { direct = false } = {}) {
  const query = supabase.from('body_metrics').select(FIELDS).eq('owner', owner).eq('day', day).maybeSingle();
  return direct ? directQuery(query) : query;
}

export function matchBodyRow(query, owner, day, row, fields) {
  query.eq('id', row.id).eq('owner', owner).eq('day', day);
  for (const key of fields) {
    const value = row[key];
    if (value == null) query.is(key, null);
    else query.eq(key, typeof value === 'object' ? JSON.stringify(value) : value);
  }
  return query;
}

function openDatabase() {
  if (!database) {
    database = new Promise((resolve, reject) => {
      const request = indexedDB.open('nutri.bodyPhotos', 1);
      request.onupgradeneeded = () => {
        const store = request.result.createObjectStore(STORE, { keyPath: ['owner', 'day', 'path'] });
        store.createIndex('owner', 'owner');
      };
      request.onsuccess = () => resolve(request.result);
      request.onerror = () => reject(request.error);
    }).catch((error) => {
      database = undefined;
      throw error;
    });
  }
  return database;
}

// Wait for the transaction commit, including for writes to the local journal.
async function journal(mode, action) {
  const db = await openDatabase();
  return new Promise((resolve, reject) => {
    const tx = db.transaction(STORE, mode, mode === 'readwrite' ? { durability: 'strict' } : undefined);
    const request = action(tx.objectStore(STORE));
    tx.oncomplete = () => resolve(request?.result);
    tx.onabort = () => reject(tx.error);
  });
}

function publish(scope, patch, change) {
  if (scope !== session) return;
  snapshot = { ...snapshot, ...patch };
  for (const listener of listeners) listener(change);
}

export const bodyPhotoState = () => snapshot;
export const bodyPhotoSession = (owner) => session?.owner === owner ? session : null;

export function subscribeBodyPhotos(listener) {
  listeners.add(listener);
  return () => listeners.delete(listener);
}

export function setBodyPhotoOwner(owner) {
  if ((session?.owner ?? null) === owner) return;
  clearTimeout(session?.timer);
  session = owner ? { owner, running: null, again: false, retryWait: 1000 } : null;
  publish(session, { owner, pending: [], syncing: false, storageError: false });
  retryBodyPhotos();
}

function checkSession(scope) {
  if (!scope || session !== scope) throw new Error('Photo session changed');
}

export async function queueBodyPhotos(scope, day, operations) {
  checkSession(scope);
  const { owner } = scope;
  if (operations.some(({ path }) => !path.startsWith(`${owner}/`) || path.includes('..'))) {
    throw new Error('Invalid photo path');
  }
  const createdAt = Date.now();
  await journal('readwrite', (store) => {
    checkSession(scope);
    operations.forEach((op, index) => store.add({ ...op, owner, day, createdAt: createdAt + index }));
  });
  if (scope === session) retryBodyPhotos();
}

function missingObject(error) {
  // Storage can return HTTP 400 with an object-specific 404 in the JSON body.
  const code = String(error.statusCode ?? '').replace(/[^a-z]/gi, '').toLowerCase();
  return [400, 404].includes(error.status) && (
    ['nosuchkey', 'notfound'].includes(code)
    || /^(?:the )?object (?:was )?not found\.?$/i.test(error.message)
  );
}

async function sameBlob(first, second) {
  if (first.size !== second.size) return false;
  const [a, b] = await Promise.all([first.arrayBuffer(), second.arrayBuffer()]);
  const other = new Uint8Array(b);
  return new Uint8Array(a).every((byte, index) => byte === other[index]);
}

export async function confirmBodyPhotoStorage(op, checkActive) {
  const storage = supabase.storage.from('body-photos');
  checkActive();
  if (op.storageDone && op.kind === 'delete') return false;
  if (!op.storageDone) {
    if (op.kind === 'add') {
      const { error } = await storage.upload(op.path, op.blob, { contentType: 'image/jpeg', upsert: false });
      checkActive();
      if (!error) return true;
      const actual = await storage.download(op.path, {}, { cache: 'no-store' });
      checkActive();
      if (actual.error || !await sameBlob(op.blob, actual.data)) throw error;
      // A CDN can serve matching bytes after deletion. Confirm the live object too.
      checkActive();
      const metadata = await storage.info(op.path);
      checkActive();
      if (metadata.error) throw metadata.error;
      return true;
    }
    const { data, error } = await storage.remove([op.path]);
    checkActive();
    if (!error && data?.some(({ name }) => name === op.path)) return false;
  }

  const { error } = await storage.info(op.path);
  checkActive();
  if (error && missingObject(error)) return false;
  if (error) throw error;
  if (op.kind === 'delete') throw new Error('Photo still exists');
  // Another client may have completed a later deletion after our metadata write.
  // Once the bytes are acknowledged locally, never upload the same path again.
  return true;
}

async function changeReference(scope, { owner, day, path }, present) {
  for (let attempt = 0; attempt < 3; attempt++) {
    checkSession(scope);
    const { data: row, error } = await readBodyDay(owner, day, { direct: true });
    checkSession(scope);
    if (error) throw error;
    const previous = row?.photo_paths || [];
    if (previous.includes(path) === present) return previous;
    const next = present ? [...previous, path] : previous.filter((value) => value !== path);
    const table = supabase.from('body_metrics');
    const empty = row && !next.length && !Object.keys(row.metrics || {}).length && !row.note;
    const query = !row ? table.insert({ owner, day, photo_paths: next }) : empty
      ? matchBodyRow(table.delete(), owner, day, row, ['metrics', 'note', 'photo_paths'])
      : matchBodyRow(table.update({ photo_paths: next }), owner, day, row, ['photo_paths']);
    const written = await directQuery(query.select('photo_paths'));
    checkSession(scope);
    if (written.error?.code === '23505' && !row) continue;
    if (written.error) throw written.error;
    if (written.data.length) return next;
  }
  throw new Error('Photo reference changed concurrently');
}

async function drain(scope) {
  try {
    if (scope !== session) return;
    const { owner } = scope;
    const operations = await journal('readonly', (store) => store.index('owner').getAll(owner));
    const syncing = operations.length > 0 && navigator.onLine !== false;
    publish(scope, {
      pending: operations.map(({ day, path }) => ({ day, path })), syncing, storageError: false,
    });
    if (!syncing) return;

    for (const op of operations.sort((a, b) => a.createdAt - b.createdAt)) {
      if (scope !== session) return;
      try {
        const present = await confirmBodyPhotoStorage(op, () => checkSession(scope));
        checkSession(scope);
        if (!op.storageDone) {
          const { blob: _blob, ...acknowledged } = op;
          await journal('readwrite', (store) => store.put({ ...acknowledged, storageDone: true }));
        }
        const paths = await changeReference(scope, op, present);
        await journal('readwrite', (store) => store.delete([op.owner, op.day, op.path]));
        const pending = snapshot.pending.filter(({ day, path }) => day !== op.day || path !== op.path);
        publish(scope, { pending }, { owner, day: op.day, paths });
      } catch {
        // Each path has its own intent. A failed one stays pending while the other photos can finish.
      }
    }
  } catch {
    publish(scope, { storageError: true });
  } finally {
    publish(scope, { syncing: false });
  }
}

export function retryBodyPhotos(afterRunning = true) {
  const scope = session;
  if (!scope) return;
  clearTimeout(scope.timer);
  if (scope.running) {
    if (afterRunning) scope.again = true;
    return scope.running;
  }
  const run = () => drain(scope);
  // The owner-specific lock keeps two tabs from replaying the same journal entry.
  scope.running = Promise.resolve().then(() => navigator.locks
    ? navigator.locks.request(`nutri.bodyPhotos:${scope.owner}`, run)
    : run()
  ).catch(() => publish(scope, { storageError: true })).finally(() => {
    scope.running = null;
    if (scope === session && snapshot.pending.length > 0 && navigator.onLine !== false && !scope.again) {
      scope.timer = setTimeout(retryBodyPhotos, scope.retryWait);
      scope.retryWait = Math.min(scope.retryWait * 2, 30000);
    }
    if (scope === session && scope.again) {
      scope.again = false;
      retryBodyPhotos();
    }
  });
  return scope.running;
}

if (typeof window !== 'undefined') {
  window.addEventListener('online', () => retryBodyPhotos());
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'visible') retryBodyPhotos();
  });
}

configureOffline({
  async prepare(op, checkActive) {
    const { path, blob } = op.attachment;
    if (!path || !blob) return;
    if (!path.startsWith(`${op.owner}/avatar/`)) throw new Error('Invalid avatar path');
    await confirmBodyPhotoStorage({ kind: 'add', path, blob }, checkActive);
  },
  async complete(op, checkActive) {
    const activePath = op.mutation.p_body.patch.profile.avatar_path;
    const paths = (op.attachment.obsolete || []).filter(path => path?.startsWith(`${op.owner}/avatar/`) && path !== activePath);
    for (const path of paths) await confirmBodyPhotoStorage({ kind: 'delete', path }, checkActive);
  },
});
