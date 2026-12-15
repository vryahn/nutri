const LEGACY_KEY = 'nutri.outbox';
let database;

function openDatabase() {
  if (!database) database = new Promise((resolve, reject) => {
    const request = indexedDB.open('nutri.entries-outbox', 1);
    request.onupgradeneeded = () => {
      const entries = request.result.createObjectStore('entries', { keyPath: 'storageId' });
      entries.createIndex('owner', 'owner');
      request.result.createObjectStore('migration');
    };
    request.onerror = () => reject(request.error);
    request.onsuccess = () => {
      const db = request.result;
      db.onversionchange = () => { db.close(); database = null; };
      resolve(db);
    };
  }).catch(error => { database = null; throw error; });
  return database;
}

function transaction(db, stores, mode, action) {
  return new Promise((resolve, reject) => {
    const tx = db.transaction(stores, mode, mode === 'readwrite' ? { durability: 'strict' } : undefined);
    let result;
    const read = (request, apply) => {
      request.onsuccess = () => {
        try { result = apply(request.result); }
        catch (error) { tx.abort(); reject(error); }
      };
    };
    tx.oncomplete = () => resolve(result);
    tx.onabort = () => reject(tx.error || new Error('Entry queue transaction aborted'));
    try { action(tx, read); }
    catch (error) { tx.abort(); reject(error); }
  });
}

async function migrate(db) {
  let raw;
  try { raw = localStorage.getItem(LEGACY_KEY); } catch { return; }
  if (raw === null) return;
  const legacy = JSON.parse(raw);
  if (!Array.isArray(legacy) || legacy.some(op => !op || typeof op.owner !== 'string' || !op.owner)) {
    throw new Error('Legacy entry queue has no account');
  }
  const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(raw));
  const fingerprint = Array.from(new Uint8Array(digest), byte => byte.toString(16).padStart(2, '0')).join('');
  const imported = await transaction(db, ['entries', 'migration'], 'readwrite', (tx, read) => {
    const migration = tx.objectStore('migration');
    read(migration.get('localStorage'), (previous) => {
      if (previous !== undefined) return previous === fingerprint;
      const entries = tx.objectStore('entries');
      legacy.forEach((op, position) => entries.add({ ...op, storageId: crypto.randomUUID(), position }));
      migration.add(fingerprint, 'localStorage');
      return true;
    });
  });
  // A crash or a storage restriction after the commit is harmless: the marker
  // prevents reimporting acknowledged operations. Keep any newer legacy value.
  try { if (imported && localStorage.getItem(LEGACY_KEY) === raw) localStorage.removeItem(LEGACY_KEY); }
  catch { /* IndexedDB already holds the imported entries. */ }
}

let ready;
function prepare() {
  ready ??= openDatabase().then(async db => {
    await migrate(db);
  }).catch(error => { ready = null; throw error; });
  return ready;
}

// Read and transform the current account's records in a single transaction.
export async function entryQueue(owner, change) {
  await prepare();
  const db = await openDatabase();
  return transaction(db, ['entries'], change ? 'readwrite' : 'readonly', (tx, read) => {
    const entries = tx.objectStore('entries');
    read(entries.index('owner').getAll(owner), records => {
      records.sort((a, b) => a.position - b.position);
      const next = change ? change(records) : records;
      if (next === records) return { ops: records, changed: false };
      const remaining = new Set(next.map(op => op.storageId));
      for (const op of records) if (!remaining.has(op.storageId)) entries.delete(op.storageId);
      const old = new Set(records);
      let position = -1;
      const ops = next.map(op => {
        // Keep existing order keys when removing an acknowledged operation.
        position = Math.max(position + 1, op.position ?? 0);
        if (old.has(op) && op.position === position) return op;
        const record = { ...op, storageId: op.storageId ?? crypto.randomUUID(), position };
        entries.put(record);
        return record;
      });
      return { ops, changed: true };
    });
  });
}
