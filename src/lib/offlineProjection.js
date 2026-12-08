import { computeRecipePer100g, entryNutrients } from './domain.js';

export const rowsOf = (value) => Array.isArray(value) ? value : value == null ? [] : [value];
const OPTIONS = new Set(['select', 'order', 'limit', 'offset', 'on_conflict', 'columns', 'arguments']);
export const readFilters = (params) => [...params].filter(([name]) => !OPTIONS.has(name));
export const filtersFrom = (params) => Object.fromEntries(readFilters(params));
const decoded = (value) => value.startsWith('"') && value.endsWith('"') ? value.slice(1, -1) : value;

export function matchesOfflineFilter(row, filters) {
  return (Array.isArray(filters) ? filters : Object.entries(filters)).every(([key, expression]) => {
    if (!Object.hasOwn(row, key)) return false;
    const value = row[key];
    const [, type, term] = /^(eq|neq|in|gt|gte|lt|lte|is|not\.is|ilike)\.(.*)$/s.exec(expression) || [];
    const text = typeof value === 'object' && value !== null ? JSON.stringify(value) : String(value);
    if (type === 'eq') return value !== null && decoded(term) === text;
    if (type === 'neq') return value !== null && decoded(term) !== text;
    if (type === 'in') return value !== null && term.slice(1, -1).split(',').map(decoded).includes(text);
    if (type === 'is') return term === 'null' ? value === null : text === term;
    if (type === 'not.is') return term === 'null' ? value !== null : text !== term;
    if (type === 'gt') return value !== null && text > term;
    if (type === 'gte') return value !== null && text >= term;
    if (type === 'lt') return value !== null && text < term;
    if (type === 'lte') return value !== null && text <= term;
    if (type === 'ilike') return value !== null && text.toLowerCase().includes(term.replace(/^%|%$/g, '').toLowerCase());
    return false;
  });
}

export function selectRows(rows, params, { paginate = true } = {}) {
  const columns = params.get('select');
  const order = params.get('order')?.split(',').map(value => value.split('.')) || [];
  const sorted = [...rows];
  if (order.length) sorted.sort((a, b) => {
    for (const [key, direction] of order) {
      if (a[key] === b[key]) continue;
      if (a[key] == null) return 1;
      if (b[key] == null) return -1;
      return (a[key] < b[key] ? -1 : 1) * (direction === 'desc' ? -1 : 1);
    }
    return 0;
  });
  const offset = Number(params.get('offset') || 0);
  const limit = params.has('limit') ? Number(params.get('limit')) : Infinity;
  const visible = paginate ? sorted.slice(offset, offset + limit) : sorted;
  if (!columns || columns === '*' || /[():]/.test(columns)) return visible;
  const keys = columns.split(',');
  return visible.map(row => Object.fromEntries(keys.filter(key => Object.hasOwn(row, key)).map(key => [key, row[key]])));
}

export function tableChanges(op, result) {
  const { p_kind: kind, p_resource: resource, p_body: body, p_filter: filter, p_on_conflict: conflict } = op.mutation;
  if (kind === 'rpc') return op.effects || [];
  return [{ resource, filter, kind, baseline: op.baseline, keys: (conflict || 'id').split(','),
    body: resource === 'targets' && kind === 'update' && !result ? { ...body, _revision: `offline:${op.id}` } : body, result }];
}

function same(row, other, keys) {
  return keys.every(key => Object.hasOwn(row, key) && Object.hasOwn(other, key) && row[key] === other[key]);
}

function apply(rows, effect, filters) {
  const { kind, filter = {}, body, keys = ['id'], result } = effect;
  if (kind === 'delete') return rows.filter(row => !matchesOfflineFilter(row, filter));
  const rowsWithIds = rowsOf(result ?? body);
  if (kind === 'update') {
    const updated = rows.flatMap(row => {
      const exact = rowsOf(result).find(candidate => same(row, candidate, ['id']));
      if (!exact && !matchesOfflineFilter(row, filter)) return [row];
      const next = { ...row, ...(exact || body) };
      const eligible = filters.every(([key]) => Object.hasOwn(next, key));
      return !eligible || matchesOfflineFilter(next, filters) ? [next] : [];
    });
    // An archive reversal or a changed name can bring a row into a query that previously excluded it.
    for (const row of rowsOf(result ?? effect.baseline).map(row => ({ ...row, ...body }))) {
      if (matchesOfflineFilter(row, filters) && !updated.some(candidate => same(row, candidate, ['id']))) updated.push(row);
    }
    return updated;
  }
  let updated = [...rows];
  for (const row of rowsWithIds) {
    const old = updated.find(candidate => same(candidate, row, keys));
    updated = updated.filter(candidate => candidate !== old);
    const next = { ...old, ...row };
    if (effect.mergeMetrics) {
      next.metrics = { ...old?.metrics, ...row.metrics };
      next.note = row.note ?? old?.note ?? null;
      next.photo_paths = old?.photo_paths ?? [];
    }
    if (kind === 'upsert' && old?.id && !effect.replaceId) next.id = old.id;
    if (matchesOfflineFilter(next, filters)) updated.push(next);
  }
  return updated;
}

export function bodyCaptureEffect(row, { confirmed = false } = {}) {
  return { kind: 'upsert', resource: 'body_metrics', body: row, keys: ['day'],
    mergeMetrics: !confirmed, replaceId: confirmed };
}

// A subsequent edit was composed against a partial projected row. Transfer its
// exact field changes onto the acknowledged row without clearing unseen data.
export function rebaseBodyCapture(candidate, provisionalId, actual) {
  const prior = candidate.mutation;
  if (candidate.attempted || prior.p_resource !== 'body_metrics' || prior.p_filter.id !== `eq.${provisionalId}` || !prior.p_expected?.metrics) {
    return { candidate, actual };
  }
  const before = prior.p_expected;
  const desired = prior.p_kind === 'delete' ? { metrics: {}, note: null } : prior.p_body;
  const metrics = { ...actual.metrics };
  let conflict = false;
  const wanted = desired.metrics ?? before.metrics;
  for (const key of new Set([...Object.keys(before.metrics), ...Object.keys(wanted)])) {
    if (wanted[key] === before.metrics[key]) continue;
    if (metrics[key] !== before.metrics[key] && metrics[key] !== wanted[key]) conflict = true;
    if (Object.hasOwn(wanted, key)) metrics[key] = wanted[key];
    else delete metrics[key];
  }
  const noteChanged = Object.hasOwn(desired, 'note') && desired.note !== before.note;
  if (noteChanged && actual.note !== before.note && actual.note !== desired.note) conflict = true;
  const note = noteChanged ? desired.note : actual.note;
  const deleting = prior.p_kind === 'delete' && !Object.keys(metrics).length && !note && !actual.photo_paths?.length;
  const mutation = {
    ...prior, p_filter: { ...prior.p_filter, id: `eq.${actual.id}` }, p_kind: deleting ? 'delete' : 'update',
    p_body: deleting ? null : { metrics, note },
    p_expected: conflict ? before : { metrics: actual.metrics, note: actual.note, ...(deleting ? { photo_paths: actual.photo_paths } : {}) },
  };
  const projected = { ...actual, metrics, note };
  return { candidate: { ...candidate, mutation, baseline: [actual], localResult: [deleting ? actual : projected] }, actual: projected };
}

export function getProjection(base, resource, params, operations) {
  const effects = operations.flatMap(op => tableChanges(op, op.result));
  if (resource === 'recipe_edit_snapshot') {
    let snapshot = base;
    for (const op of operations) {
      const id = JSON.parse(params.get('arguments')).p_recipe_id;
      const next = op.recipeSnapshot;
      if (next?.recipe?.id === id) snapshot = op.confirmation?.recipe ?? next;
      if (op.mutation.p_resource === 'delete_recipe_with_snapshot' && op.mutation.p_body.p_recipe_id === id) snapshot = null;
    }
    return snapshot;
  }
  if (resource === 'prefs') {
    const patches = operations.filter(op => op.mutation.p_resource === 'merge_prefs').map(op => op.mutation.p_body.patch);
    if (!patches.length) return base;
    const found = rowsOf(base)[0];
    return [{ ...found, data: Object.assign({}, found?.data, ...patches) }];
  }
  const effectiveResource = ['target_edit_rows', 'targets_wizard_snapshot'].includes(resource) ? 'targets' : resource;
  const filters = readFilters(params);
  let rows = rowsOf(base);
  if (resource === 'targets_wizard_snapshot') rows = rows.map(row => ({ ...row, _revision: row.revision }));
  for (const effect of effects) {
    if (effect.resource === effectiveResource) rows = apply(rows, effect, filters);
  }
  if (resource === 'targets_wizard_snapshot') return rows.map(row => ({ ...row, revision: row._revision }));
  // Ranged reads already arrived paginated. Do not offset the same base twice.
  return selectRows(rows, params, { paginate: !params.has('offset') });
}

export function insertedEntryRows(entries, foods, recipes, labels) {
  return entries.flatMap(entry => {
    const meta = entry.food_id ? foods.find(row => row.id === entry.food_id) : recipes.find(row => row.id === entry.recipe_id);
    return [{ ...entryNutrients(entry, meta, {
      item: meta?.name, brand: meta?.brand ?? null,
      meal: labels.find(row => row.id === entry.meal_label_id)?.name ?? null,
    }), sort_order: entry.sort_order }];
  });
}

export function recipeEffects(op, owner, foods = []) {
  const { p_resource: resource, p_body: args } = op.mutation;
  if (resource === 'delete_recipe_with_snapshot') return ['recipes', 'recipe_per_100g'].map(name => ({
    kind: 'delete', resource: name, filter: { [name === 'recipes' ? 'id' : 'recipe_id']: `eq.${args.p_recipe_id}` },
  }));
  const snapshot = op.recipeSnapshot;
  if (!snapshot) return [];
  const { recipe, items } = snapshot;
  const ingredients = items.map(item => ({ food: item.foods || foods.find(food => food.id === item.food_id), grams: item.grams }));
  const effects = [{ kind: 'upsert', resource: 'recipes', body: recipe }];
  if (ingredients.length && ingredients.every(item => item.food)) effects.push({
    kind: 'upsert', resource: 'recipe_per_100g', keys: ['recipe_id'],
    body: { recipe_id: recipe.id, ...computeRecipePer100g(ingredients, recipe.cooked_weight_g) },
  });
  if (args.p_new_foods?.length) effects.push({ kind: 'upsert', resource: 'foods', body: args.p_new_foods.map(row => ({ ...row, owner })) });
  return effects;
}

export function targetEffects(op, rows, owner) {
  const { p_resource: resource, p_body: args } = op.mutation;
  if (resource === 'delete_target_override') return [{ kind: 'delete', resource: 'targets', filter: { id: `eq.${args.p_id}` } }];
  const base = { owner, day: null, dow: null, micros: {}, bounds: {}, rules: {} };
  const revision = `offline:${op.id}`;
  const phase = (patches, date) => patches.map(row => ({ ...base, ...row,
    id: row.id ?? rows.find(old => old.valid_from === date && old.dow === row.dow)?.id ?? crypto.randomUUID(), _revision: revision }));
  const override = (row, existing) => ({ ...base, ...existing, ...row,
    id: existing?.id ?? row.id ?? crypto.randomUUID(), _revision: revision });
  const insert = (body, keys) => ({ kind: 'upsert', resource: 'targets', body, keys });
  if (resource === 'restore_target_override') return [insert({ ...JSON.parse(args.p_snapshot), _revision: revision })];
  if (resource === 'save_target_override_checked') return [insert(override(args.p_row, rows.find(row => row.id === args.p_expected?.id)))];
  if (resource === 'save_targets_wizard') return [
    insert(phase(args.p_phase, args.p_valid_from), ['dow', 'valid_from']),
    insert(args.p_exceptions.map(row => override(row, rows.find(old => old.day === row.day))), ['day']),
  ];
  if (resource === 'save_target_phase_checked') return [
    ...(args.p_old_valid_from && args.p_old_valid_from !== args.p_new_valid_from ? [{
      kind: 'delete', resource: 'targets', filter: { valid_from: `eq.${args.p_old_valid_from}`, dow: 'not.is.null' },
    }] : []),
    insert(phase(args.p_rows, args.p_new_valid_from), ['dow', 'valid_from']),
  ];
  return [];
}
