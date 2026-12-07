import { useEffect, useId, useRef, useState } from 'react';
import { ChevronLeft, Trash2, Search, X, Save } from 'lucide-react';
import { useSectionAdd } from '../lib/sectionMenu.js';
import { subscribeOffline, withOfflineBaseline } from '../lib/offline.js';
import { supabase } from '../lib/supabase.js';
import { getSessionCache } from '../lib/cache.js';
import { FOOD_COLUMNS, RECIPE_NUTRIENTS, catalogChanged, getCatalogSession, getCatalogSnapshot, searchCatalog } from '../lib/catalog.js';
import { computeRecipePer100g, groupRecipeIngredients, MICROS, MICROS_DEFAULT, round, isWaterSentinel, nutritionNumber, recipeWeightFromEstimate } from '../lib/domain.js';
import { useToast } from '../lib/useToast.js';
import { AI_AVAILABLE, estimateRecipe, parseAmount, snapDensity } from '../lib/ai.js';
import { searchFDC, fetchFDC, translateEnEs, FDC_AVAILABLE } from '../lib/sources.js';
import SwipeToDelete from '../components/SwipeToDelete.jsx';
import UndoToast from '../components/UndoToast.jsx';
import AmountField from '../components/AmountField.jsx';
import RecipeAmountInput from '../components/RecipeAmountInput.jsx';
import SortTh from '../components/SortTh.jsx';
import AiDataCard from '../components/AiDataCard.jsx';
import PortionsEditor from '../components/PortionsEditor.jsx';
import { t, useLang, useUnits, fmtG } from '../lib/i18n.js';
import { fetchFoodsForImport, parseIngredientLines } from '../lib/importer.js';

const SOURCE_LABELS = { manual: 'Manual', gemini: 'IA', ia_personal: 'IA personal' };

async function updateSearchRecipe(started, recipe) {
  if (started !== getCatalogSession()) return;
  let meta;
  try {
    const { data } = await supabase.from('recipe_per_100g').select(RECIPE_NUTRIENTS)
      .eq('recipe_id', recipe.id).maybeSingle();
    meta = data;
  } catch {
    // Keep the recipe searchable even if the nutrients cannot yet be read.
  }
  catalogChanged(started, 'recipe', [{ id: recipe.id, row: { ...recipe, ...meta } }]);
}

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

export default function Recipes() {
  const { cacheGet, cacheSet } = getSessionCache();
  useLang();
  // SWR: paints the session cache instantly while the background load() refreshes it.
  const [recipes, setRecipes] = useState(() => cacheGet('recipes') || getCatalogSnapshot().recipes
    .map((recipe) => ({ ...recipe, kcal100: recipe.kcal })));
  const [loading, setLoading] = useState(() => !cacheGet('recipes') && !getCatalogSnapshot().complete);
  const [query, setQuery] = useState('');
  const [editing, setEditing] = useState(null); // null | {} | recipe
  const [toast, showToast] = useToast();
  const [undoData, setUndoData] = useState(null); // { recipe, items, timer } after a deletion, for "Undo"
  const [favMicros, setFavMicros] = useState([]); // prefs.data.fav_micros, for the extended lg+ preview
  const isLg = useIsLgUp();
  const [sortKey, setSortKey] = useState(null);
  const [sortDir, setSortDir] = useState('asc');
  const [filterSource, setFilterSource] = useState('');
  const searchRef = useRef(null);
  const editorRequest = useRef(0);
  const baseLoad = useRef(null);
  useSectionAdd('/recipes', () => openEditor({}), !editing);

  useEffect(() => {
    if (!query.trim()) {
      baseLoad.current = load();
      return;
    }
    const t = setTimeout(load, 250);
    return () => clearTimeout(t);
  // `load` is rebuilt every render: the debounce must follow the query, not the closure's identity.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [query]);

  useEffect(() => {
    loadPrefs();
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

  async function loadPrefs() {
    const { data } = await supabase.from('prefs').select('data').maybeSingle();
    if (data?.data?.fav_micros) setFavMicros(data.data.fav_micros);
  }

  async function load() {
    const started = getCatalogSession();
    // Only the base list (no search) is cached: it is the view shown when landing
    // on the tab. The skeleton only appears when there is nothing to paint.
    const isBase = !query.trim();
    if (!(isBase && cacheGet('recipes'))) setLoading(true);
    let req = supabase.from('recipes').select('*').order('name');
    if (!isBase) req = req.ilike('name', `%${query.trim()}%`);
    const [{ data: rs, error: rsError }, { data: per100, error: per100Error }] = await Promise.all([
      req,
      supabase.from('recipe_per_100g').select('recipe_id, kcal'),
    ]);
    if (started !== getCatalogSession()) return;
    if (rsError || per100Error) {
      showToast(t('No se pudieron cargar las recetas — revisa tu conexión.'));
      setLoading(false);
      return;
    }
    const kcalById = new Map((per100 || []).map((p) => [p.recipe_id, p.kcal]));
    const list = (rs || []).map((r) => ({ ...r, kcal100: kcalById.get(r.id) }));
    setRecipes(isBase ? cacheSet('recipes', list) : list);
    setLoading(false);
  }

  useEffect(() => subscribeOffline(change => {
    if (change && change.type !== 'queued' && change.op.mutation.p_resource.includes('recipe')) load();
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }), [query]);

  async function openEditor(recipe) {
    const request = ++editorRequest.current;
    if (!recipe.id) {
      setEditing({ editorId: request, creationId: crypto.randomUUID(), name: '', cooked_weight_g: '', portions: [], ingredients: [], source: 'manual' });
      return;
    }
    const started = getCatalogSession();
    const { data, error } = await supabase.rpc('recipe_edit_snapshot', { p_recipe_id: recipe.id });
    if (request !== editorRequest.current || started !== getCatalogSession()) return;
    if (error || !data?.recipe || !data.revision) {
      showToast(t('Abre esta receta con conexión para descargar su versión actual.'));
      return;
    }
    const { recipe: current, items, revision } = data;
    setEditing({
      ...current,
      editorId: request,
      revision,
      cooked_weight_g: current.cooked_weight_g ?? '',
      portions: current.portions || [],
      ingredients: items.map((i) => ({ food: i.foods, grams: i.grams })),
    });
  }

  async function handleSave(form) {
    const started = getCatalogSession();
    if (form.ingredients.some((i) => !i.food.id)) {
      return t('Revisa los ingredientes: cada uno necesita una cantidad mayor que cero.');
    }
    const payload = {
      name: form.name,
      cooked_weight_g: nutritionNumber(form.cooked_weight_g),
      portions: form.portions.map((p) => ({ name: p.name.trim(), grams: Number(p.grams) })),
      source: form.source || 'manual',
    };
    let error;
    let recipeId;
    try {
      ({ data: recipeId, error } = await withOfflineBaseline(supabase.rpc('save_recipe_checked', {
        p_recipe_id: form.id || null,
        p_expected: form.revision || null,
        p_creation_id: form.creationId || null,
        p_new_foods: form.ingredients.filter((row) => row.isNew).map(({ food }) => stagedFoodPayload(food)),
        p_name: payload.name,
        p_cooked_weight_g: payload.cooked_weight_g,
        p_portions: payload.portions,
        p_source: payload.source,
        p_items: groupRecipeIngredients(form.ingredients).map(({ food, grams }) => ({ food_id: food.id, grams })),
      }), form.ingredients.map(({ food }) => food)));
    } catch (e) { error = e; }
    if (error) {
      if (error.code === 'PT409') return t('La receta cambió en otra sesión. Tu borrador sigue abierto. Abre la versión actual para revisar los cambios.');
      if (error.message === 'Ingredient unavailable' || error.code === '23503') {
        return t('Un ingrediente ya no está disponible. Quítalo y elige otro del catálogo.');
      }
      return t('No se pudo guardar la receta. Revisa los datos y la conexión e inténtalo de nuevo.');
    }
    if (started !== getCatalogSession()) return null;
    const created = form.ingredients.filter((row) => row.isNew).map(({ food }) => ({
      id: food.id, row: { ...stagedFoodPayload(food), owner: started?.owner },
    }));
    if (created.length) catalogChanged(started, 'food', created);
    const saved = { ...payload, name: payload.name.trim() };
    const applySaved = (rows) => rows.map((row) => row.id === recipeId ? { ...row, ...saved } : row);
    const cached = cacheGet('recipes');
    if (cached) cacheSet('recipes', applySaved(cached));
    setRecipes(applySaved);
    await updateSearchRecipe(started, { ...saved, id: recipeId, owner: started?.owner });
    if (started !== getCatalogSession()) return null;
    if (form.editorId === editorRequest.current) setEditing(null);
    load();
    return null;
  }

  // Deletion without confirmation (swipe and the "Borrar" button): optimistic + 5 s "Undo"
  // that re-inserts the recipe and its ingredients. Consistent with Today.
  async function handleDelete(id) {
    const started = getCatalogSession();
    const { data: baseline, error: readError } = await supabase.rpc('recipe_edit_snapshot', { p_recipe_id: id });
    if (started !== getCatalogSession()) return;
    if (readError || !baseline?.recipe) {
      showToast(t('Abre esta receta con conexión para descargar su versión actual.'));
      return;
    }
    const { data, error } = await supabase.rpc('delete_recipe_with_snapshot', { p_recipe_id: id });
    if (started !== getCatalogSession()) return;
    if (error || !data?.recipe || !data.undo) {
      load();
      showToast(error?.code === '23503' ? t('Tiene registros asociados, no se puede borrar.') : t('No se pudo borrar la receta.'));
      return;
    }
    const { recipe, undo } = data;
    setEditing(null);
    setRecipes((rows) => rows.filter((row) => row.id !== id));
    catalogChanged(started, 'recipe', [{ id }]);
    setUndoData((prev) => {
      if (prev?.timer) clearTimeout(prev.timer);
      const timer = setTimeout(() => setUndoData(null), 5000);
      return { recipe, undo, timer };
    });
  }

  async function handleUndo() {
    if (!undoData) return;
    const started = getCatalogSession();
    clearTimeout(undoData.timer);
    const { recipe, undo } = undoData;
    setUndoData(null);
    const { error } = await supabase.rpc('restore_recipe', { p_snapshot: undo });
    if (started !== getCatalogSession()) return;
    if (error) {
      showToast(t('No se pudo deshacer.'));
      return;
    }
    await updateSearchRecipe(started, recipe);
    if (started !== getCatalogSession()) return;
    load();
  }

  // <lg: full-page replacement, unchanged from the existing behavior.
  if (editing && !isLg) {
    return (
      <div className="px-4 py-4">
        <RecipeForm
          key={editing.editorId}
          recipe={editing}
          favMicros={favMicros}
          onCancel={() => setEditing(null)}
          onSave={handleSave}
          onDelete={editing.id ? () => handleDelete(editing.id) : null}
          onSelectRecipe={openEditor}
          waitForBaseRecipes={() => baseLoad.current}
        />
      </div>
    );
  }

  function toggleSort(key) {
    setSortDir((d) => (sortKey === key ? (d === 'asc' ? 'desc' : 'asc') : 'asc'));
    setSortKey(key);
  }

  const sourceOptions = [...new Set(['manual', 'gemini', ...recipes.map((r) => r.source).filter(Boolean)])];

  let visibleRecipes = recipes;
  if (filterSource) visibleRecipes = visibleRecipes.filter((r) => r.source === filterSource);
  if (sortKey) {
    visibleRecipes = [...visibleRecipes].sort((a, b) => {
      let av = a[sortKey];
      let bv = b[sortKey];
      if (typeof av === 'string') av = av.toLowerCase();
      if (typeof bv === 'string') bv = bv.toLowerCase();
      // null always last, regardless of direction (kcal100 may be missing).
      if (av == null && bv == null) return 0;
      if (av == null) return 1;
      if (bv == null) return -1;
      if (av < bv) return sortDir === 'asc' ? -1 : 1;
      if (av > bv) return sortDir === 'asc' ? 1 : -1;
      return 0;
    });
  }

  return (
    <div className="px-4 py-4 flex flex-col gap-4 lg:grid lg:grid-cols-[minmax(0,5fr)_minmax(0,7fr)] lg:gap-6 lg:items-start">
      <div className="flex flex-col gap-4 lg:col-start-1">
        <h1 className="font-display text-xl">{t('Recetas')}</h1>

        <div className="flex flex-col lg:flex-row gap-2">
          <div className="relative flex-1">
            <Search size={18} className="absolute left-3 top-1/2 -translate-y-1/2 text-text-3" />
            <input
              ref={searchRef}
              value={query}
              onChange={(e) => setQuery(e.target.value)}
              placeholder={t('Buscar…')}
              className="w-full min-h-[44px] rounded-xl bg-surface-2 border border-border pl-10 pr-3 text-text focus:outline-none focus:ring-2 focus:ring-accent"
            />
          </div>
          <div className="hidden lg:flex gap-2">
            <select
              value={filterSource}
              onChange={(e) => setFilterSource(e.target.value)}
              className="min-h-[44px] rounded-xl bg-surface-2 border border-border px-3 text-text focus:outline-none focus:ring-2 focus:ring-accent"
            >
              <option value="">{t('Todos')}</option>
              {sourceOptions.map((s) => (
                <option key={s} value={s}>{t(SOURCE_LABELS[s] || s)}</option>
              ))}
            </select>
          </div>
        </div>

        {loading && (
          <div className="flex flex-col gap-2">
            {[0, 1].map((i) => (
              <div key={i} className="h-16 rounded-2xl bg-surface animate-pulse" />
            ))}
          </div>
        )}

        {!loading && recipes.length === 0 && (
          <div className="flex flex-col items-center gap-3 py-12 text-center">
            <p className="text-text-2">{t('Sin recetas aún')}</p>
            <button
              onClick={() => openEditor({})}
              className="min-h-[44px] px-4 rounded-xl bg-accent-deep text-on-accent font-medium press"
            >
              {t('Crear la primera')}
            </button>
          </div>
        )}

        {/* <lg: cards + swipe. No source filter (control is lg+ only), the search already filters. */}
        {!loading && recipes.length > 0 && (
          <div className="flex flex-col gap-4 lg:hidden">
            {recipes.map((r) => (
              <SwipeToDelete
                key={r.id}
                onTap={() => openEditor(r)}
                onDelete={() => handleDelete(r.id)}
                className={`rounded-2xl bg-surface border p-4 flex justify-between items-center ${
                  editing?.id === r.id ? 'border-accent ring-1 ring-accent' : 'border-border'
                }`}
              >
                <span className="font-medium">
                  {r.name}
                  {r.source === 'gemini' && <span className="ml-1.5 text-[10px] text-accent align-middle">≈ {t('IA')}</span>}
                </span>
                {r.kcal100 != null && <span className="font-mono tabular-nums text-text-2 text-sm">{r.kcal100} kcal/100g</span>}
              </SwipeToDelete>
            ))}
          </div>
        )}

        {/* lg+: sortable table with hover actions, mirroring Foods. */}
        {!loading && recipes.length > 0 && (
          <div className="hidden lg:block rounded-2xl border border-border overflow-x-auto">
            <table className="w-full text-sm">
              <thead>
                <tr className="bg-surface-2 text-text-2 text-left">
                  <SortTh label={t('Nombre')} sortKey="name" active={sortKey} dir={sortDir} onSort={toggleSort} />
                  <SortTh label="Kcal/100g" sortKey="kcal100" active={sortKey} dir={sortDir} onSort={toggleSort} align="right" />
                  <th className="px-3 py-2 text-center w-20">⚠</th>
                </tr>
              </thead>
              <tbody>
                {visibleRecipes.map((r) => (
                  <tr
                    key={r.id}
                    onClick={() => openEditor(r)}
                    className={`group relative border-t border-border cursor-pointer hover:bg-surface-2 ${
                      editing?.id === r.id ? 'bg-surface-2 ring-1 ring-inset ring-accent' : ''
                    }`}
                  >
                    <td className="px-3 py-2 font-medium">{r.name}</td>
                    <td className="px-3 py-2 text-right font-mono tabular-nums">{r.kcal100 ?? '—'}</td>
                    <td className="px-3 py-2">
                      <div className="flex items-center justify-center gap-1">
                        <span className="w-10 flex justify-center text-[10px] text-accent">
                          {r.source === 'gemini' && `≈ ${t('IA')}`}
                        </span>
                        <button
                          onClick={(e) => {
                            e.stopPropagation();
                            handleDelete(r.id);
                          }}
                          className="p-1.5 text-text-2 hover:text-danger opacity-0 group-hover:opacity-100 group-focus-within:opacity-100"
                          aria-label={`${t('Borrar')} ${r.name}`}
                        >
                          <Trash2 size={16} />
                        </button>
                      </div>
                    </td>
                  </tr>
                ))}
                {visibleRecipes.length === 0 && (
                  <tr>
                    <td colSpan={3} className="px-3 py-6 text-center text-text-2">{t('Sin resultados con estos filtros.')}</td>
                  </tr>
                )}
              </tbody>
            </table>
          </div>
        )}
      </div>

      {/* Right panel (lg+): editor, master-detail. */}
      <div className="hidden lg:block lg:col-start-2 lg:sticky lg:top-6">
        {editing ? (
          <div className="rounded-2xl bg-surface border border-border p-6">
            <RecipeForm
              key={editing.editorId}
              recipe={editing}
              favMicros={favMicros}
              onCancel={() => setEditing(null)}
              onSave={handleSave}
              onDelete={editing.id ? () => handleDelete(editing.id) : null}
              onSelectRecipe={openEditor}
              waitForBaseRecipes={() => baseLoad.current}
            />
          </div>
        ) : (
          <div className="rounded-2xl bg-surface border border-border p-10 flex flex-col items-center gap-3 text-center">
            <p className="text-text-2">{t('Selecciona una receta o crea una nueva')}</p>
            <button
              onClick={() => openEditor({})}
              className="min-h-[44px] px-4 rounded-xl bg-accent-deep text-on-accent font-medium press"
            >
              ＋ {t('Nueva receta')}
            </button>
          </div>
        )}
      </div>

      {undoData && <UndoToast message={t('Receta borrada')} onUndo={handleUndo} />}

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

// Removes the typed amount (if any) from the text, for the anti-duplicate short-circuit
// and to avoid polluting the searched name with "350ml" etc.
function stripAmountText(text) {
  return text.replace(/\d+(?:[.,]\d+)?\s*(ml|l|g|gr|kg)\b/i, '').trim();
}

// recipe_items has a composite PK (recipe_id, food_id): two ingredients with different
// text can resolve to the same food (alias + db_match, or two manual searches).
// Summing grams instead of duplicating avoids the 409 on save.
function mergeIngredient(ingredients, food, grams, procedencia, isNew = false, fromAi = false) {
  const idx = ingredients.findIndex((i) => i.food.id === food.id);
  if (idx === -1) return [...ingredients, { food, grams, procedencia, isNew, fromAi }];
  const next = [...ingredients];
  next[idx] = { ...next[idx], grams: (Number(next[idx].grams) || 0) + (Number(grams) || 0) };
  return next;
}

function stagedFoodPayload(food) {
  return {
    id: food.id,
    name: food.name,
    kcal: nutritionNumber(food.kcal),
    protein_g: nutritionNumber(food.protein_g),
    carbs_g: nutritionNumber(food.carbs_g),
    fat_g: nutritionNumber(food.fat_g),
    micros: food.micros || {},
    source: food.source || 'gemini',
  };
}

function RecipeForm({ recipe, favMicros, onCancel, onSave, onDelete, onSelectRecipe, waitForBaseRecipes }) {
  useLang();
  const units = useUnits();
  const nameId = useId();
  const cookedWeightId = useId();
  const [form, setForm] = useState(recipe);
  const [query, setQuery] = useState('');
  const [results, setResults] = useState([]);

  const [aiText, setAiText] = useState('');
  const [aiFiles, setAiFiles] = useState([]);
  const [aiLoading, setAiLoading] = useState(false);
  const [aiError, setAiError] = useState('');
  const [aiResult, setAiResult] = useState(null); // { confidence, kcalTotalEstimate }
  const [needsCookedWeight, setNeedsCookedWeight] = useState(false);
  const [dupMatches, setDupMatches] = useState([]);
  const [confirmNew, setConfirmNew] = useState(false); // save gate: confirm the creation of staged foods
  const [saveError, setSaveError] = useState('');
  const [pasteText, setPasteText] = useState('');
  const [pasteMsg, setPasteMsg] = useState('');
  const [pastePending, setPastePending] = useState([]);
  const [pasting, setPasting] = useState(false);
  const [saving, setSaving] = useState(false);
  const savingRef = useRef(false);

  useEffect(() => {
    if (!query.trim()) {
      // Emptying the box clears the hits immediately; deferring it to the debounced search would leave the previous ones on screen for 250 ms.
      // eslint-disable-next-line react-hooks/set-state-in-effect
      setResults([]);
      return;
    }
    const t = setTimeout(async () => {
      const { data } = await supabase
        .from('foods')
        .select('id, name, kcal, protein_g, carbs_g, fat_g, micros, density_g_ml, portions, source')
        .ilike('name', `%${query.trim()}%`)
        .limit(8);
      // base catalog (usda) last, stable order
      setResults([...(data || [])].sort((a, b) => (a.source === 'usda') - (b.source === 'usda')));
    }, 250);
    return () => clearTimeout(t);
  }, [query]);

  function addIngredient(food) {
    setForm((f) => ({ ...f, ingredients: [...f.ingredients, { food, grams: '', rowId: crypto.randomUUID() }] }));
    setQuery('');
    setResults([]);
  }

  function setIngredientGrams(index, grams) {
    setForm((f) => ({
      ...f,
      ingredients: f.ingredients.map((ing, i) => (i === index ? { ...ing, grams } : ing)),
    }));
  }

  function removeIngredient(index) {
    setForm((f) => ({ ...f, ingredients: f.ingredients.filter((_, i) => i !== index) }));
  }

  function acceptPasted(parsed) {
    const accepted = parsed.filter((row) => row.valid);
    const pending = parsed.filter((row) => !row.valid);
    if (accepted.length) {
      setForm((f) => ({
        ...f,
        ingredients: [...f.ingredients, ...accepted.map((row) => ({ food: row.food, grams: row.grams, rowId: crypto.randomUUID() }))],
      }));
    }
    setPastePending(pending);
    setPasteText(pending.map(({ line }) => line).join('\n'));
    setPasteMsg(t('%n añadidos').replace('%n', accepted.length));
  }

  async function addPastedIngredients() {
    setPasting(true);
    try {
      const catalog = (await fetchFoodsForImport({ rejectOnError: true })).filter((f) => !isWaterSentinel(f));
      acceptPasted(parseIngredientLines(pasteText, catalog));
    } catch {
      setPasteMsg(t('No se pudo cargar el catálogo. Intenta de nuevo.'));
    } finally {
      setPasting(false);
    }
  }

  function choosePastedFood(index, food) {
    const row = pastePending[index];
    const [parsed] = parseIngredientLines(row.line, [{ ...food, name: row.name }]);
    acceptPasted(pastePending.map((item, i) => i === index ? { ...parsed, food } : item));
  }

  // --- "Datos con IA" (AI data): decomposition into ingredients ---

  async function handleAiSubmit() {
    if (!aiText.trim() && aiFiles.length === 0) return;
    setAiError('');
    setDupMatches([]);
    setAiResult(null);
    const dedupQuery = stripAmountText(aiText);
    const started = getCatalogSession();
    if (dedupQuery && started) {
      if (!getCatalogSnapshot().complete && !getSessionCache().cacheGet('recipes')) {
        setAiLoading(true);
        await waitForBaseRecipes();
        setAiLoading(false);
      }
      if (started !== getCatalogSession()) return;
      const snapshot = getCatalogSnapshot();
      const cached = snapshot.complete ? [] : getSessionCache().cacheGet('recipes') || [];
      const owned = [...cached, ...snapshot.recipes].filter((row) => row.owner === started.owner);
      const recipes = [...new Map(owned.map((row) => [row.id, row])).values()];
      const matches = searchCatalog(dedupQuery, { recipes, foods: [] }, new Map()).slice(0, 5);
      if (matches.length > 0) {
        setDupMatches(matches);
        return;
      }
      const { data } = await supabase.from('recipes').select('id,name')
        .eq('owner', started.owner).ilike('name', `%${dedupQuery}%`).limit(5);
      if (started !== getCatalogSession()) return;
      if (data?.length) {
        setDupMatches(data);
        return;
      }
    }
    await runEstimate();
  }

  async function runEstimate() {
    setAiLoading(true);
    setAiError('');
    try {
      const [{ data: foods }, { data: prefsRow }] = await Promise.all([
        supabase.from('foods').select('id, name, kcal, protein_g, carbs_g, fat_g, micros, density_g_ml, portions'),
        supabase.from('prefs').select('data').maybeSingle(),
      ]);
      const catalogFoods = (foods || []).filter((f) => !isWaterSentinel(f));
      const aliases = prefsRow?.data?.ingredient_aliases || {};
      const catalogNames = catalogFoods.map((f) => f.name);
      const result = await estimateRecipe(aiText, aiFiles, catalogNames);
      applyEstimate(result, catalogFoods, aliases);
    } catch (e) {
      setAiError(e.message || t('No se pudo obtener datos. Revisa la conexión o intenta con otra descripción/foto.'));
    }
    setAiLoading(false);
  }

  function applyEstimate(result, catalogFoods, aliases) {
    const parsed = parseAmount(aiText);
    const totalG = recipeWeightFromEstimate(parsed, result.total_weight_g, snapDensity);
    const unresolvedVolume = parsed?.unit === 'ml' && totalG == null;
    if (unresolvedVolume || totalG != null) setNeedsCookedWeight(unresolvedVolume);

    // Ingredients with a catalog/alias match → real food (compact row). No match →
    // staged card (isNew) pre-filled with the AI's fallback nutrients, editable and
    // individually savable. Priority: alias/catalog > AI (the card offers USDA as a swap).
    let aiCatalog = [];
    const staged = [];
    for (const ing of result.ingredients) {
      const norm = ing.name_es.trim().toLowerCase();
      const aliasFood = norm && aliases[norm] ? catalogFoods.find((f) => f.id === aliases[norm]) : null;
      if (aliasFood) {
        aiCatalog = mergeIngredient(aiCatalog, aliasFood, ing.grams, 'alias', false, true);
        continue;
      }
      const dbMatches = ing.db_match
        ? catalogFoods.filter((f) => f.name.trim().toLowerCase() === ing.db_match.trim().toLowerCase())
        : [];
      const dbFood = dbMatches.length === 1 ? dbMatches[0] : null;
      if (dbFood) {
        aiCatalog = mergeIngredient(aiCatalog, dbFood, ing.grams, t('catálogo'), false, true);
        continue;
      }
      staged.push({
        food: {
          name: ing.name_es,
          kcal: ing.kcal,
          protein_g: ing.protein_g,
          carbs_g: ing.carbs_g,
          fat_g: ing.fat_g,
          micros: ing.micros || {},
          id: crypto.randomUUID(),
          source: 'gemini',
        },
        grams: ing.grams,
        procedencia: t('IA'),
        isNew: true,
        fromAi: true,
        name_es: ing.name_es,
        usda_query: ing.usda_query,
      });
    }

    // Re-running "Obtener datos" REPLACES what was AI-derived (fromAi); only what the
    // user added manually survives. Prevents accumulation from pressing it several times.
    // ponytail: individually saved items keep fromAi, so a re-tap also replaces them
    // (they remain in the catalog, nothing is lost) and there is no double-counting of grams.
    setForm((f) => {
      let next = f.ingredients.filter((i) => !i.fromAi);
      for (const r of aiCatalog) next = mergeIngredient(next, r.food, r.grams, r.procedencia, false, true);
      return {
        ...f,
        name: f.name || result.name,
        cooked_weight_g: unresolvedVolume ? '' : totalG ?? f.cooked_weight_g,
        ingredients: [...next, ...staged],
        source: 'gemini',
      };
    });
    setAiResult({ confidence: result.confidence, kcalTotalEstimate: result.kcal_total_estimate });
  }

  async function learnAlias(nameEs, foodId) {
    const norm = nameEs.trim().toLowerCase();
    if (!norm) return;
    // ingredient_aliases is one key (merge is shallow): read its current value, write only that key
    const { data } = await supabase.from('prefs').select('data').maybeSingle();
    const aliases = { ...(data?.data?.ingredient_aliases || {}), [norm]: foodId };
    await supabase.rpc('merge_prefs', { patch: { ingredient_aliases: aliases } });
  }

  // Inline editing of a staged card (name/kcal/macros); the preview reacts on the fly.
  function setIngredientFood(index, patch) {
    setForm((f) => ({
      ...f,
      ingredients: f.ingredients.map((x, i) => (i === index ? { ...x, food: { ...x.food, ...patch } } : x)),
    }));
  }

  // Swap of a staged card to a REAL catalog food: it leaves edit mode (compact row).
  // Learns an alias from the original name. Keeps fromAi (the AI-derived flag).
  function swapIngredientToCatalog(index, food, learn) {
    const nameEs = form.ingredients[index]?.name_es;
    setForm((f) => {
      const item = f.ingredients[index];
      const rest = f.ingredients.filter((_, i) => i !== index);
      return { ...f, ingredients: mergeIngredient(rest, food, item.grams || '', t('catálogo'), false, item.fromAi) };
    });
    if (learn && nameEs) learnAlias(nameEs, food.id);
  }

  // Swap to USDA data: remains staged (isNew) and editable, pre-filled with USDA's
  // per-100 g values; the Spanish name from the flow is preserved.
  function swapIngredientToUsda(index, detail) {
    setForm((f) => ({
      ...f,
      ingredients: f.ingredients.map((x, i) =>
        i === index ? { ...x, food: { ...detail, name: x.name_es, id: crypto.randomUUID(), source: 'usda' } } : x
      ),
    }));
  }

  function validateStaged(food) {
    const missing = [['kcal', 'Kcal'], ['protein_g', 'Prot'], ['carbs_g', 'Carbs'], ['fat_g', 'Grasa']]
      .filter(([key]) => nutritionNumber(food[key]) == null).map(([, label]) => t(label));
    if (!missing.length) return true;
    setSaveError(`${food.name} · ${t('Sin dato fiable de:')} ${missing.join(', ')}`);
    return false;
  }

  async function persistNewFood(food) {
    const started = getCatalogSession();
    const payload = stagedFoodPayload(food);
    const { data, error } = await supabase.from('foods').insert(payload).select(FOOD_COLUMNS).single();
    if (!error && data) catalogChanged(started, 'food', [{ id: data.id, row: data }]);
    return error ? null : data;
  }

  async function saveIngredientNow(index) {
    const ing = form.ingredients[index];
    if (Number.isNaN(ing.grams)) {
      setSaveError(t('Revisa los ingredientes: cada uno necesita una cantidad mayor que cero.'));
      return;
    }
    if (!validateStaged(ing.food)) return;
    setSaveError('');
    const saved = await persistNewFood(ing.food);
    if (!saved) {
      setSaveError(t('No se pudo guardar el alimento. Intenta de nuevo.'));
      return;
    }
    setForm((f) => ({
      ...f,
      ingredients: f.ingredients.map((x, i) =>
        i === index ? { food: saved, grams: x.grams, procedencia: x.procedencia, fromAi: x.fromAi } : x
      ),
    }));
  }

  const preview = computeRecipePer100g(form.ingredients, form.cooked_weight_g);
  const previewMicros = MICROS.filter((m, i) => (i < MICROS_DEFAULT || favMicros.includes(m.key)) && m.key !== 'agua_ml');
  const previewMicroRows = preview && previewMicros.map((m) => {
    const v = preview.micros?.[m.key];
    return (
      <div key={m.key} className="flex justify-between gap-2 py-1.5 border-t border-border text-sm">
        <span className="text-text-2">{t(m.label)}</span>
        <span className={`text-right font-mono tabular-nums ${v == null ? 'text-text-3' : ''}`}>
          {v == null ? t('Sin dato') : `${v} ${m.unit}${preview.micros_complete?.[m.key] === true ? '' : ` (${t('parcial')})`}`}
        </span>
      </div>
    );
  });

  // Deterministic warnings of the AI flow, never blocking.
  const sumGrams = form.ingredients.reduce((s, i) => s + (Number(i.grams) || 0), 0);
  const totalGNum = Number(form.cooked_weight_g) || 0;
  const massDiffRatio = totalGNum > 0 && sumGrams > 0 ? Math.abs(sumGrams - totalGNum) / totalGNum : 0;
  const showAdjustButton = massDiffRatio > 0.05;
  const massWarn = massDiffRatio > 0.2;
  const adjustFactor = showAdjustButton ? round(totalGNum / sumGrams, 2) : null;

  const calcKcalTotal = preview && totalGNum > 0 ? round((preview.kcal * totalGNum) / 100, 0) : null;
  const kcalTotalEstimate = aiResult?.kcalTotalEstimate;
  const kcalMismatch =
    form.ingredients.every((i) => !i.isNew) &&
    kcalTotalEstimate != null &&
    calcKcalTotal != null &&
    calcKcalTotal >= 50 &&
    kcalTotalEstimate >= 50 &&
    Math.abs(calcKcalTotal - kcalTotalEstimate) / Math.max(calcKcalTotal, kcalTotalEstimate) > 0.25;
  const densityOutOfRange = preview && preview.kcal > 900;

  function handleAdjustMass() {
    setForm((f) => ({
      ...f,
      ingredients: f.ingredients.map((ing) => ({ ...ing, grams: Math.round(Number(ing.grams) * adjustFactor) })),
    }));
  }

  // Staged foods (chosen from USDA/AI) not yet persisted. They are created upon
  // confirming the recipe save; the user can also save them one by one beforehand.
  const newFoods = form.ingredients.filter((i) => i.isNew);

  async function handleSaveClick() {
    if (savingRef.current) return;
    if (pasteText.trim()) {
      setSaveError(t('Resuelve o retira las líneas pendientes del texto pegado antes de guardar.'));
      return;
    }
    const weight = form.cooked_weight_g ?? '';
    const portions = (form.portions || []).filter((p) => p.name.trim() || p.grams !== '');
    if (!form.name.trim()) {
      setSaveError(t('Escribe un nombre para la receta.'));
      return;
    }
    if (form.ingredients.some((item) => !(nutritionNumber(item.grams) > 0))) {
      setSaveError(t('Revisa los ingredientes: cada uno necesita una cantidad mayor que cero.'));
      return;
    }
    if (weight !== '' && !(nutritionNumber(weight) > 0)) {
      setSaveError(t('Introduce un peso cocido mayor que cero.'));
      return;
    }
    if (needsCookedWeight && weight === '') {
      setSaveError(t('Falta densidad para convertir el volumen. Introduce el peso cocido.'));
      return;
    }
    if (portions.some((p) => !p.name.trim() || !(nutritionNumber(p.grams) > 0))) {
      setSaveError(t('Revisa las porciones: cada una necesita un nombre y una cantidad mayor que cero.'));
      return;
    }
    if (newFoods.some((item) => !validateStaged(item.food))) return;
    if (newFoods.length > 0 && !confirmNew) {
      setConfirmNew(true);
      return;
    }
    setSaveError('');
    savingRef.current = true;
    setSaving(true);
    try {
      const error = await onSave({ ...form, portions });
      if (error) setSaveError(error);
    } finally {
      savingRef.current = false;
      setSaving(false);
    }
  }

  return (
    <fieldset disabled={saving} className="min-w-0 flex flex-col gap-4">
      <div className="flex items-center gap-2">
        <button onClick={onCancel} className="p-2 -ml-2 press" aria-label={t('Volver')}>
          <ChevronLeft size={22} />
        </button>
        <h1 className="font-display text-xl">{form.id ? t('Editar receta') : t('Nueva receta')}</h1>
      </div>

      {!form.id && AI_AVAILABLE && (
        <AiDataCard
          text={aiText}
          onText={setAiText}
          files={aiFiles}
          onFiles={setAiFiles}
          loading={aiLoading}
          error={aiError}
          onSubmit={handleAiSubmit}
          placeholder={t('Describe el platillo o bebida (p. ej. «Caramel Macchiato 350ml») o adjunta una foto')}
          hint={t('Gemini descompone en ingredientes con nutrientes de respaldo (prefill revisable). Cada alimento nuevo se edita y guarda por separado; prioridad: catálogo › USDA › IA.')}
        >
          {dupMatches.length > 0 && (
            <div className="flex flex-col gap-2">
              <p className="text-xs text-text-2">{t('Ya la tienes:')}</p>
              <div className="flex flex-wrap gap-2">
                {dupMatches.map((r) => (
                  <button
                    key={r.id}
                    type="button"
                    onClick={() => onSelectRecipe(r)}
                    className="text-xs min-h-[44px] px-3 rounded-full bg-surface-3 border border-border text-text-2 press"
                  >
                    {r.name}
                  </button>
                ))}
                <button
                  type="button"
                  onClick={() => {
                    setDupMatches([]);
                    runEstimate();
                  }}
                  className="text-xs min-h-[44px] px-3 rounded-full border border-border text-text-2 press"
                >
                  {t('Continuar de todos modos')}
                </button>
              </div>
            </div>
          )}
          {needsCookedWeight && !(nutritionNumber(form.cooked_weight_g) > 0) && (
            <p className="text-xs text-warn" role="status">{t('Falta densidad para convertir el volumen. Introduce el peso cocido.')}</p>
          )}
          {aiResult && (
            <p className="text-xs text-text-2">
              ≈ {t('Ingredientes por IA (confianza %n) — revisa cantidades y nutrientes; guarda cada alimento nuevo.')
                .replace('%n', t(aiResult.confidence) || '—')}
            </p>
          )}
        </AiDataCard>
      )}

      <div className="lg:grid lg:grid-cols-2 lg:gap-6 lg:items-start">
        <div className="flex flex-col gap-4">
          <div className="flex flex-col gap-1">
            <label htmlFor={nameId} className="text-sm text-text-2">{t('Nombre')}</label>
            <input
              id={nameId}
              value={form.name}
              onChange={(e) => setForm((f) => ({ ...f, name: e.target.value }))}
              className="input"
            />
          </div>

          <div className="flex flex-col gap-2">
            <p className="text-sm text-text-2">{t('Ingredientes')}</p>
            {form.ingredients.map((ing, i) =>
              ing.isNew ? (
                <StagedIngredientCard
                  key={ing.food.id}
                  ing={ing}
                  onFood={(patch) => setIngredientFood(i, patch)}
                  onGrams={(v) => setIngredientGrams(i, v)}
                  onSave={() => saveIngredientNow(i)}
                  onRemove={() => removeIngredient(i)}
                  onSwapCatalog={(food, learn) => swapIngredientToCatalog(i, food, learn)}
                  onSwapUsda={(detail) => swapIngredientToUsda(i, detail)}
                />
              ) : (
                <div key={ing.rowId ?? ing.food.id} className="flex flex-col gap-2 rounded-xl bg-surface-2 border border-border px-3 py-2">
                  <div className="flex items-center gap-2">
                    <div className="flex-1 flex flex-col min-w-0">
                      <span className="truncate">{ing.food.name}</span>
                      {ing.procedencia && <span className="text-xs text-text-3">{ing.procedencia}</span>}
                    </div>
                    <button onClick={() => removeIngredient(i)} className="p-1 text-danger" aria-label={t('Quitar ingrediente')}>
                      <Trash2 size={16} />
                    </button>
                  </div>
                  <AmountField
                    grams={ing.grams ?? ''}
                    onGrams={(v) => setIngredientGrams(i, v)}
                    meta={ing.food}
                    recipeAmount
                  />
                </div>
              )
            )}

            <input
              value={query}
              onChange={(e) => setQuery(e.target.value)}
              placeholder={t('Añadir ingrediente…')}
              className="input"
            />
            {results.length > 0 && (
              <div className="rounded-xl bg-surface-2 border border-border overflow-hidden">
                {results.map((f) => (
                  <button key={f.id} onClick={() => addIngredient(f)} className="w-full text-left px-3 py-2 active:bg-surface-3">
                    {f.name}
                  </button>
                ))}
              </div>
            )}

            <details className="rounded-xl border border-border">
              <summary className="px-3 py-2 text-sm text-text-2 cursor-pointer select-none">{t('Pegar lista de ingredientes')}</summary>
              <div className="p-3 flex flex-col gap-2">
                <textarea
                  value={pasteText}
                  onChange={(e) => { setPasteText(e.target.value); setPastePending([]); setPasteMsg(''); }}
                  disabled={pasting}
                  placeholder={'200 g arroz\n15 ml aceite de oliva\npechuga de pollo, 120'}
                  rows={4}
                  className="w-full rounded-xl bg-surface-2 border border-border p-2 text-sm font-mono resize-y"
                />
                <button
                  type="button"
                  onClick={addPastedIngredients}
                  disabled={pasting || !pasteText.trim()}
                  className="min-h-[40px] rounded-xl border border-border text-text-2 press disabled:opacity-60"
                >
                  {t('Añadir del texto')}
                </button>
                {pasteMsg && <p className="text-xs text-text-3" role="status" style={{ margin: 0 }}>{pasteMsg}</p>}
                {pastePending.map((row, index) => (
                  <div key={index} className="flex flex-col gap-1 text-sm">
                    <p className="text-text-2">{row.line}</p>
                    <p className="text-xs text-warn">
                      {row.warnings.includes('ambiguo') ? t('Elige el alimento para esta línea.') :
                        row.warnings.includes('sin densidad') ? t('Falta densidad. Corrige la cantidad a gramos o elige un alimento con densidad.') :
                          t('Revisa el nombre y la cantidad de esta línea.')}
                    </p>
                    {row.warnings.includes('ambiguo') && row.matches.map((food) => (
                      <button type="button" key={food.id} onClick={() => choosePastedFood(index, food)} className="min-h-[44px] rounded-lg border border-border px-2 text-left text-text-2 press">
                        {food.name}{food.brand ? ` · ${food.brand}` : ''}
                      </button>
                    ))}
                  </div>
                ))}
              </div>
            </details>
          </div>

          <div className="flex flex-col gap-1">
            <label htmlFor={cookedWeightId} className="text-sm text-text-2">{t('Peso cocido')} ({units === 'us' ? 'oz' : 'g'})</label>
            <RecipeAmountInput
              id={cookedWeightId}
              grams={form.cooked_weight_g}
              unit={units === 'us' ? 'oz' : 'g'}
              onGrams={(grams) => setForm((f) => ({ ...f, cooked_weight_g: grams }))}
              className="min-h-[44px] rounded-xl bg-surface-2 border border-border px-3 text-text font-mono tabular-nums focus:outline-none focus:ring-2 focus:ring-accent"
            />
            <p className="text-xs text-text-3">{t('vacío = suma de ingredientes')}</p>
          </div>

          <PortionsEditor
            portions={form.portions || []}
            onChange={(portions) => setForm((f) => ({ ...f, portions }))}
            recipeAmount
          />

          {newFoods.length > 0 && (
            <p className="text-sm text-text-3" role="status">
              {t('%n alimento%s nuevo%s sin guardar — se crea%n2 al guardar la receta, o guárdalo con ⤓.')
                .replace('%n', newFoods.length)
                .replace(/%s/g, newFoods.length === 1 ? '' : 's')
                .replace('%n2', newFoods.length === 1 ? '' : 'n')}
            </p>
          )}
          {showAdjustButton && (
            <div className="flex flex-col gap-2">
              {massWarn && (
                <p className="text-sm text-warn" role="status">
                  ⚠ {t('La suma de ingredientes (%a) no cuadra con el total (%b).')
                    .replace('%a', fmtG(sumGrams)).replace('%b', fmtG(totalGNum))}
                </p>
              )}
              <button
                type="button"
                onClick={handleAdjustMass}
                className="self-start min-h-[44px] px-3 rounded-xl border border-border text-text-2 press"
              >
                {t('Ajustar ingredientes al total (×%n)').replace('%n', adjustFactor)}
              </button>
            </div>
          )}
          {kcalMismatch && (
            <p className="text-sm text-warn" role="status">
              ⚠ {t('Las kcal calculadas (%a) difieren de la estimación del platillo (%b) — revisa cantidades.')
                .replace('%a', calcKcalTotal).replace('%b', kcalTotalEstimate)}
            </p>
          )}
          {densityOutOfRange && (
            <p className="text-sm text-warn" role="status">
              ⚠ {t('Densidad calórica fuera de rango físico.')}
            </p>
          )}

          {/* <lg: expandable micro coverage below the compact macronutrients. */}
          {preview && (
            <div className="lg:hidden rounded-2xl bg-surface border border-border p-4">
              <p className="text-sm text-text-3 mb-2">{t('Preview por 100 g')}</p>
              <div className="grid grid-cols-4 gap-2 text-center">
                <PreviewStat label={t('Kcal')} value={preview.kcal} color="text-d-kcal" />
                <PreviewStat label={t('Prot')} value={preview.protein_g} color="text-d-prot" />
                <PreviewStat label={t('Carbs')} value={preview.carbs_g} color="text-d-carb" />
                <PreviewStat label={t('Grasa')} value={preview.fat_g} color="text-d-fat" />
              </div>
              <details className="mt-2">
                <summary className="min-h-[44px] py-3 cursor-pointer text-sm text-text-2">{t('Micros')}</summary>
                {previewMicroRows}
              </details>
            </div>
          )}
        </div>

        {/* lg+: sticky preview on the right, extended with visible/favorite micros. */}
        {preview && (
          <div className="hidden lg:block lg:sticky lg:top-6 rounded-2xl bg-surface border border-border p-4">
            <p className="text-sm text-text-3 mb-2">{t('Preview por 100 g')}</p>
            <div className="grid grid-cols-4 gap-2 text-center pb-3 border-b border-border">
              <PreviewStat label={t('Kcal')} value={preview.kcal} color="text-d-kcal" />
              <PreviewStat label={t('Prot')} value={preview.protein_g} color="text-d-prot" />
              <PreviewStat label={t('Carbs')} value={preview.carbs_g} color="text-d-carb" />
              <PreviewStat label={t('Grasa')} value={preview.fat_g} color="text-d-fat" />
            </div>
            {previewMicroRows}
          </div>
        )}
      </div>

      {confirmNew && newFoods.length > 0 && (
        <div className="rounded-2xl bg-surface-2 border border-border p-4 flex flex-col gap-3">
          <p className="text-sm text-text-2">
            {t('Se crearán %n alimento%s nuevo%s en tu catálogo:')
              .replace('%n', newFoods.length)
              .replace(/%s/g, newFoods.length === 1 ? '' : 's')}
          </p>
          <ul className="text-sm list-disc pl-5 flex flex-col gap-0.5">
            {newFoods.map((i, idx) => (
              <li key={idx}>{i.food.name}</li>
            ))}
          </ul>
          <div className="flex gap-2">
            <button
              type="button"
              onClick={handleSaveClick}
              disabled={saving}
              className="min-h-[44px] px-4 rounded-xl bg-accent-deep text-on-accent font-medium press"
            >
              {t('Confirmar y guardar')}
            </button>
            <button
              type="button"
              onClick={() => setConfirmNew(false)}
              className="min-h-[44px] px-4 rounded-xl border border-border text-text-2 press"
            >
              {t('Cancelar')}
            </button>
          </div>
        </div>
      )}

      {saveError && <p className="text-sm text-danger" role="status">{saveError}</p>}

      <button
        onClick={handleSaveClick}
        disabled={saving || !form.name || form.ingredients.length === 0}
        className="min-h-[44px] rounded-xl bg-accent-deep text-on-accent font-medium press disabled:opacity-50"
      >
        {t('Guardar')}
      </button>

      {onDelete && (
        <button
          onClick={onDelete}
          className="min-h-[44px] rounded-xl border border-danger text-danger font-medium press"
        >
          {t('Borrar')}
        </button>
      )}
    </fieldset>
  );
}

// Card for a new food (staged, isNew) from the AI flow: it stays in edit mode
// —name, kcal and per-100 g macros editable (fallback prefill)— until the user
// saves it with ⤓ (it becomes a compact row). USDA is searched and translated immediately
// on mount and offered as a swap; the catalog (manual match) takes priority over the AI.
function StagedIngredientCard({ ing, onFood, onGrams, onSave, onRemove, onSwapCatalog, onSwapUsda }) {
  useLang();
  const [query, setQuery] = useState('');
  const [results, setResults] = useState([]);
  const [fdcChips, setFdcChips] = useState([]);
  const [translated, setTranslated] = useState({}); // { [fdcId]: Spanish description }
  const [saving, setSaving] = useState(false);
  const { food } = ing;

  useEffect(() => {
    if (!query.trim()) {
      // Emptying the box clears the hits immediately; deferring it to the debounced search would leave the previous ones on screen for 250 ms.
      // eslint-disable-next-line react-hooks/set-state-in-effect
      setResults([]);
      return;
    }
    const t = setTimeout(async () => {
      const { data } = await supabase
        .from('foods')
        .select('id, name, kcal, protein_g, carbs_g, fat_g, micros, density_g_ml, portions, source')
        .ilike('name', `%${query.trim()}%`)
        .limit(8);
      // base catalog (usda) last, stable order
      setResults([...(data || [])].sort((a, b) => (a.source === 'usda') - (b.source === 'usda')));
    }, 250);
    return () => clearTimeout(t);
  }, [query]);

  // USDA immediately on mount: searches and translates without the user asking.
  useEffect(() => {
    if (!ing.usda_query || !FDC_AVAILABLE) return;
    let alive = true;
    searchFDC(ing.usda_query).then(async (chips) => {
      if (!alive) return;
      setFdcChips(chips);
      const entries = await Promise.all(chips.map(async (c) => [c.fdcId, await translateEnEs(c.description)]));
      if (alive) setTranslated(Object.fromEntries(entries));
    });
    return () => {
      alive = false;
    };
  }, [ing.usda_query]);

  async function handleUsdaPick(fdcId) {
    const detail = await fetchFDC(fdcId);
    if (detail) onSwapUsda(detail);
  }

  async function handleSave() {
    setSaving(true);
    await onSave();
    setSaving(false);
  }

  const num = (v) => (v === '' || v == null ? '' : v);
  const units = useUnits();
  const isUS = units === 'us';

  return (
    <div className="rounded-xl bg-surface-2 border border-warn p-3 flex flex-col gap-2">
      <div className="flex items-center gap-2">
        <input
          value={food.name}
          onChange={(e) => onFood({ name: e.target.value })}
          placeholder={t('Nombre del alimento')}
          className="flex-1 min-w-0 min-h-[44px] rounded-lg bg-surface-3 border border-border px-2 text-text text-sm focus:outline-none focus:ring-2 focus:ring-accent"
        />
        <RecipeAmountInput
          grams={ing.grams}
          unit={isUS ? 'oz' : 'g'}
          onGrams={onGrams}
          aria-label={isUS ? 'Oz' : t('Gramos')}
          placeholder={isUS ? 'oz' : 'g'}
          className="w-24 shrink-0 min-h-[44px] rounded-lg bg-surface-3 border border-border px-2 text-text font-mono tabular-nums focus:outline-none focus:ring-2 focus:ring-accent"
        />
        <button
          type="button"
          onClick={handleSave}
          disabled={saving || !food.name}
          className="p-1.5 text-text-2 hover:text-accent disabled:opacity-40"
          title={t('Guardar alimento')}
          aria-label={`${t('Guardar')} ${food.name}`}
        >
          <Save size={16} />
        </button>
        <button type="button" onClick={onRemove} className="p-1 text-danger" aria-label={`${t('Quitar')} ${food.name}`}>
          <X size={16} />
        </button>
      </div>

      <p className="text-xs text-text-3">{ing.procedencia || t('IA')} · {t('sin guardar')} · {t('valores por 100 g')}</p>
      <div className="grid grid-cols-2 gap-2 sm:grid-cols-4">
        {[
          ['kcal', t('Kcal')],
          ['protein_g', t('Prot')],
          ['carbs_g', t('Carbs')],
          ['fat_g', t('Grasa')],
        ].map(([key, label]) => (
          <label key={key} className="flex flex-col gap-0.5">
            <span className="text-[10px] text-text-3">{label}</span>
            <input
              type="number"
              inputMode="decimal"
              step="any"
              value={num(food[key])}
              onChange={(e) => onFood({ [key]: e.target.value })}
              placeholder="—"
              className="min-h-[44px] rounded-lg bg-surface-3 border border-border px-2 text-text font-mono tabular-nums text-sm focus:outline-none focus:ring-2 focus:ring-accent"
            />
          </label>
        ))}
      </div>

      <input
        value={query}
        onChange={(e) => setQuery(e.target.value)}
        placeholder={t('¿Ya está en tu catálogo? Búscalo…')}
        className="input text-sm"
      />
      {results.length > 0 && (
        <div className="rounded-xl bg-surface-3 border border-border overflow-hidden">
          {results.map((f) => (
            <button
              key={f.id}
              type="button"
              onClick={() => onSwapCatalog(f, true)}
              className="w-full text-left px-3 py-2 text-sm active:bg-surface-2"
            >
              {f.name}
            </button>
          ))}
        </div>
      )}

      {fdcChips.length > 0 && (
        <div className="flex flex-wrap gap-2 items-center">
          {fdcChips.map((c) => (
            <button
              key={c.fdcId}
              type="button"
              onClick={() => handleUsdaPick(c.fdcId)}
              className="text-xs min-h-[36px] px-3 rounded-full bg-surface-3 border border-border text-text-2 press"
            >
              USDA: {translated[c.fdcId] || c.description}
            </button>
          ))}
        </div>
      )}
    </div>
  );
}

function PreviewStat({ label, value, color }) {
  return (
    <div>
      <p className={`font-mono tabular-nums text-lg ${color}`}>{value}</p>
      <p className="text-xs text-text-3">{label}</p>
    </div>
  );
}
