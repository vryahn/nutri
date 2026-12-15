import { describe, it, expect, vi } from 'vitest';

// A localStorage stand-in: cache.js persists through it and this is also how the quota
// failure is exercised. Installed before importing the modules under test.
function fakeStorage() {
  const map = new Map();
  return {
    map,
    getItem: (k) => (map.has(k) ? map.get(k) : null),
    setItem: (k, v) => { map.set(k, String(v)); },
    removeItem: (k) => { map.delete(k); },
  };
}

const remote = vi.hoisted(() => ({ fetch: null }));
vi.mock('./supabase.js', () => ({
  supabase: {
    from(table) {
      const params = { table };
      const query = {
        select() { return this; },
        order(key) { params.key = key; return this; },
        limit(limit) { params.limit = limit; return this; },
        abortSignal(signal) { params.signal = signal; return this; },
        gt(_key, cursor) { params.cursor = cursor; return this; },
        then(resolve, reject) { return Promise.resolve().then(() => remote.fetch(params)).then(resolve, reject); },
      };
      return query;
    },
  },
}));

const FOODS = [
  { id: 'f1', name: 'Huévo', owner: 'a', brand: null, kcal: 155, micros: { sodio_mg: 124 } },
  { id: 'f2', name: 'Huevo cocido', owner: null, brand: null, kcal: 89, micros: {} },
  { id: 'f3', name: 'Yogur griego', owner: 'a', brand: 'Fagé', kcal: 59, micros: {} },
];
const RECIPE = { id: 'f1', name: 'Ensalada de huevo', owner: 'a', portions: [{ name: 'Tazón', grams: 150 }] };
const NUTRIENTS = { recipe_id: 'f1', kcal: 125, protein_g: 8, micros: { sodio_mg: 80, potasio_mg: 0 }, micros_complete: { potasio_mg: true } };

function serve(tables, cap = Infinity) {
  remote.fetch = ({ table, key, cursor, limit }) => ({
    data: (tables[table] || []).filter((row) => !cursor || row[key] > cursor).slice(0, Math.min(cap, limit)),
  });
}

async function fresh(storage = fakeStorage()) {
  globalThis.localStorage = storage;
  vi.resetModules();
  const cache = await import('./cache.js');
  cache.setCacheOwner('a');
  const catalog = await import('./catalog.js');
  return { cache, catalog };
}

describe('local catalog search', () => {
  it('filters the Alimentos fallback by the new query and retains only the current account and shared foods', async () => {
    const { catalog } = await fresh();
    const rows = [...FOODS, { ...FOODS[0], id: 'private-b', owner: 'b' },
      { id: 'water', name: 'Huevo agua', owner: 'a', kcal: 0, protein_g: 0, carbs_g: 0, fat_g: 0, micros: { agua_ml: 100 } }];
    expect(catalog.filterCachedFoods(rows, [], ' HUEVO ', 'a').map(({ id }) => id)).toEqual(['f1', 'f2']);
    expect(catalog.filterCachedFoods(rows, [], 'yogur', 'a').map(({ id }) => id)).toEqual(['f3']);
    expect(catalog.filterCachedFoods(rows, [], 'Huevo', 'b').map(({ id }) => id)).toEqual(['private-b', 'f2']);
    expect(catalog.filterCachedFoods(rows, [], 'sin coincidencia', 'a')).toEqual([]);
    expect(catalog.filterCachedFoods(rows, [], '', null)).toEqual([]);
    expect(catalog.filterCachedFoods(rows, [{ ...FOODS[0], name: 'Huevo renombrado' }], 'renombrado', 'a'))
      .toEqual([{ ...FOODS[0], name: 'Huevo renombrado' }]);
  });
  it('ranks accent and case-insensitive exact matches first, then frequency, for both item types', async () => {
    const { catalog } = await fresh();
    const snapshot = { foods: FOODS, recipes: [RECIPE] };
    const freq = new Map([['food:f2', 4], ['recipe:f1', 12]]);
    const keys = (text) => catalog.searchCatalog(text, snapshot, freq).map(catalog.catalogItemKey);
    expect(keys(' HUEVO ')).toEqual(['food:f1', 'recipe:f1', 'food:f2']);
    expect(keys('FAGE')).toEqual(['food:f3']);
    expect(keys('yogur griego fage')).toEqual(['food:f3']);
    expect(keys('  ')).toEqual([]);
  });

  it('preserves visible positions and disambiguates food and recipe IDs when appending', async () => {
    const { catalog } = await fresh();
    const first = { ...FOODS[1], type: 'food' };
    const second = { ...FOODS[0], type: 'food' };
    const recipe = { ...RECIPE, type: 'recipe' };
    expect(catalog.appendCatalogResults([first], [second, first, recipe, second])).toEqual([first, second, recipe]);
    expect(catalog.catalogItemKey(second)).not.toBe(catalog.catalogItemKey(recipe));
  });
});

describe('catalog snapshots', () => {
  it('stops a repeated page without replacing the last complete catalog', async () => {
    const { catalog } = await fresh();
    catalog.setCatalogOwner('a');
    serve({ foods: FOODS });
    await catalog.prefetchCatalog();
    let pages = 0;
    remote.fetch = ({ table }) => ({
      data: table === 'foods' && ++pages <= 3 ? [FOODS[0]] : [],
    });
    await catalog.prefetchCatalog();
    expect(pages).toBe(2);
    expect(catalog.getCatalogSnapshot()).toMatchObject({ status: 'error', complete: true, foods: FOODS });
  });

  it('reads every page even under a lower server cap and restores recipe nutrition and portions after relaunch', async () => {
    serve({ foods: FOODS, recipes: [RECIPE], recipe_per_100g: [NUTRIENTS] }, 1);
    const storage = fakeStorage();
    const { catalog } = await fresh(storage);
    catalog.setCatalogOwner('a');
    await catalog.prefetchCatalog();
    expect(catalog.getCatalogSnapshot().foods).toEqual(FOODS);
    const { catalog: restarted } = await fresh(storage);
    restarted.setCatalogOwner('a');
    const restored = restarted.getCatalogSnapshot();
    expect(restored).toMatchObject({ complete: true, foods: FOODS, recipes: [{
      ...RECIPE, kcal: 125, protein_g: 8,
      micros: { sodio_mg: 80, potasio_mg: 0 }, micros_complete: { potasio_mg: true },
    }] });
    const { entryNutrients } = await import('./domain.js');
    expect(entryNutrients({ grams: 150 }, restored.recipes[0])).toMatchObject({
      kcal: 187.5, protein_g: 12, micros: { sodio_mg: 120, potasio_mg: 0 }, micros_complete: { potasio_mg: true },
    });
  });

  it('makes the first page usable while a later page is pending and never commits a partial snapshot', async () => {
    const storage = fakeStorage();
    const { catalog } = await fresh(storage);
    let fail;
    const laterPage = new Promise((resolve) => { fail = resolve; });
    remote.fetch = ({ table, cursor }) => {
      if (table !== 'foods') return { data: [] };
      return cursor ? laterPage : { data: [FOODS[0]] };
    };
    catalog.setCatalogOwner('a');
    const loading = catalog.prefetchCatalog();
    await vi.waitFor(() => expect(catalog.getCatalogSnapshot()).toMatchObject({
      foods: [FOODS[0]], complete: false, status: 'loading',
    }));
    expect(storage.getItem('nutri.search-catalog')).toBeNull();
    fail({ error: new TypeError('offline') });
    await loading;
    expect(catalog.getCatalogSnapshot()).toMatchObject({ foods: [FOODS[0]], complete: false, status: 'error' });
    expect(storage.getItem('nutri.search-catalog')).toBeNull();
  });

  it('preserves the last complete snapshot after a failed remote page or storage write', async () => {
    const storage = fakeStorage();
    const { catalog } = await fresh(storage);
    serve({ foods: FOODS, recipes: [RECIPE], recipe_per_100g: [NUTRIENTS] });
    catalog.setCatalogOwner('a');
    await catalog.prefetchCatalog();
    const saved = storage.getItem('nutri.search-catalog');
    remote.fetch = ({ table, cursor }) => table === 'foods' && cursor ? { error: new Error('offline') }
      : { data: table === 'foods' ? [{ ...FOODS[0], name: 'Changed' }] : [] };
    await catalog.prefetchCatalog();
    expect(catalog.getCatalogSnapshot()).toMatchObject({ foods: FOODS, complete: true, status: 'error' });
    expect(storage.getItem('nutri.search-catalog')).toBe(saved);
    serve({ foods: [{ ...FOODS[0], name: 'Changed' }] });
    storage.setItem = () => { throw new Error('QuotaExceededError'); };
    await catalog.prefetchCatalog();
    expect(catalog.getCatalogSnapshot()).toMatchObject({ foods: [{ name: 'Changed' }], complete: true, status: 'storage-error' });
    expect(storage.getItem('nutri.search-catalog')).toBe(saved);
  });

  it('filters legacy rows by owner and disregards old-session network responses', async () => {
    const { catalog, cache } = await fresh();
    let finish;
    const pending = new Promise((resolve) => { finish = resolve; });
    remote.fetch = ({ table }) => table === 'foods' ? pending : { data: [] };
    cache.cacheSet('foods', FOODS);
    cache.cacheSet('recipes', [RECIPE]);
    catalog.setCatalogOwner('a');
    const loading = catalog.prefetchCatalog();
    catalog.setCatalogOwner('b');
    expect(catalog.getCatalogSnapshot()).toMatchObject({ foods: [FOODS[1]], recipes: [], complete: false });
    finish({ data: [FOODS[0]] });
    await loading;
    expect(catalog.getCatalogSnapshot()).toMatchObject({ foods: [FOODS[1]], recipes: [] });
  });

  it('reflects saved and deleted rows synchronously and cancels a prior refresh', async () => {
    const { cache, catalog } = await fresh();
    serve({ foods: FOODS });
    catalog.setCatalogOwner('a');
    await catalog.prefetchCatalog();
    cache.cacheSet('foods', FOODS);
    let finish;
    remote.fetch = ({ table }) => table === 'foods' ? new Promise((resolve) => { finish ||= resolve; }) : { data: [] };
    const refreshing = catalog.prefetchCatalog();
    await vi.waitFor(() => expect(finish).toBeDefined());
    const created = { ...FOODS[0], id: 'f9', name: 'Nuevo' };
    const started = catalog.getCatalogSession();
    catalog.catalogChanged(started, 'food', [{ id: created.id, row: created }, { id: FOODS[0].id }]);
    expect(catalog.getCatalogSnapshot().foods).toEqual([FOODS[1], FOODS[2], created]);
    expect(cache.cacheGet('foods')).toEqual([FOODS[1], FOODS[2], created]);
    finish({ data: FOODS });
    await refreshing;
    expect(catalog.getCatalogSnapshot().foods).toEqual([FOODS[1], FOODS[2], created]);
    catalog.setCatalogOwner(null);
    expect(catalog.getCatalogSnapshot()).toMatchObject({ foods: [], recipes: [] });
  });
});

describe('cache persistence', () => {
  it('keeps an old request and an offline cold start out of a different account', async () => {
    const { cache } = await fresh();
    const first = cache.getSessionCache();
    first.cacheSet('labels', [{ name: 'A only' }], { immediate: true });
    vi.resetModules();
    const next = await import('./cache.js');
    next.setCacheOwner('b');
    expect(next.cacheGet('labels')).toBeUndefined();
    cache.setCacheOwner('b');
    first.cacheSet('labels', [{ name: 'late A' }], { immediate: true });
    expect(cache.cacheGet('labels')).toBeUndefined();
    cache.cacheSet('labels', [{ name: 'B only' }], { immediate: true });
    vi.resetModules();
    const reloaded = await import('./cache.js');
    reloaded.setCacheOwner('b');
    expect(reloaded.cacheGet('labels')).toEqual([{ name: 'B only' }]);
  });

  it('survives a reload for the keys a cold offline start needs', async () => {
    const { cache } = await fresh();
    cache.cacheSet('foods', FOODS);
    cache.cacheSet('labels', [{ id: 'l1' }]);
    await new Promise((r) => setTimeout(r, 5)); // the write is batched to the next tick
    vi.resetModules();
    const reloaded = await import('./cache.js');
    reloaded.setCacheOwner('a');
    expect(reloaded.cacheGet('foods')).toHaveLength(3);
    expect(reloaded.cacheGet('labels')).toEqual([{ id: 'l1' }]);
  });

  it('does not persist open-ended keys that would grow until the quota breaks', async () => {
    const { cache } = await fresh();
    cache.cacheSet('dash:2026-01-01:2026-12-31', { big: true });
    cache.cacheSet('entries:2020-01-01', [{ id: 'old' }]);
    cache.cacheSet('foods', FOODS); // forces the write
    await new Promise((r) => setTimeout(r, 5));
    vi.resetModules();
    const reloaded = await import('./cache.js');
    reloaded.setCacheOwner('a');
    expect(reloaded.cacheGet('dash:2026-01-01:2026-12-31')).toBeUndefined();
    expect(reloaded.cacheGet('entries:2020-01-01')).toBeUndefined();
    expect(reloaded.cacheGet('foods')).toHaveLength(3);
  });

  it('signing out wipes what was persisted', async () => {
    const { cache } = await fresh();
    cache.cacheSet('foods', FOODS);
    await new Promise((r) => setTimeout(r, 5));
    cache.cacheClear();
    vi.resetModules();
    const reloaded = await import('./cache.js');
    reloaded.setCacheOwner('a');
    expect(reloaded.cacheGet('foods')).toBeUndefined();
  });

  it('a full or blocked storage never breaks the cache: it keeps working in memory', async () => {
    globalThis.localStorage = fakeStorage();
    globalThis.localStorage.setItem = () => { throw new Error('QuotaExceededError'); };
    vi.resetModules();
    const cache = await import('./cache.js');
    cache.cacheSet('foods', FOODS);
    await new Promise((r) => setTimeout(r, 5));
    expect(cache.cacheGet('foods')).toHaveLength(3);
  });
});
