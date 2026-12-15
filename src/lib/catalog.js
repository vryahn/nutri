import { supabase } from './supabase.js';
import { subscribeOffline } from './offline.js';
import { cacheGet, cacheSet } from './cache.js';
import { isWaterSentinel } from './domain.js';

export const FOOD_COLUMNS =
  'id,name,brand,kcal,protein_g,carbs_g,fat_g,micros,portions,density_g_ml,source,owner,reviewed_at';
export const RECIPE_NUTRIENTS = 'kcal,protein_g,carbs_g,fat_g,micros,micros_complete';

const STORAGE_KEY = 'nutri.search-catalog';
const PAGE_SIZE = 250;
const EMPTY = { foods: [], recipes: [], complete: false, status: 'idle' };
let snapshot = EMPTY;
let session = null;
let request = null;
const listeners = new Set();

export function subscribeCatalog(listener) {
  listeners.add(listener);
  return () => listeners.delete(listener);
}
export const getCatalogSnapshot = () => snapshot;
export const getCatalogSession = () => session;

function publish(value) {
  snapshot = value;
  for (const listener of listeners) listener();
}

function readSnapshot(owner) {
  try {
    const stored = JSON.parse(localStorage.getItem(STORAGE_KEY));
    if (stored?.owner === owner && stored?.version === 1
      && Array.isArray(stored.foods) && Array.isArray(stored.recipes)) return stored;
  } catch {
    // The network can still seed the catalog if storage is blocked or corrupt.
  }
  return null;
}

function persist(value) {
  try {
    localStorage.setItem(STORAGE_KEY, JSON.stringify({
      version: 1, owner: session.owner, foods: value.foods, recipes: value.recipes,
    }));
    return true;
  } catch {
    // Keep the previous complete snapshot if the next one exceeds the quota.
    return false;
  }
}

const visibleFood = (food, owner) => (food.owner === null || food.owner === owner) && !isWaterSentinel(food);

export function setCatalogOwner(owner) {
  if ((session?.owner ?? null) === owner) return;
  request?.abort();
  request = null;
  if (session) {
    try { localStorage.removeItem(STORAGE_KEY); } catch { /* storage is blocked */ }
  }
  session = owner ? { owner } : null;
  if (!owner) {
    publish(EMPTY);
    return;
  }
  const stored = readSnapshot(owner);
  publish(stored ? { foods: stored.foods, recipes: stored.recipes, complete: true, status: 'idle' } : {
    ...EMPTY,
    // The previous cache may be capped and carry another account's rows.
    foods: (cacheGet('foods') || []).filter((food) => visibleFood(food, owner)),
    recipes: (cacheGet('recipes') || []).filter((recipe) => recipe.owner === owner)
      .map((recipe) => ({ ...recipe, ...cacheGet(`recipemeta:${recipe.id}`) })),
  });
}

async function fetchPages(table, columns, key, signal, addPage) {
  let cursor;
  while (!signal.aborted) {
    let query = supabase.from(table).select(columns).order(key).limit(PAGE_SIZE).abortSignal(signal);
    if (cursor) query = query.gt(key, cursor);
    const { data, error } = await query;
    if (signal.aborted) return;
    if (error || !Array.isArray(data)) throw error || new Error('Invalid catalog page');
    if (!data.length) return;
    const next = data.at(-1)?.[key];
    if (!next || (cursor && next <= cursor)) throw new Error('Catalog cursor did not advance');
    addPage(data);
    cursor = next;
  }
}

export async function prefetchCatalog({ restart = false } = {}) {
  if (!session || globalThis.navigator?.onLine === false || (request && !restart)) return;
  request?.abort();
  const started = session;
  const controller = new AbortController();
  const { signal } = controller;
  request = controller;
  // Stage all three reads. Publish newly available rows during the first fill
  // only. After that, replace the last complete copy in one operation.
  const foods = new Map();
  const recipes = new Map();
  const nutrients = new Map();
  const current = () => session === started && request === controller && !signal.aborted;
  const enriched = (recipe) => ({ ...recipe, ...nutrients.get(recipe.id) });
  function progress() {
    if (!current() || snapshot.complete) return;
    const nextFoods = new Map(snapshot.foods.map((row) => [row.id, row]));
    const nextRecipes = new Map(snapshot.recipes.map((row) => [row.id, row]));
    for (const row of foods.values()) nextFoods.set(row.id, row);
    for (const row of recipes.values()) nextRecipes.set(row.id, enriched(row));
    publish({ ...snapshot, foods: [...nextFoods.values()], recipes: [...nextRecipes.values()] });
  }
  publish({ ...snapshot, status: 'loading' });
  try {
    await Promise.all([
      fetchPages('foods', FOOD_COLUMNS, 'id', signal, (rows) => {
        for (const row of rows) if (visibleFood(row, started.owner)) foods.set(row.id, row);
        progress();
      }),
      fetchPages('recipes', 'id,name,owner,portions,cooked_weight_g,source', 'id', signal, (rows) => {
        for (const row of rows) if (row.owner === started.owner) recipes.set(row.id, row);
        progress();
      }),
      fetchPages('recipe_per_100g', `recipe_id,${RECIPE_NUTRIENTS}`, 'recipe_id', signal, (rows) => {
        for (const { recipe_id, ...meta } of rows) nutrients.set(recipe_id, meta);
        progress();
      }),
    ]);
    if (!current()) return;
    const value = { foods: [...foods.values()], recipes: [...recipes.values()].map(enriched), complete: true };
    publish({ ...value, status: persist(value) ? 'idle' : 'storage-error' });
  } catch {
    if (current()) publish({ ...snapshot, status: 'error' });
    controller.abort();
  } finally {
    if (request === controller) request = null;
  }
}

// Confirmed local writes are visible when the caller immediately opens Hoy.
// Cancel any refresh that started before the mutation so it cannot undo the change.
export function catalogChanged(started, type, changes) {
  if (!started || started !== session) return;
  request?.abort();
  request = null;
  if (changes.length) {
    const key = type === 'food' ? 'foods' : 'recipes';
    function applyChanges(list) {
      const rows = new Map(list.map((item) => [item.id, item]));
      for (const { id, row } of changes) {
        rows.delete(id);
        if (row && (type === 'recipe' ? row.owner === session.owner : visibleFood(row, session.owner))) rows.set(id, row);
      }
      return [...rows.values()];
    }
    const cachedFoods = type === 'food' && cacheGet('foods');
    if (cachedFoods) cacheSet('foods', applyChanges(cachedFoods));
    const next = { ...snapshot, [key]: applyChanges(snapshot[key]) };
    if (next.complete && !persist(next)) next.status = 'storage-error';
    publish(next);
  }
  void prefetchCatalog();
}

export const catalogItemKey = ({ type, id }) => `${type}:${id}`;

export function appendCatalogResults(results, more) {
  const seen = new Set(results.map(catalogItemKey));
  return [...results, ...more.filter((item) => {
    const key = catalogItemKey(item);
    if (seen.has(key)) return false;
    seen.add(key);
    return true;
  })];
}

export function normalizeCatalogQuery(value) {
  return value?.normalize('NFD').replace(/\p{M}/gu, '').trim().toLowerCase() || '';
}

export function filterCachedFoods(rows, recentRows, query, owner) {
  if (!owner) return [];
  const needle = normalizeCatalogQuery(query);
  const combined = new Map([...rows, ...recentRows].filter((food) => visibleFood(food, owner)).map((food) => [food.id, food]));
  return [...combined.values()].filter((food) => normalizeCatalogQuery(food.name).includes(needle))
    .sort((a, b) => a.name.localeCompare(b.name));
}

export function searchCatalog(query, catalog, frequency, waterFoodId) {
  const needle = normalizeCatalogQuery(query);
  if (!needle) return [];
  const matches = [];
  for (const [type, rows] of [['food', catalog.foods], ['recipe', catalog.recipes]]) {
    for (const row of rows) {
      if (type === 'food' && row.id === waterFoodId) continue;
      const name = normalizeCatalogQuery(row.name);
      const brand = normalizeCatalogQuery(row.brand);
      const fields = [name, brand, `${name} ${brand}`.trim()];
      if (!fields.some((field) => field.includes(needle))) continue;
      const item = { ...row, type };
      const exact = fields.includes(needle);
      const score = frequency.get(catalogItemKey(item)) || 0;
      matches.push({ item, name, brand, exact, score });
    }
  }
  // Once relevance and frequency tie, names and IDs give a deterministic order.
  return matches.sort((a, b) => Number(b.exact) - Number(a.exact) || b.score - a.score
    || a.name.localeCompare(b.name) || a.brand.localeCompare(b.brand)
    || catalogItemKey(a.item).localeCompare(catalogItemKey(b.item)))
    .map(({ item }) => item);
}

subscribeOffline(change => {
  if (!change || change.type === 'queued' || !session) return;
  const { p_resource: resource } = change.op.mutation;
  if (resource === 'foods' || resource.includes('recipe')) void prefetchCatalog({ restart: true });
});
