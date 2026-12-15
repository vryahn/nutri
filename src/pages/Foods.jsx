import { Children, cloneElement, useEffect, useId, useRef, useState } from 'react';
import { useLocation, useNavigate } from 'react-router-dom';
import {
  ChevronLeft, Search, Star, AlertTriangle, Trash2, Upload,
} from 'lucide-react';
import { directQuery, subscribeOffline, withOfflineBaseline } from '../lib/offline.js';
import { supabase } from '../lib/supabase.js';
import { getSessionCache } from '../lib/cache.js';
import { FOOD_COLUMNS, catalogChanged, filterCachedFoods, getCatalogSession, getCatalogSnapshot } from '../lib/catalog.js';
import { useToast } from '../lib/useToast.js';
import { useSectionAdd } from '../lib/sectionMenu.js';
import {
  MICROS, MICROS_DEFAULT, microGroups, round, kcalFromMacros, kcalSuspicious, macrosImplausible,
  componentsInconsistent, isWaterSentinel, eanChecksumValid, mergeFoodResults, normalizeTo100, nutritionNumber,
} from '../lib/domain.js';
import { fetchOFF, searchFDC, fetchFDC, fillFoodSource, photoMatchesOFF } from '../lib/sources.js';
import { AI_AVAILABLE, DENSITY_PRESETS, estimateFood, embedText } from '../lib/ai.js';
import { t, useLang, useUnits, gToOz, mlToFlOz } from '../lib/i18n.js';
import SwipeToDelete from '../components/SwipeToDelete.jsx';
import UndoToast from '../components/UndoToast.jsx';
import SortTh from '../components/SortTh.jsx';
import AiDataCard from '../components/AiDataCard.jsx';
import ImportSheet from '../components/ImportSheet.jsx';
import PortionsEditor from '../components/PortionsEditor.jsx';

// ponytail: matchMedia instead of a custom resize observer; same pattern as Today.jsx.
function useIsLgUp() {
  const [isLg, setIsLg] = useState(() => window.matchMedia('(min-width: 1024px)').matches);
  useEffect(() => {
    const mq = window.matchMedia('(min-width: 1024px)');
    const handler = () => setIsLg(mq.matches);
    mq.addEventListener('change', handler);
    return () => mq.removeEventListener('change', handler);
  }, []);
  return isLg;
}

function hasWarning(f) {
  return kcalSuspicious(f) || macrosImplausible(f) || componentsInconsistent(f);
}

// The ⚠ warning is only rendered if the user has NOT reviewed it: `reviewed_at` does not
// disable the computation (it remains in the form), it merely stops flagging it in the list.
// Saving the food clears it (see handleSave), so any edit of the values re-exposes the warning.
// Base-catalog foods (owner null) NEVER warn: the user cannot edit them in place
// (marking them "reviewed" would only create a copy and leave the base food still
// warning), and they trigger false positives (e.g. cocoa at 228 kcal, correct, but Atwater
// overestimates due to the fiber). The user's own copy does participate in the review flow.
function pendingWarning(f) {
  return f.owner != null && hasWarning(f) && !f.reviewed_at;
}

const SOURCE_LABELS = { manual: 'Manual', etiqueta: 'Etiqueta', gemini: 'IA', off: 'OFF', usda: 'USDA', cronometer: 'Cronometer', ia_personal: 'IA personal' };
function sourceLabel(s) {
  return t(SOURCE_LABELS[s] || s);
}

const EMPTY_FOOD = {
  name: '', brand: '', kcal: '', protein_g: '', carbs_g: '', fat_g: '',
  micros: {}, portions: [], density_g_ml: '', source: 'manual',
};

export default function Foods() {
  const { cacheGet, cacheSet } = getSessionCache();
  useLang();
  // SWR: paints the session cache instantly while the background load() refreshes it.
  const [foods, setFoods] = useState(() => cacheGet('foods') || getCatalogSnapshot().foods);
  const [loading, setLoading] = useState(() => !cacheGet('foods') && !getCatalogSnapshot().complete);
  const [query, setQuery] = useState('');
  const [importing, setImporting] = useState(false);
  const location = useLocation();
  const navigate = useNavigate();
  // creation initiated from Today: /foods with state.newFood opens the form pre-filled
  const [editing, setEditing] = useState(() =>
    location.state?.newFood ? { ...EMPTY_FOOD, ...location.state.newFood } : null
  ); // null = list view, object = form view
  // where to jump back to after "Guardar y registrar" (date/label active in Today when we
  // arrived from there); captured before the history state is cleared below.
  const fromToday = useRef(location.state?.from || null);
  const [toast, showToast] = useToast();
  const [favs, setFavs] = useState([]); // prefs.data.fav_micros: micros promoted out of "Más micros"
  const [undoData, setUndoData] = useState(null); // { food, timer } after a deletion, for "Undo"
  const isLg = useIsLgUp();
  const [sortKey, setSortKey] = useState(null);
  const [sortDir, setSortDir] = useState('asc');
  const [filterSource, setFilterSource] = useState('');
  const [warnOnly, setWarnOnly] = useState(false);
  const searchRef = useRef(null);
  const searchTerm = useRef('');
  const loadRequest = useRef(null);
  const searchEmbedding = useRef(null);
  const showingCachedSearch = useRef(false);
  const deleting = useRef(new Set());
  const mounted = useRef(false);
  useSectionAdd('/foods', () => setEditing(EMPTY_FOOD), !editing && !importing);

  async function toggleFav(key) {
    const next = favs.includes(key) ? favs.filter((k) => k !== key) : [...favs, key];
    setFavs(next);
    // atomic merge: only fav_micros is written, water_glass_ml and other prefs are kept
    const { error } = await supabase.rpc('merge_prefs', { patch: { fav_micros: next } });
    if (error) showToast(t('Error al guardar.'));
  }

  function changeQuery(value) {
    searchTerm.current = value.trim();
    loadRequest.current?.abort();
    setQuery(value);
  }

  async function load(silent = false) {
    const started = getCatalogSession();
    if (!mounted.current || !started) return;
    // Only the base list (no search) is cached: it is the view shown when landing
    // on the tab. The skeleton only appears when there is nothing to paint.
    const term = searchTerm.current;
    const isBase = !term;
    loadRequest.current?.abort();
    const request = new AbortController();
    loadRequest.current = request;
    const showCachedFoods = () => {
      const snapshot = getCatalogSnapshot();
      const recentRows = cacheGet('foods') ?? [];
      const rows = filterCachedFoods(snapshot.foods, recentRows, term, started.owner);
      showingCachedSearch.current = true;
      setFoods(rows.filter((food) => !deleting.current.has(food.id)));
      return snapshot.complete || snapshot.foods.length > 0 || recentRows.length > 0;
    };
    try {
      if (navigator.onLine === false) {
        if (!showCachedFoods() && !silent) showToast(t('No se pudieron cargar los alimentos — revisa tu conexión.'));
        return;
      }
      if (!silent && !(isBase && cacheGet('foods'))) setLoading(true);
      let req = supabase.from('foods').select(FOOD_COLUMNS).order('name');
      if (!isBase) req = req.ilike('name', `%${term}%`);
      const { data, error } = await req.abortSignal(request.signal);
      if (request.signal.aborted || started !== getCatalogSession()) return;
      if (error) throw error;
      let hits = data;
      // Reuse the query's embedding so automatic refreshes can recheck matches without calling AI.
      if (AI_AVAILABLE && term.length >= 3 && data.length < 8) {
        try {
          let vector = searchEmbedding.current?.term === term ? searchEmbedding.current.vector : null;
          if (!silent && !vector) {
            vector = await embedText(term);
            if (request.signal.aborted) return;
            if (vector) searchEmbedding.current = { term, vector };
          }
          if (vector) {
            const { data: semantic } = await supabase.rpc('match_foods', { q: JSON.stringify(vector), n: 8 })
              .abortSignal(request.signal);
            hits = mergeFoodResults(data, semantic, 8);
          }
        } catch {
          // The exact matches remain usable if semantic search fails.
        }
      }
      if (request.signal.aborted || started !== getCatalogSession()) return;
      showingCachedSearch.current = false;
      const list = hits.filter((f) => !isWaterSentinel(f) && !deleting.current.has(f.id));
      setFoods(isBase ? cacheSet('foods', list) : list);
    } catch {
      if (request.signal.aborted || started !== getCatalogSession()) return;
      showCachedFoods();
      if (!silent && navigator.onLine !== false) showToast(t('No se pudieron cargar los alimentos — revisa tu conexión.'));
    } finally {
      if (loadRequest.current === request) loadRequest.current = null;
      if (!request.signal.aborted && started === getCatalogSession()) setLoading(false);
    }
  }

  useEffect(() => subscribeOffline(change => {
    if (change && change.type !== 'queued' && change.op.mutation.p_resource === 'foods') load(true);
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }), [query]);

  useEffect(() => {
    mounted.current = true;
    // The listener and timer stay installed while Alimentos is mounted. `load` reads the latest term.
    function refresh() {
      if (document.visibilityState === 'visible' && navigator.onLine && !loadRequest.current) load(!showingCachedSearch.current);
    }
    const disconnect = () => { if (document.visibilityState === 'visible') load(true); };
    document.addEventListener('visibilitychange', refresh);
    window.addEventListener('focus', refresh);
    window.addEventListener('online', refresh);
    window.addEventListener('offline', disconnect);
    const interval = setInterval(() => { if (document.hasFocus()) refresh(); }, 30_000);
    return () => {
      mounted.current = false;
      clearInterval(interval);
      document.removeEventListener('visibilitychange', refresh);
      window.removeEventListener('focus', refresh);
      window.removeEventListener('online', refresh);
      window.removeEventListener('offline', disconnect);
      loadRequest.current?.abort();
      loadRequest.current = null;
    };
  // `load` uses stable refs and state setters, so the refresh cadence follows the mounted view.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  useEffect(() => {
    const debounce = setTimeout(load, 250);
    return () => clearTimeout(debounce);
  // `load` reads the current query from searchTerm.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [query]);

  // ponytail: clears the history state so that a refresh does not reopen the form
  useEffect(() => {
    if (location.state?.newFood) window.history.replaceState({}, '');
  // Mount-only: consumes once the navigation state that opened the form.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // lg+ shortcuts: "/" focuses the search box (if focus is not on an input), Esc closes the panel.
  useEffect(() => {
    function onKeyDown(e) {
      if (e.key === 'Escape') {
        if (editing) setEditing(null);
        return;
      }
      const tag = document.activeElement?.tagName;
      if (tag === 'INPUT' || tag === 'SELECT' || tag === 'TEXTAREA') return;
      if (e.key === '/') {
        e.preventDefault();
        searchRef.current?.focus();
      }
    }
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [editing]);

  useEffect(() => {
    supabase.auth.getSession().then(async ({ data: { session } }) => {
      if (!session || !mounted.current) return;
      const { data } = await supabase.from('prefs').select('data').maybeSingle();
      if (mounted.current && data?.data?.fav_micros) setFavs(data.data.fav_micros);
    });
  }, []);

  async function handleSave(food, alsoLog) {
    const started = getCatalogSession();
    const payload = {
      name: food.name,
      brand: food.brand || null,
      kcal: nutritionNumber(food.kcal),
      protein_g: nutritionNumber(food.protein_g),
      carbs_g: nutritionNumber(food.carbs_g),
      fat_g: nutritionNumber(food.fat_g),
      micros: food.micros,
      portions: (food.portions || [])
        .filter((p) => p.name.trim() && Number(p.grams) > 0)
        .map((p) => ({ name: p.name.trim(), grams: Number(p.grams) })),
      density_g_ml: nutritionNumber(food.density_g_ml) || null,
      source: food.source,
      // Only the form's "Marcar revisado" button sends a timestamp; any other
      // save leaves it null and the ⚠ warning reappears.
      reviewed_at: food.reviewed_at || null,
    };
    const { data: saved, error } = food.id
      ? await withOfflineBaseline(supabase.from('foods').update(payload).eq('id', food.id).select(FOOD_COLUMNS).single(),
        (editing?.id === food.id ? editing : null) ?? foods.find(row => row.id === food.id) ?? getCatalogSnapshot().foods.find(row => row.id === food.id) ?? { id: food.id, owner: started?.owner })
      : await supabase.from('foods').insert(payload).select(FOOD_COLUMNS).single();

    if (started !== getCatalogSession()) return;
    if (error) {
      showToast(t('Error al guardar.'));
      return;
    }
    catalogChanged(started, 'food', [{ id: saved.id, row: saved }]);
    showToast(t('Guardado.'));
    if (alsoLog) {
      navigate('/', { state: { logFood: { id: saved.id, name: saved.name }, ...(fromToday.current || {}) } });
    } else {
      setEditing(null);
      load();
    }
    // Embedding for semantic search: fire-and-forget, never blocks the save (nor the navigate above).
    embedText(saved.name.trim() + (saved.brand?.trim() ? ' ' + saved.brand.trim() : '')).then(async (vector) => {
      if (!vector || started !== getCatalogSession()) return;
      const update = supabase.from('foods').update({ embedding: JSON.stringify(vector) })
        .eq('id', saved.id).eq('name', saved.name);
      await directQuery(saved.brand == null ? update.is('brand', null) : update.eq('brand', saved.brand));
    });
  }

  // Deletion without confirmation (swipe in the list and the form's "Borrar" button):
  // optimistic + 5 s "Undo" toast that re-inserts the food. Consistent with Today.
  async function handleDelete(id) {
    const started = getCatalogSession();
    if (deleting.current.has(id)) return;
    deleting.current.add(id);
    const baseline = foods.find(row => row.id === id) ?? getCatalogSnapshot().foods.find(row => row.id === id);
    if (!baseline || baseline.owner !== started?.owner) {
      deleting.current.delete(id);
      showToast(t('Solo puedes borrar tus propios alimentos.'));
      return;
    }
    setEditing(null);
    setFoods((fs) => fs.filter((f) => f.id !== id));
    const { data, error } = await withOfflineBaseline(supabase.from('foods').delete().eq('id', id).select(), baseline);
    if (started !== getCatalogSession()) return;
    deleting.current.delete(id);
    load(!!data?.length);
    if (error) {
      showToast(t('Tiene registros asociados, no se puede borrar.'));
      return;
    }
    if (!data || data.length === 0) {
      showToast(t('Solo puedes borrar tus propios alimentos.'));
      return;
    }
    catalogChanged(started, 'food', [{ id }]);
    setUndoData((prev) => {
      if (prev?.timer) clearTimeout(prev.timer);
      const timer = setTimeout(() => setUndoData(null), 5000);
      return { food: data[0], timer };
    });
  }

  async function handleUndo() {
    if (!undoData) return;
    const started = getCatalogSession();
    clearTimeout(undoData.timer);
    setUndoData(null);
    const { data, error } = await supabase.from('foods').insert(undoData.food).select(FOOD_COLUMNS).single();
    if (started !== getCatalogSession()) return;
    if (error) return showToast(t('No se pudo guardar el alimento. Intenta de nuevo.'));
    catalogChanged(started, 'food', [{ id: data.id, row: data }]);
    load();
  }

  // <lg: full-page replacement, unchanged from the existing behavior.
  if (editing && !isLg) {
    return (
      <div className="px-4 py-4">
        <FoodForm
          key={editing.id ?? 'new'}
          food={editing}
          favs={favs}
          onToggleFav={toggleFav}
          onCancel={() => setEditing(null)}
          onSave={handleSave}
          onDelete={editing.id && editing.owner ? () => handleDelete(editing.id) : null}
        />
      </div>
    );
  }

  function toggleSort(key) {
    setSortDir((d) => (sortKey === key ? (d === 'asc' ? 'desc' : 'asc') : 'asc'));
    setSortKey(key);
  }

  // Only sources with at least one food: do not offer filters that would yield an empty list.
  const sourceOptions = [...new Set(foods.map((f) => f.source).filter(Boolean))].sort();

  let visibleFoods = foods;
  if (filterSource) visibleFoods = visibleFoods.filter((f) => f.source === filterSource);
  if (warnOnly) visibleFoods = visibleFoods.filter(pendingWarning);
  if (sortKey) {
    visibleFoods = [...visibleFoods].sort((a, b) => {
      let av = a[sortKey];
      let bv = b[sortKey];
      if (typeof av === 'string') av = av.toLowerCase();
      if (typeof bv === 'string') bv = bv.toLowerCase();
      if (av == null) av = '';
      if (bv == null) bv = '';
      if (av < bv) return sortDir === 'asc' ? -1 : 1;
      if (av > bv) return sortDir === 'asc' ? 1 : -1;
      return 0;
    });
  } else if (query.trim()) {
    // base catalog (usda) last, only with an active search and no explicit sort
    visibleFoods = [...visibleFoods].sort((a, b) => (a.source === 'usda') - (b.source === 'usda'));
  }

  return (
    <div className="px-4 py-4 flex flex-col gap-4 lg:grid lg:grid-cols-[minmax(0,1fr)_minmax(0,1fr)] lg:gap-6 lg:items-start">
      {importing && (
        <ImportSheet
          kind="foods"
          onClose={() => setImporting(false)}
          onDone={(n) => { setImporting(false); showToast(t('%n alimentos importados.').replace('%n', n)); load(); }}
        />
      )}
      <div className="flex flex-col gap-4 lg:col-start-1">
        <h1 className="font-display text-xl">{t('Alimentos')}</h1>

        {/* Search box on its own row; on lg+ the master column (5/12) lacks the width
            for search + import + 2 filters on a single line (they were getting clipped). */}
        <div className="flex flex-col gap-2">
          <div className="relative">
            <Search size={18} className="absolute left-3 top-1/2 -translate-y-1/2 text-text-3" />
            <input
              ref={searchRef}
              value={query}
              onChange={(e) => changeQuery(e.target.value)}
              placeholder={t('Buscar…')}
              className="w-full min-h-[44px] rounded-xl bg-surface-2 border border-border pl-10 pr-3 text-text focus:outline-none focus:ring-2 focus:ring-accent"
            />
          </div>
          <div className="flex gap-2">
            <button
              type="button"
              onClick={() => setImporting(true)}
              className="min-h-[44px] px-3 rounded-xl border border-border bg-surface-2 text-text-2 press whitespace-nowrap inline-flex items-center justify-center gap-1.5 flex-1 lg:flex-none"
            >
              <Upload size={16} /> {t('Importar')}
            </button>
            <div className="flex gap-2 flex-1">
              <select
                value={filterSource}
                onChange={(e) => setFilterSource(e.target.value)}
                className="min-h-[44px] flex-1 min-w-0 rounded-xl bg-surface-2 border border-border px-3 text-text focus:outline-none focus:ring-2 focus:ring-accent"
              >
                <option value="">{t('Todos')}</option>
                {sourceOptions.map((s) => (
                  <option key={s} value={s}>{sourceLabel(s)}</option>
                ))}
              </select>
              <button
                type="button"
                onClick={() => setWarnOnly((w) => !w)}
                aria-pressed={warnOnly}
                aria-label={t('Solo alimentos con avisos')}
                title={t('Solo alimentos con avisos')}
                className={`min-h-[44px] w-[44px] shrink-0 rounded-xl border press inline-flex items-center justify-center ${
                  warnOnly ? 'bg-warn/20 border-warn text-warn' : 'border-border text-text-3'
                }`}
              >
                <AlertTriangle size={18} />
              </button>
            </div>
          </div>
        </div>

        {loading && (
          <div className="flex flex-col gap-2">
            {[0, 1, 2].map((i) => (
              <div key={i} className="h-16 rounded-2xl bg-surface animate-pulse" />
            ))}
          </div>
        )}

        {!loading && foods.length === 0 && (
          <div className="flex flex-col items-center gap-3 py-12 text-center">
            {query.trim() && (cacheGet('foods')?.length > 0 || getCatalogSnapshot().foods.length > 0) ? (
              <p className="text-text-2">{t('Sin coincidencias con tu búsqueda')}</p>
            ) : (
              <>
                <p className="text-text-2">{t('Sin alimentos aún')}</p>
                <button
                  onClick={() => setEditing(EMPTY_FOOD)}
                  className="min-h-[44px] px-4 rounded-xl bg-accent-deep text-on-accent font-medium press"
                >
                  {t('Crear el primero')}
                </button>
              </>
            )}
          </div>
        )}

        {/* <lg: cards + swipe. Same filtered/sorted list as the lg+ table (visibleFoods). */}
        {!loading && foods.length > 0 && (
          <div className="flex flex-col gap-4 lg:hidden">
            {visibleFoods.map((f) => (
              <SwipeToDelete
                key={f.id}
                onTap={() => setEditing(f)}
                onDelete={f.owner ? () => handleDelete(f.id) : undefined}
                className="rounded-2xl bg-surface border border-border p-4"
              >
                <div className="flex justify-between items-baseline gap-2">
                  <span className="font-medium">
                    {f.name}
                    {pendingWarning(f) && (
                      <AlertTriangle
                        size={14}
                        className="inline ml-1.5 -mt-0.5 text-warn"
                        aria-label={t('Valores nutricionales requieren revisión')}
                      />
                    )}
                  </span>
                  <span className="font-mono tabular-nums text-text-2 text-sm shrink-0">{f.kcal} kcal</span>
                </div>
                {f.brand && <span className="text-sm text-text-3">{f.brand}</span>}
              </SwipeToDelete>
            ))}
            {visibleFoods.length === 0 && (
              <p className="px-3 py-6 text-center text-text-2">{t('Sin resultados con estos filtros.')}</p>
            )}
          </div>
        )}

        {/* lg+: sortable table with hover actions. */}
        {!loading && foods.length > 0 && (
          <div className="hidden lg:block rounded-2xl border border-border overflow-x-auto">
            <table className="w-full text-sm">
              <thead>
                <tr className="bg-surface-2 text-text-2 text-left">
                  <SortTh label={t('Nombre')} sortKey="name" active={sortKey} dir={sortDir} onSort={toggleSort} />
                  <SortTh label={t('Kcal')} sortKey="kcal" active={sortKey} dir={sortDir} onSort={toggleSort} align="right" />
                  <SortTh label={t('P')} sortKey="protein_g" active={sortKey} dir={sortDir} onSort={toggleSort} align="right" />
                  <SortTh label={t('C')} sortKey="carbs_g" active={sortKey} dir={sortDir} onSort={toggleSort} align="right" />
                  <SortTh label={t('G')} sortKey="fat_g" active={sortKey} dir={sortDir} onSort={toggleSort} align="right" />
                  {/* Source is kept out of the table: even with the master column at 50% there is
                      no width for 7 columns. The source is visible in the panel's detail card. */}
                  <th className="px-3 py-2 text-center w-16">⚠</th>
                </tr>
              </thead>
              <tbody>
                {visibleFoods.map((f) => (
                  <tr
                    key={f.id}
                    onClick={() => setEditing(f)}
                    className={`group relative border-t border-border cursor-pointer hover:bg-surface-2 ${
                      editing?.id === f.id ? 'bg-surface-2 ring-1 ring-inset ring-accent' : ''
                    }`}
                  >
                    {/* max-w-0 + w-full: the column absorbs the leftover width. line-clamp-2:
                        1 line when there is width, at most 2 as it narrows (full name in
                        the panel's detail card and in title) — never 6 lines. */}
                    <td className="px-3 py-2 max-w-0 w-full">
                      <div className="font-medium line-clamp-2" title={f.name}>{f.name}</div>
                      {f.brand && <div className="text-xs text-text-3 truncate" title={f.brand}>{f.brand}</div>}
                    </td>
                    <td className="px-3 py-2 text-right font-mono tabular-nums">{f.kcal}</td>
                    <td className="px-3 py-2 text-right font-mono tabular-nums">{f.protein_g}</td>
                    <td className="px-3 py-2 text-right font-mono tabular-nums">{f.carbs_g}</td>
                    <td className="px-3 py-2 text-right font-mono tabular-nums">{f.fat_g}</td>
                    <td className="px-3 py-2">
                      <div className="flex items-center justify-center gap-1">
                        <span className="w-4 flex justify-center">
                          {pendingWarning(f) && (
                            <AlertTriangle size={14} className="text-warn" aria-label={t('Valores nutricionales requieren revisión')} />
                          )}
                        </span>
                        {f.owner && (
                          <button
                            onClick={(e) => {
                              e.stopPropagation();
                              handleDelete(f.id);
                            }}
                            className="p-1.5 text-text-2 hover:text-danger opacity-0 group-hover:opacity-100 group-focus-within:opacity-100"
                            aria-label={`${t('Borrar')} ${f.name}`}
                          >
                            <Trash2 size={16} />
                          </button>
                        )}
                      </div>
                    </td>
                  </tr>
                ))}
                {visibleFoods.length === 0 && (
                  <tr>
                    <td colSpan={6} className="px-3 py-6 text-center text-text-2">{t('Sin resultados con estos filtros.')}</td>
                  </tr>
                )}
              </tbody>
            </table>
          </div>
        )}
      </div>

      {/* Right panel (lg+): detail card/editor, master-detail. */}
      <div className="hidden lg:block lg:col-start-2 lg:sticky lg:top-6 lg:max-h-[calc(100vh-3rem)] lg:overflow-y-auto">
        {editing ? (
          <div className="rounded-2xl bg-surface border border-border p-6">
            <FoodForm
              key={editing.id ?? 'new'}
              food={editing}
              favs={favs}
              onToggleFav={toggleFav}
              onCancel={() => setEditing(null)}
              onSave={handleSave}
              onDelete={editing.id && editing.owner ? () => handleDelete(editing.id) : null}
            />
          </div>
        ) : (
          <div className="rounded-2xl bg-surface border border-border p-10 flex flex-col items-center gap-3 text-center">
            <p className="text-text-2">{t('Selecciona un alimento o crea uno nuevo')}</p>
            <button
              onClick={() => setEditing(EMPTY_FOOD)}
              className="min-h-[44px] px-4 rounded-xl bg-accent-deep text-on-accent font-medium press"
            >
              ＋ {t('Nuevo alimento')}
            </button>
          </div>
        )}
      </div>

      {undoData && <UndoToast message={t('Alimento borrado')} onUndo={handleUndo} />}

      {!undoData && toast && (
        <div
          role="status"
          aria-live="polite"
          className="fixed bottom-24 left-4 right-4 mx-auto max-w-sm rounded-xl bg-surface-3 border border-border px-4 py-3 text-center text-sm lg:left-auto lg:right-6 lg:bottom-6"
        >
          {toast}
        </div>
      )}
    </div>
  );
}

// Required fields are ALWAYS filled with the best available estimate (null only when a
// well-founded figure is impossible). The remaining micros: only with reliable data, otherwise null.
const REQUIRED_MICROS = ['sodio_mg', 'potasio_mg', 'magnesio_mg'];
const REQUIRED_KEYS = ['kcal', 'protein_g', 'carbs_g', 'fat_g', ...REQUIRED_MICROS];
const MACRO_LABELS = { kcal: 'Kcal', protein_g: 'Proteína', carbs_g: 'Carbs', fat_g: 'Grasa' };

function labelFor(key) {
  return t(MACRO_LABELS[key] || MICROS.find((m) => m.key === key)?.label || key);
}

const NUMERIC_KEYS = ['kcal', 'protein_g', 'carbs_g', 'fat_g'];

// Fields where a and b (both with numeric data) differ by >25% relative to the larger one.
// Ignore trace-only differences (e.g. 0.2 vs 0.3). A declared zero can conflict. Ephemeral,
// solely for the label-vs-OFF UI warning — none of this is persisted.
const DISCREPANCY_MIN = 5;

function findDiscrepancies(a, b) {
  if (!a || !b) return [];
  const keys = [...NUMERIC_KEYS, ...MICROS.map((m) => m.key)];
  const out = [];
  for (const k of keys) {
    const av = NUMERIC_KEYS.includes(k) ? a[k] : a.micros?.[k];
    const bv = NUMERIC_KEYS.includes(k) ? b[k] : b.micros?.[k];
    const an = nutritionNumber(av);
    const bn = nutritionNumber(bv);
    if (an == null || bn == null) continue;
    const max = Math.max(an, bn);
    if (max <= DISCREPANCY_MIN) continue;
    if (Math.abs(an - bn) / max > 0.25) out.push(labelFor(k));
  }
  return out;
}

function missingRequired(obj) {
  return REQUIRED_KEYS.filter((k) => {
    const v = NUMERIC_KEYS.includes(k) ? obj[k] : obj.micros?.[k];
    return nutritionNumber(v) == null;
  }).map(labelFor);
}

// Keep measured zeroes: an absent micro is unknown, not a measured zero.
function stripZeros(obj) {
  const zeros = new Set();
  const cleaned = { ...obj, micros: {} };
  for (const k of NUMERIC_KEYS) {
    cleaned[k] = nutritionNumber(obj[k]) ?? '';
    if (cleaned[k] === 0) zeros.add(k);
  }
  for (const { key } of MICROS) {
    const value = nutritionNumber(obj.micros?.[key]);
    if (value == null) continue;
    cleaned.micros[key] = value;
    if (value === 0) zeros.add(key);
  }
  return { cleaned, zeros };
}

function extractEan(text) {
  const digits = text.replace(/[\s-]/g, '');
  return /^\d{8,14}$/.test(digits) ? digits : null;
}

function resultBadgeText(r) {
  if (!r) return '';
  if (r.source === 'etiqueta') return `📋 ${t('Etiqueta transcrita')}`;
  if (r.source === 'off') return `✔ Open Food Facts: ${r.name || ''}`;
  if (r.source === 'usda') return `USDA: ${r.name || ''}`;
  return `≈ ${t('Estimación IA')} (${t('confianza')} ${t(r.confidence) || '—'})`;
}

function FoodForm({ food, favs, onToggleFav, onCancel, onSave, onDelete }) {
  useLang();
  // density from the DB (numeric) may arrive as a string: it is normalized so the select matches.
  // Stored zeroes remain visible and distinct from unknown micros.
  const { cleaned: initialForm, zeros: initialZeros } = stripZeros({
    ...EMPTY_FOOD,
    ...food,
    density_g_ml: food.density_g_ml > 0 ? Number(food.density_g_ml) : '',
    portions: food.portions || [],
  });
  const [form, setForm] = useState(initialForm);
  const [basis, setBasis] = useState('100'); // amount (in basisUnit) that the captured values refer to
  const [basisUnit, setBasisUnit] = useState('g'); // 'g'|'ml' — the form's basis, 1 g/ml is NEVER assumed

  // true = the user chose "Otro…" for liquid (manual density even if empty)
  const [densityOther, setDensityOther] = useState(
    food.density_g_ml > 0 && !DENSITY_PRESETS.some((p) => p.value === Number(food.density_g_ml))
  );
  const [aiText, setAiText] = useState('');
  const [aiFiles, setAiFiles] = useState([]);
  const [aiLoading, setAiLoading] = useState(false);
  const [aiError, setAiError] = useState('');
  const [saveError, setSaveError] = useState('');
  const [saving, setSaving] = useState(false);
  const pendingSave = useRef(false);
  const [aiZeros, setAiZeros] = useState(initialZeros); // placeholder metadata; explicit zeroes remain values
  const [aiResult, setAiResult] = useState(null); // { source, name, confidence } for the result line
  const [aiMissing, setAiMissing] = useState([]); // labels of required fields lacking reliable data
  const [fdcChips, setFdcChips] = useState([]); // up to 6 FDC matches (from usda_query or manual search)
  const [sourceNotice, setSourceNotice] = useState('');
  const basisId = useId();
  const [labelMismatch, setLabelMismatch] = useState([]); // labels where the nutrition label and OFF differ by >25%, UI only
  const [sweeteners, setSweeteners] = useState([]); // sweeteners detected by OFF (presence, not amount), UI only

  // Touching any field invalidates the prior review: the values are no longer the ones the
  // user confirmed, so the ⚠ warning re-arms immediately (and handleSave persists it).
  function setField(key, value) {
    setSaveError('');
    setForm((f) => ({ ...f, reviewed_at: null, [key]: value }));
  }

  function applyPrefill(merged, source, resultName, confidence, prefillBasisUnit = 'g') {
    setSaveError('');
    const missing = missingRequired(merged);
    const { cleaned, zeros } = stripZeros(merged);
    setAiZeros(zeros);
    setAiMissing(missing);
    setForm((f) => ({
      ...f,
      reviewed_at: null,
      name: cleaned.name || f.name,
      brand: cleaned.brand || f.brand,
      kcal: cleaned.kcal,
      protein_g: cleaned.protein_g,
      carbs_g: cleaned.carbs_g,
      fat_g: cleaned.fat_g,
      micros: cleaned.micros,
      density_g_ml: cleaned.density_g_ml ?? f.density_g_ml,
      source,
    }));
    setDensityOther(cleaned.density_g_ml > 0 && !DENSITY_PRESETS.some((p) => p.value === cleaned.density_g_ml));
    setBasis('100');
    setBasisUnit(prefillBasisUnit);
    setAiResult({ source, name: resultName, confidence });
  }

  // If the basis is 100 ml: the form stays in ml basis with the declared numbers as-is
  // (verifiable against the packaging); Gemini's density only pre-selects the dropdown.
  // The conversion to 100 g happens on save (normalizeTo100); without a density the save
  // remains blocked until the user chooses one.
  function applyPrefillWithBasis(merged, source, resultName, confidence, basisStr, densityHint) {
    if (basisStr === '100ml') {
      const density = Number(densityHint) > 0 ? Number(densityHint) : 0;
      applyPrefill(density > 0 ? { ...merged, density_g_ml: density } : merged, source, resultName, confidence, 'ml');
    } else {
      applyPrefill(merged, source, resultName, confidence);
    }
  }

  async function handleFetchData() {
    if (!aiText.trim() && aiFiles.length === 0) return;
    setAiLoading(true);
    setAiError('');
    setFdcChips([]);
    setAiResult(null);
    setAiMissing([]);
    setLabelMismatch([]);
    setSourceNotice('');
    setSweeteners([]);
    try {
      const eanTyped = extractEan(aiText);
      if (eanTyped && !eanChecksumValid(eanTyped)) {
        throw new Error(t('Código de barras inválido: dígito verificador no coincide, revísalo'));
      }
      if (eanTyped && !aiFiles.length) {
        const off = await fetchOFF(eanTyped);
        if (!off) throw new Error(t('EAN no encontrado en Open Food Facts.'));
        setSweeteners(off.sweeteners || []);
        applyPrefillWithBasis(off, 'off', off.name, null, off.per, null);
      } else {
        // Read the barcode from the images independently of the typed EAN.
        const gemini = await estimateFood(eanTyped ? '' : aiText, aiFiles);
        const detected = extractEan(gemini.ean || '');
        const eanFromGemini = detected && eanChecksumValid(detected) ? detected : null;
        const eanConflict = eanTyped && eanFromGemini && eanTyped.padStart(14, '0') !== eanFromGemini.padStart(14, '0');
        const ean = eanConflict ? null : eanTyped || eanFromGemini;
        const [candidate, fdcMatches] = await Promise.all([
          ean ? fetchOFF(ean).catch(() => null) : null,
          !eanTyped && gemini.usda_query ? searchFDC(gemini.usda_query).catch(() => []) : [],
        ]);
        const off = candidate && (eanFromGemini || photoMatchesOFF(gemini, candidate)) ? candidate : null;
        const sameBasis = off && gemini.basis === off.per;
        setFdcChips(fdcMatches);
        setSweeteners(off?.sweeteners || []);
        if (eanConflict) {
          setSourceNotice(t('El código de barras de la foto no coincide con el ingresado. Revisa que correspondan al mismo producto.'));
        } else if (candidate && !off) {
          setSourceNotice(t('Revisa que el código de barras y la foto correspondan al mismo producto. Se usaron los datos de la foto.'));
        } else if (off && !sameBasis && gemini.mode === 'etiqueta') {
          setSourceNotice(t('La etiqueta y Open Food Facts usan bases distintas. Revisa si los valores son por 100 g o por 100 ml.'));
        }
        if (gemini.mode === 'etiqueta') {
          setLabelMismatch(sameBasis ? findDiscrepancies(gemini, off) : []);
          applyPrefillWithBasis(fillFoodSource(gemini, off), 'etiqueta', null, gemini.confidence, gemini.basis, gemini.density_g_ml);
        } else if (off) {
          applyPrefillWithBasis(fillFoodSource(off, gemini, true), 'off', off.name, null, off.per, gemini.density_g_ml);
        } else if (candidate) {
          setSourceNotice(t('Revisa que el código de barras y la foto correspondan al mismo producto. Se usaron los datos del código.'));
          setSweeteners(candidate.sweeteners || []);
          applyPrefillWithBasis(candidate, 'off', candidate.name, null, candidate.per, null);
        } else {
          applyPrefillWithBasis(gemini, 'gemini', null, gemini.confidence, gemini.basis, gemini.density_g_ml);
        }
      }
    } catch (e) {
      setAiError(e.message || t('No se pudo obtener datos. Revisa la conexión o intenta con otra descripción/foto.'));
    }
    setAiLoading(false);
  }

  async function handleFdcChip(fdcId, description) {
    setAiLoading(true);
    setAiError('');
    try {
      const detail = await fetchFDC(fdcId);
      if (!detail) throw new Error(t('No se pudo obtener el detalle de USDA.'));
      applyPrefill(detail, 'usda', description, null);
    } catch (e) {
      setAiError(e.message);
    }
    setAiLoading(false);
  }

  function setMicro(key, value) {
    setForm((f) => {
      const micros = { ...f.micros };
      if (value === '') delete micros[key];
      else micros[key] = Number(value);
      return { ...f, reviewed_at: null, micros };
    });
  }

  const kcalCalc = kcalFromMacros(form);
  const hasMacros = form.protein_g !== '' || form.carbs_g !== '' || form.fat_g !== '';
  const suspicious = form.kcal !== '' && hasMacros && kcalSuspicious(form);
  // Plausibility is ALWAYS evaluated on values normalized to 100 g: with a basis ≠ 100 g
  // (e.g. "per 30 g" or per 100 ml) the absolute thresholds would be mis-scaled.
  const normForCheck = normalizeTo100(form, basis, basisUnit) ?? form;
  const implausible = macrosImplausible(normForCheck);
  const inconsistent = componentsInconsistent(normForCheck);
  const warned = Boolean(suspicious || implausible || inconsistent);
  // empty kcal → the macro-based computation (the placeholder the user sees) is saved
  // Base-catalog food (owner null): saving ALWAYS creates the user's own copy
  // (no id → handleSave takes the insert branch; the server assigns owner = auth.uid()).
  const isBaseFood = food.owner === null;
  const save = async (alsoLog = false, reviewedAt = null) => {
    if (pendingSave.current) return;
    const raw = { ...form, kcal: form.kcal === '' ? kcalCalc : form.kcal };
    const missing = NUMERIC_KEYS.filter((key) => nutritionNumber(raw[key]) == null).map(labelFor);
    const invalidMicros = Object.entries(raw.micros).filter(([, value]) => nutritionNumber(value) == null).map(([key]) => labelFor(key));
    missing.push(...invalidMicros);
    if (String(raw.density_g_ml ?? '').trim() !== '' && nutritionNumber(raw.density_g_ml) == null) {
      missing.push(t('Densidad'));
    }
    if (missing.length) {
      setSaveError(`${t('Sin dato fiable de:')} ${missing.join(', ')}`);
      return;
    }
    const values = normalizeTo100(raw, basis, basisUnit);
    if (!values) {
      setSaveError(t('Valores nutricionales fuera de rango.'));
      return;
    }
    setSaveError('');
    pendingSave.current = true;
    setSaving(true);
    const saved = reviewedAt ? { ...values, reviewed_at: reviewedAt } : values;
    try { await onSave(isBaseFood ? { ...saved, id: undefined } : saved, alsoLog); }
    finally { pendingSave.current = false; setSaving(false); }
  };
  const hiddenMicros = MICROS.slice(MICROS_DEFAULT);
  const basisDensity = nutritionNumber(form.density_g_ml) ?? 0;
  const missingDensity = basisUnit === 'ml' && !(basisDensity > 0);
  const invalidBasis = (basisUnit === 'ml' || String(basis).trim() !== '') && !(nutritionNumber(basis) > 0);
  const basisBlocked = missingDensity || invalidBasis;
  // Silent hint with the US-units equivalent: composition is captured in g/ml (labeling
  // standard), but the US user is shown what their basis is equivalent to. Display only.
  const isUS = useUnits() === 'us';

  return (
    <div className="flex flex-col gap-4">
      <div className="flex items-center gap-2">
        <button onClick={onCancel} className="p-2 -ml-2 press" aria-label={t('Volver')}>
          <ChevronLeft size={22} />
        </button>
        <h1 className="font-display text-xl">{form.id ? t('Editar alimento') : t('Nuevo alimento')}</h1>
      </div>

      {food.owner === null && (
        <p className="text-sm text-accent">
          {t('Alimento del catálogo base — al guardar se creará tu propia copia.')}
        </p>
      )}

      {AI_AVAILABLE && (
        <AiDataCard
          text={aiText}
          onText={setAiText}
          files={aiFiles}
          onFiles={setAiFiles}
          loading={aiLoading}
          error={aiError}
          onSubmit={handleFetchData}
          placeholder={t('Describe el alimento, pega un código de barras (EAN) o adjunta una foto de etiqueta/platillo')}
          hint={t('Etiqueta legible → se transcribe. EAN → Open Food Facts. Si no, estimación IA con chips USDA para genéricos. Siempre por 100 g; revisa antes de guardar.')}
        >
          {aiResult && <p className="text-xs text-text-2">{resultBadgeText(aiResult)}</p>}
          {aiMissing.length > 0 && (
            <p className="text-xs text-warn" role="status">{t('Sin dato fiable de:')} {aiMissing.join(', ')}</p>
          )}
          {sourceNotice && <p className="text-xs text-warn" role="status">⚠ {sourceNotice}</p>}
          {labelMismatch.length > 0 && (
            <p className="text-xs text-warn" role="status">
              ⚠ {t('La etiqueta y Open Food Facts difieren en:')} {labelMismatch.join(', ')}.
            </p>
          )}
          {sweeteners.length > 0 && (
            <p className="text-xs text-text-2" role="status">
              {t('Open Food Facts reporta edulcorantes:')}{' '}
              {sweeteners.map((s) => `${s.name} (${s.code})`).join(', ')}.{' '}
              {t('La cantidad casi nunca se declara; captúrala en su micro si la conoces.')}
            </p>
          )}
        </AiDataCard>
      )}

      {fdcChips.length > 0 && (
        <div className="flex flex-wrap gap-2">
          {fdcChips.map((c) => (
            <button
              key={c.fdcId}
              type="button"
              onClick={() => handleFdcChip(c.fdcId, c.description)}
              className="text-xs min-h-[44px] px-3 rounded-full bg-surface-3 border border-border text-text-2 press"
            >
              USDA: {c.description}
            </button>
          ))}
        </div>
      )}

      <form
        onSubmit={(e) => {
          e.preventDefault();
          if (basisBlocked) return; // button already disabled; safeguard in case the submit arrives via Enter
          save();
        }}
        className="flex flex-col gap-4"
      >
        <Field label={t('Nombre')} required>
          <input
            required
            value={form.name}
            onChange={(e) => setField('name', e.target.value)}
            className="input"
          />
        </Field>

        <Field label={t('Marca')}>
          <input
            value={form.brand || ''}
            onChange={(e) => setField('brand', e.target.value)}
            className="input"
          />
        </Field>

        <div className="flex flex-col gap-1 text-sm text-text-3">
          <div className="flex items-center gap-2">
            <label htmlFor={basisId}>{t('Valores por')}</label>
            <input
              id={basisId}
              type="number"
              inputMode="decimal"
              min="1"
              step="any"
              value={basis}
              onChange={(e) => setBasis(e.target.value)}
              className="w-20 min-h-[44px] rounded-xl bg-surface-2 border border-border px-3 text-center text-text font-mono tabular-nums focus:outline-none focus:ring-2 focus:ring-accent"
            />
            <div className="flex rounded-lg border border-border overflow-hidden text-sm">
              {['g', 'ml'].map((u) => (
                <button
                  type="button"
                  key={u}
                  onClick={() => setBasisUnit(u)}
                  aria-pressed={basisUnit === u}
                  className={`min-h-[44px] min-w-[44px] px-3 ${basisUnit === u ? 'bg-accent text-bg font-medium' : 'bg-surface-2 text-text-2'}`}
                >
                  {u}
                </button>
              ))}
            </div>
          </div>
          {basisUnit === 'g' && Number(basis) !== 100 && Number(basis) > 0 && (
            <span className="text-xs text-accent">{t('se convertirá a 100 g al guardar')}</span>
          )}
          {basisUnit === 'ml' && basisDensity > 0 && Number(basis) > 0 && (
            <span className="text-xs text-accent">
              {basis} ml × {basisDensity} = {round(Number(basis) * basisDensity, 1)} g → {t('se convertirá a 100 g al guardar')}
            </span>
          )}
          {basisBlocked && (
            <span className="text-xs text-warn" role="status">
              {t(missingDensity ? 'Elige el tipo de líquido para convertir ml a gramos' : 'Indica una cantidad base mayor que cero.')}
            </span>
          )}
          {isUS && Number(basis) > 0 && (
            <span className="text-xs text-text-3 font-mono tabular-nums">
              ≈ {basisUnit === 'ml' ? `${round(mlToFlOz(Number(basis)), 2)} fl oz` : `${round(gToOz(Number(basis)), 2)} oz`}
            </span>
          )}
        </div>
        <div className="grid grid-cols-[repeat(auto-fit,minmax(min(100%,9rem),1fr))] sm:grid-cols-2 gap-3 lg:hidden">
          <NumberField
            label={t('Kcal')}
            value={form.kcal}
            onChange={(v) => setField('kcal', v)}
            placeholder={aiZeros.has('kcal') ? '0' : hasMacros ? `≈ ${kcalCalc}` : ''}
          />
          <NumberField
            label={`${t('Proteína')} (g)`}
            value={form.protein_g}
            onChange={(v) => setField('protein_g', v)}
            placeholder={aiZeros.has('protein_g') ? '0' : ''}
          />
          <NumberField
            label={`${t('Carbs')} (g)`}
            value={form.carbs_g}
            onChange={(v) => setField('carbs_g', v)}
            placeholder={aiZeros.has('carbs_g') ? '0' : ''}
          />
          <NumberField
            label={`${t('Grasa')} (g)`}
            value={form.fat_g}
            onChange={(v) => setField('fat_g', v)}
            placeholder={aiZeros.has('fat_g') ? '0' : ''}
          />
          {MICROS.slice(0, MICROS_DEFAULT).map((m) => (
            <NumberField
              key={m.key}
              label={`${t(m.label)} (${m.unit})`}
              value={form.micros[m.key] ?? ''}
              onChange={(v) => setMicro(m.key, v)}
              placeholder={aiZeros.has(m.key) ? '0' : ''}
            />
          ))}
          {hiddenMicros.filter((m) => favs.includes(m.key)).map((m) => (
            <MicroField
              key={m.key}
              m={m}
              fav
              value={form.micros[m.key] ?? ''}
              onChange={(v) => setMicro(m.key, v)}
              onToggleFav={() => onToggleFav(m.key)}
              placeholder={aiZeros.has(m.key) ? '0' : ''}
            />
          ))}
        </div>

        {/* lg+: required fields full-width on top, remaining micros by category in balanced columns (CSS masonry), no accordion. */}
        <div className="hidden lg:block">
          <p className="text-xs text-text-3 pb-3">{t('★ = favorito, se promueve arriba en móvil.')}</p>
          <div className="grid grid-cols-3 xl:grid-cols-4 gap-3">
            <NumberField
              label={t('Kcal')}
              value={form.kcal}
              onChange={(v) => setField('kcal', v)}
              placeholder={aiZeros.has('kcal') ? '0' : hasMacros ? `≈ ${kcalCalc}` : ''}
            />
            <NumberField
              label={`${t('Proteína')} (g)`}
              value={form.protein_g}
              onChange={(v) => setField('protein_g', v)}
              placeholder={aiZeros.has('protein_g') ? '0' : ''}
            />
            <NumberField
              label={`${t('Carbs')} (g)`}
              value={form.carbs_g}
              onChange={(v) => setField('carbs_g', v)}
              placeholder={aiZeros.has('carbs_g') ? '0' : ''}
            />
            <NumberField
              label={`${t('Grasa')} (g)`}
              value={form.fat_g}
              onChange={(v) => setField('fat_g', v)}
              placeholder={aiZeros.has('fat_g') ? '0' : ''}
            />
            {MICROS.filter((m) => REQUIRED_MICROS.includes(m.key)).map((m) => (
              <NumberField
                key={m.key}
                label={`${t(m.label)} (${m.unit})`}
                value={form.micros[m.key] ?? ''}
                onChange={(v) => setMicro(m.key, v)}
                placeholder={aiZeros.has(m.key) ? '0' : ''}
              />
            ))}
          </div>
          {/* Full-width category + fields in a grid. Per-group masonry
              (`columns-2` + `break-inside-avoid`) left one huge column and the other
              nearly empty: with Vitamins (18), Sweeteners (18) and Amino acids (19) the
              group cannot be split and the columns never balance. */}
          <div className="mt-4 flex flex-col gap-4">
            {microGroups(MICROS.filter((m) => !REQUIRED_MICROS.includes(m.key))).map(({ cat, items }) => (
              <div key={cat}>
                <p className="text-xs uppercase tracking-wide text-text-3 pb-1">{t(cat)}</p>
                <div className="grid grid-cols-2 xl:grid-cols-3 gap-3">
                  {items.map((m) => (
                    <MicroField
                      key={m.key}
                      m={m}
                      fav={favs.includes(m.key)}
                      value={form.micros[m.key] ?? ''}
                      onChange={(v) => setMicro(m.key, v)}
                      onToggleFav={() => onToggleFav(m.key)}
                      placeholder={aiZeros.has(m.key) ? '0' : ''}
                    />
                  ))}
                </div>
              </div>
            ))}
          </div>
        </div>

        {form.kcal === '' && hasMacros && (
          <p className="text-xs text-text-3">{t('Si dejas Kcal vacío, se guardará el cálculo por macros (≈ %n).').replace('%n', kcalCalc)}</p>
        )}
        {/* ⚠ warnings: if the user has already reviewed these values and accepted them, they
            degrade to a muted line (they never disappear entirely). Touching any field
            clears reviewed_at and restores them to their full form. */}
        {!normForCheck.reviewed_at && suspicious && (
          <p className="text-sm text-warn" role="status">
            ⚠ {t('%n kcal no cuadran con los macros (≈ %m kcal por Atwater). El alimento quedará marcado para revisión.')
              .replace('%n', form.kcal).replace('%m', kcalCalc)}
          </p>
        )}
        {!normForCheck.reviewed_at && implausible && (
          <p className="text-sm text-warn" role="status">
            ⚠ {t('Valores inusualmente altos para 100 g. Revisa antes de guardar.')}
          </p>
        )}
        {!normForCheck.reviewed_at && inconsistent && (
          <p className="text-sm text-warn" role="status">
            ⚠ {t('Componente inconsistente')}: {t(inconsistent)}. {t('Revisa antes de guardar.')}
          </p>
        )}
        {form.id && !isBaseFood && warned && !normForCheck.reviewed_at && (
          <button
            type="button"
            disabled={saving || basisBlocked}
            onClick={() => save(false, new Date().toISOString())}
            className="self-start min-h-[44px] px-4 rounded-xl border border-warn text-warn font-medium press disabled:opacity-40"
          >
            {t('Marcar revisado')}
          </button>
        )}
        {warned && normForCheck.reviewed_at && (
          <p className="text-xs text-text-3" role="status">
            {t('Valores atípicos, ya revisados por ti. El aviso vuelve si cambias los valores.')}
          </p>
        )}

        <details className="lg:hidden rounded-xl bg-surface-2 border border-border px-3 py-2">
          <summary className="cursor-pointer text-sm text-text-2 py-1">{t('Más micros (opcional)')}</summary>
          <p className="text-xs text-text-3 pt-2">{t('★ = favorito: aparece arriba junto a los principales.')}</p>
          {microGroups(hiddenMicros.filter((m) => !favs.includes(m.key))).map(({ cat, items }) => (
            <div key={cat}>
              <p className="text-xs uppercase tracking-wide text-text-3 pt-4 pb-1">{t(cat)}</p>
              <div className="grid grid-cols-[repeat(auto-fit,minmax(min(100%,9rem),1fr))] sm:grid-cols-2 gap-3">
                {items.map((m) => (
                  <MicroField
                    key={m.key}
                    m={m}
                    fav={false}
                    value={form.micros[m.key] ?? ''}
                    onChange={(v) => setMicro(m.key, v)}
                    onToggleFav={() => onToggleFav(m.key)}
                    placeholder={aiZeros.has(m.key) ? '0' : ''}
                  />
                ))}
              </div>
            </div>
          ))}
        </details>

        <Field label={t('Líquido')}>
          <select
            value={densityOther ? 'otro' : String(form.density_g_ml ?? '')}
            onChange={(e) => {
              const v = e.target.value;
              setDensityOther(v === 'otro');
              if (v !== 'otro') setField('density_g_ml', v);
            }}
            className="input"
          >
            <option value="">{t('No es líquido')}</option>
            {DENSITY_PRESETS.map((p) => (
              <option key={p.value} value={String(p.value)}>
                {t(p.label)} ({p.value} g/ml)
              </option>
            ))}
            <option value="otro">{t('Otro…')}</option>
          </select>
          {densityOther && (
            <input
              type="number"
              inputMode="decimal"
              min="0"
              step="any"
              value={form.density_g_ml}
              onChange={(e) => setField('density_g_ml', e.target.value)}
              placeholder={t('densidad en g/ml')}
              className="min-h-[44px] rounded-xl bg-surface-2 border border-border px-3 text-text font-mono tabular-nums focus:outline-none focus:ring-2 focus:ring-accent placeholder:text-text-3"
              aria-label={t('Densidad en g/ml')}
            />
          )}
          <p className="text-xs text-text-3">{t('Si es líquido, al registrar podrás capturar en ml y se convierte a gramos.')}</p>
        </Field>

        <PortionsEditor
          portions={form.portions}
          onChange={(portions) => setForm((f) => ({ ...f, portions }))}
          density={Number(form.density_g_ml) || 0}
        />

        <Field label={t('Fuente')}>
          <select
            value={form.source}
            onChange={(e) => setField('source', e.target.value)}
            className="input"
          >
            <option value="manual">{t('Manual')}</option>
            <option value="etiqueta">{t('Etiqueta')}</option>
            <option value="gemini">{t('IA (Gemini)')}</option>
            <option value="off">Open Food Facts</option>
            <option value="usda">USDA</option>
          </select>
        </Field>

        {saveError && <p className="text-sm text-danger" role="status">{saveError}</p>}

        {!form.id && (
          <button
            type="button"
            disabled={saving || basisBlocked}
            onClick={() => { if (!basisBlocked && form.name.trim()) save(true); }}
            className="min-h-[44px] rounded-xl bg-accent-deep text-on-accent font-medium press disabled:opacity-40"
          >
            {t('Guardar y registrar')}
          </button>
        )}

        <button
          type="submit"
          disabled={saving || basisBlocked}
          className={`min-h-[44px] rounded-xl font-medium press disabled:opacity-40 ${form.id ? 'bg-accent-deep text-on-accent' : 'border border-border text-text'}`}
        >
          {isBaseFood ? t('Guardar copia') : t('Guardar')}
        </button>

        {onDelete && (
          <button
            type="button"
            onClick={onDelete}
            className="min-h-[44px] rounded-xl border border-danger text-danger font-medium press"
          >
            {t('Borrar')}
          </button>
        )}
      </form>
    </div>
  );
}

function Field({ label, required, children }) {
  const id = useId();
  return (
    <div className="flex flex-col gap-1">
      <label htmlFor={id} className="text-sm text-text-2 min-h-[24px] flex items-center">
        {label} {required && <span aria-hidden="true" className="text-danger">*</span>}
      </label>
      {Children.map(children, (child, index) => index === 0 ? cloneElement(child, { id }) : child)}
    </div>
  );
}

function NumberField({ label, value, onChange, placeholder }) {
  return (
    <Field label={label}>
      <input
        type="number"
        inputMode="decimal"
        step="any"
        value={value}
        onChange={(e) => onChange(e.target.value)}
        placeholder={placeholder}
        className="min-h-[44px] rounded-xl bg-surface-2 border border-border px-3 text-text font-mono tabular-nums focus:outline-none focus:ring-2 focus:ring-accent placeholder:text-text-3"
      />
    </Field>
  );
}

// Hidden/favorite micro: numeric field with a star to promote it out of "Más micros".
function MicroField({ m, fav, value, onChange, onToggleFav, placeholder }) {
  const label = t(m.label);
  const id = useId();
  return (
    <div className="flex flex-col gap-1">
      <div className="flex items-center justify-between min-h-[24px]">
        <label htmlFor={id} className="min-w-0 text-sm text-text-2 [overflow-wrap:anywhere]">{label} ({m.unit})</label>
        <button
          type="button"
          onClick={onToggleFav}
          aria-pressed={fav}
          className="grid min-h-[44px] min-w-[44px] shrink-0 place-items-center press"
          aria-label={fav ? `${t('Quitar')} ${label} ${t('de favoritos')}` : `${t('Marcar')} ${label} ${t('como favorito')}`}
        >
          <Star size={16} className={fav ? 'text-accent' : 'text-text-3'} fill={fav ? 'currentColor' : 'none'} />
        </button>
      </div>
      <input
        id={id}
        type="number"
        inputMode="decimal"
        step="any"
        value={value}
        onChange={(e) => onChange(e.target.value)}
        placeholder={placeholder}
        className="min-h-[44px] rounded-xl bg-surface-2 border border-border px-3 text-text font-mono tabular-nums focus:outline-none focus:ring-2 focus:ring-accent placeholder:text-text-3"
      />
    </div>
  );
}
