// A page captures its cache at render time. A response from a signed-out
// session can therefore never populate the next account's diary or catalog.
import { todayISO } from './domain.js';

const KEY = 'nutri.cache';
const PERSIST = new Set(['foods', 'recipes', 'labels', 'targets', 'frequent']);
const persistable = (key) => PERSIST.has(key) || key.startsWith('frequent:') ||
  key.startsWith('foodmeta:') || key.startsWith('recipemeta:') || key === 'entries:' + todayISO();

function read(owner) {
  if (!owner) return new Map();
  try {
    const saved = localStorage.getItem(KEY + ':' + owner);
    // Migrate only rows whose ownership is explicit. Older unscoped caches
    // also contained labels and metadata with no way to identify the owner.
    const legacy = JSON.parse(localStorage.getItem(KEY) || '{}');
    if (saved) {
      localStorage.removeItem(KEY);
      return new Map(Object.entries(JSON.parse(saved)));
    }
    const rows = new Map();
    for (const [key, value] of Object.entries(legacy)) {
      if (key === 'frequent:' + owner) rows.set(key, value);
      if (!Array.isArray(value) || !persistable(key)) continue;
      const own = value.filter(row => row?.owner === owner || (key === 'foods' && row?.owner === null));
      if (own.length) rows.set(key, own);
    }
    if (rows.size) {
      try { localStorage.setItem(KEY + ':' + owner, JSON.stringify(Object.fromEntries(rows))); } catch { /* keep memory copy */ }
    }
    localStorage.removeItem(KEY);
    return rows;
  } catch { return new Map(); }
}

function createCache(owner) {
  const rows = read(owner);
  const diskKey = KEY + ':' + owner;
  let timer;
  let disabled = false;
  function persist() {
    if (!owner || disabled || session !== cache) return;
    try {
      localStorage.setItem(diskKey, JSON.stringify(Object.fromEntries([...rows].filter(([k]) => persistable(k)))));
    } catch {
      disabled = true;
      try { localStorage.removeItem(diskKey); } catch { /* restricted storage */ }
    }
  }
  const cache = {
    owner,
    cacheGet: key => session === cache ? rows.get(key) : undefined,
    cacheSet(key, value, { immediate = false } = {}) {
      if (session !== cache) return value;
      rows.set(key, value);
      if (owner && !disabled && persistable(key)) {
        if (immediate) persist();
        else if (!timer) timer = setTimeout(() => { timer = null; persist(); }, 0);
      }
      return value;
    },
    cacheSetIfCurrent(key, previous, value) {
      const current = cache.cacheGet(key);
      return current === previous ? cache.cacheSet(key, value) : current;
    },
    clear() {
      clearTimeout(timer);
      rows.clear();
      if (owner) try { localStorage.removeItem(diskKey); } catch { /* restricted storage */ }
    },
  };
  return cache;
}

let session = createCache(null);
export const getSessionCache = () => session;
export function setCacheOwner(owner) {
  if (session.owner === owner) return;
  session.clear();
  session = createCache(owner);
}
export const cacheGet = key => session.cacheGet(key);
export const cacheSet = (...args) => session.cacheSet(...args);
export const cacheSetIfCurrent = (...args) => session.cacheSetIfCurrent(...args);
export const cacheClear = () => session.clear();
