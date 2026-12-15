// src/lib/mcp.js — PURE logic for the remote MCP server (api/mcp.js imports it).
// No supabase or I/O here: validators, warnings, fork/update decision, and the
// recipe response. Reuses domain.js — the same criteria as the UI (FoodForm/Recipes).
import {
  MICROS,
  BODY_METRICS,
  BODY_METRIC_MAX,
  kcalFromMacros,
  kcalSuspicious,
  macrosImplausible,
  componentsInconsistent,
  computeRecipePer100g,
  cleanBounds,
} from './domain.js';

export const MICRO_KEYS = new Set(MICROS.map((m) => m.key));
export const BODY_METRIC_KEYS = new Set(BODY_METRICS.map((m) => m.key));

export const MCP_CAPABILITIES = [
  'Leer tu bitácora, metas, medidas (incluidas notas) y catálogo',
  'Registrar y borrar consumos',
  'Crear y editar alimentos, y crear recetas',
  'Fijar mín/máx de una fase completa o de un día',
  'Registrar medidas',
];

export function acceptMcpClaims(payload) {
  if (!payload || payload.is_anonymous === true || typeof payload.client_id !== 'string' || !payload.client_id) return null;
  return typeof payload.sub === 'string' && payload.sub ? payload.sub : null;
}

function normalizeMealLabel(name) {
  return name.normalize('NFD').replace(/\p{M}/gu, '')
    .toLowerCase().replace(/[^\p{L}\p{N}]/gu, '');
}

export function equivalentMealLabels(labels, name) {
  const key = normalizeMealLabel(name);
  return labels.filter((label) => label.name === name || (key && normalizeMealLabel(label.name) === key));
}

export function assertMealLabelCreationRequest(name, request) {
  // Accept a direct, standalone command with the full name. Quoting the
  // whole command or adding a condition requires a separate explicit request.
  const spanish = /^(?:por favor,?\s+)?(?:crea|crear|agrega|añade)\s+(?:(?:la|una)\s+)?(?:nueva\s+)?(?:secci[oó]n|etiqueta)(?:\s+nueva)?(?:\s+(?:llamada|con nombre))?\s+(.+)$/iu;
  const english = /^(?:please\s+)?(?:create|add)\s+(?:(?:a|the)\s+)?(?:new\s+)?(?:meal\s+)?(?:section|label)(?:\s+(?:called|named))?\s+(.+)$/iu;
  const command = request.trim().normalize('NFC');
  const target = (command.match(spanish) ?? command.match(english))?.[1].toLowerCase();
  const fullName = name.normalize('NFC').toLowerCase();
  const validTargets = [fullName, `"${fullName}"`, `“${fullName}”`, `«${fullName}»`, `'${fullName}'`];
  if (fullName && (validTargets.includes(target) || validTargets.includes(target?.replace(/[.!]$/u, '')))) return;
  throw new Error('Pide al usuario una orden explícita con el nombre completo. Por ejemplo: «Crea la sección “Merienda”».');
}

export function resolveMealLabel(labels, input) {
  if (!input?.trim()) return null;
  const exact = labels.find(({ name }) => name === input);
  if (exact) return exact.name;

  const matches = equivalentMealLabels(labels, input);
  if (matches.length === 1) return matches[0].name;
  const valid = labels.map(({ name }) => name).join(', ') || 'ninguna';
  if (matches.length > 1) {
    throw new Error(`Sección "${input}" es ambigua. Candidatas: ${matches.map(({ name }) => name).join(', ')}. Usa una de: ${valid}.`);
  }
  throw new Error(`Sección "${input}" no existe. Usa una de: ${valid}.`);
}

// HARD validation: micro keys outside MICROS, and negative values, block the save.
export function assertValidMicros(micros) {
  if (!micros) return;
  const bad = Object.keys(micros).filter((k) => !MICRO_KEYS.has(k));
  if (bad.length) {
    throw new Error(
      `Claves de micro inválidas: ${bad.join(', ')}. Válidas: ${[...MICRO_KEYS].join(', ')}`
    );
  }
  assertNonNegative(micros);
}

// HARD validation: finite numbers ≥ 0 (null/undefined = absent field, allowed).
export function assertNonNegative(fields) {
  for (const [k, v] of Object.entries(fields)) {
    if (v == null) continue;
    if (!Number.isFinite(v) || v < 0) throw new Error(`${k} debe ser un número finito ≥ 0`);
  }
}

// HARD validation of portions: [{name: string, grams: number > 0}].
export function assertValidPortions(portions) {
  if (portions == null) return;
  if (!Array.isArray(portions)) throw new Error('portions debe ser un array [{name, grams}]');
  for (const p of portions) {
    if (typeof p?.name !== 'string' || !p.name || !(Number(p.grams) > 0)) {
      throw new Error('cada elemento de portions requiere {name: string, grams: number > 0}');
    }
  }
}

// HARD validation of body measurements: EXACT keys from BODY_METRICS and finite
// numeric values ≥ 0 (same policy as micros: free-form keys are rejected).
export function assertValidBodyMetrics(metrics) {
  if (!metrics || typeof metrics !== 'object' || Array.isArray(metrics) || !Object.keys(metrics).length) {
    throw new Error('metrics debe ser un objeto no vacío {clave: número}');
  }
  const bad = Object.keys(metrics).filter((k) => !BODY_METRIC_KEYS.has(k));
  if (bad.length) {
    throw new Error(`Claves de medida inválidas: ${bad.join(', ')}. Válidas: ${[...BODY_METRIC_KEYS].join(', ')}`);
  }
  assertNonNegative(metrics);
}

// SOFT warning: values above the physiological ceiling (BODY_METRIC_MAX) — does not block.
export function bodyMetricWarnings(metrics) {
  return Object.entries(metrics)
    .filter(([k, v]) => BODY_METRIC_MAX[k] != null && v > BODY_METRIC_MAX[k])
    .map(([k, v]) => `${k}: ${v} supera la cota fisiológica (${BODY_METRIC_MAX[k]}) — revisa unidades.`);
}

export const ATWATER_FORMULA = '4·protein_g + 4·carbs_g + 9·fat_g + 7·alcohol_g − 2·fibra_g − 1.6·polioles (g)';

// SOFT warnings — same criteria as FoodForm (Foods.jsx): they never block the save.
export function buildWarnings(food) {
  const warnings = [];
  if (kcalSuspicious(food)) {
    const calculated = kcalFromMacros(food);
    let warning = `Las kcal declaradas no cuadran con los macros (Atwater): ${food.kcal} kcal declaradas, ${calculated} kcal calculadas por 100 g. Fórmula: ${ATWATER_FORMULA}.`;
    if (food.micros?.alcohol_g == null) {
      // Use the unrounded energy gap so rounding the display doesn't skew the hint.
      const difference = food.kcal - kcalFromMacros(food, { round: false });
      if (difference > 0) warning += ` Si es bebida alcohólica, agrega micros.alcohol_g ≈ ${(difference / 7).toFixed(1)} g por 100 g.`;
    }
    warnings.push(warning);
  }
  if (macrosImplausible(food)) warnings.push('Valores inusualmente altos para 100 g.');
  const inconsistent = componentsInconsistent(food);
  if (inconsistent) warnings.push(`Componente inconsistente: ${inconsistent}.`);
  return warnings;
}

// Default kcal when it arrives absent/empty while creating a food.
export function resolveKcal(food) {
  return food.kcal != null && food.kcal !== '' ? Number(food.kcal) : kcalFromMacros(food);
}

// update_food: decides fork vs update. 'fork' if the food is not the user's own
// (owner !== uid, including the base catalog's NULL owner — migration 015). If it is
// the user's own: 'update-portions' when the ONLY touched field is portions (source
// does not change), or 'update' in any other case (source becomes 'ia_personal').
export function decideUpdatePath(ownerOfFood, uid, changedFields) {
  if (ownerOfFood !== uid) return 'fork';
  const onlyPortions = changedFields.length > 0 && changedFields.every((f) => f === 'portions');
  return onlyPortions ? 'update-portions' : 'update';
}

// create_recipe: values per 100 g + warnings. Same formula as the SQL view
// recipe_per_100g (computeRecipePer100g replicates it) — if one changes, change the other.
export function recipeResponse(items, cookedWeightG) {
  const per100g = computeRecipePer100g(items, cookedWeightG);
  if (!per100g) throw new Error('cooked_weight_g o items inválidos (peso resultante <= 0)');
  return { ...per100g, warnings: buildWarnings(per100g) };
}

// —— set_target_bounds ————————————————————————————————————————————————
// Patch semantics over targets.bounds: each key sent replaces that nutrient's
// bound; `null` (or an object with both sides null) removes it; keys not sent are
// untouched. Keys: kcal/protein_g/carbs_g/fat_g or MICROS. Returns the merged,
// cleaned bounds (cleanBounds raises the sodium minimum to the operational floor).
export const BOUND_KEYS = new Set(['kcal', 'protein_g', 'carbs_g', 'fat_g', ...MICRO_KEYS]);
export function mergeBounds(existing, patch) {
  const bad = Object.keys(patch || {}).filter((k) => !BOUND_KEYS.has(k));
  if (bad.length) throw new Error(`Claves de nutriente inválidas: ${bad.join(', ')}. Válidas: kcal, protein_g, carbs_g, fat_g y las claves de MICROS.`);
  const out = { ...(existing || {}) };
  for (const [k, b] of Object.entries(patch || {})) {
    if (b == null || (b.min == null && b.max == null)) {
      delete out[k];
      continue;
    }
    if ((b.min != null && b.min < 0) || (b.max != null && b.max < 0)) throw new Error(`${k}: mín/máx no pueden ser negativos.`);
    if (b.min != null && b.max != null && b.min > b.max) throw new Error(`${k}: mín (${b.min}) > máx (${b.max}).`);
    out[k] = b;
  }
  return cleanBounds(out);
}
