// api/mcp.js — Nutrimetry remote MCP server (Streamable HTTP, stateless).
// Transport + auth (Supabase Auth JWT via JWKS) + Supabase calls with RLS
// as the ONLY authorization filter (never service_role). The pure logic (validators,
// warnings, fork/update, recipe computation) lives in src/lib/mcp.js.
import { McpServer } from '@modelcontextprotocol/sdk/server/mcp.js';
import { StreamableHTTPServerTransport } from '@modelcontextprotocol/sdk/server/streamableHttp.js';
import { createClient } from '@supabase/supabase-js';
import { createRemoteJWKSet, jwtVerify } from 'jose';
import { z } from 'zod';
import { BODY_METRICS, MICROS, groupRecipeIngredients, microCoverage, potentialDuplicateEntryIds, targetResolution, waterSummary } from '../src/lib/domain.js';
import {
  ATWATER_FORMULA,
  BOUND_KEYS,
  acceptMcpClaims,
  assertMealLabelCreationRequest,
  assertValidMicros,
  assertNonNegative,
  assertValidPortions,
  assertValidBodyMetrics,
  bodyMetricWarnings,
  buildWarnings,
  equivalentMealLabels,
  resolveKcal,
  resolveMealLabel,
  decideUpdatePath,
  mergeBounds,
} from '../src/lib/mcp.js';

// Older clients omit the zone. Keep their original default and let travelers
// supply a local IANA zone. Atomic writes resolve the date after receipt lookup.
const todayLocal = (timeZone = 'America/Mexico_City') =>
  new Date().toLocaleDateString('en-CA', { timeZone });
const localDate = {
  day: z.string().optional().describe('AAAA-MM-DD, default hoy'),
  time_zone: z.string().refine(zone => {
    try { return !/^[+-]/.test(zone) && Boolean(todayLocal(zone)); }
    catch { return false; }
  }, 'Zona IANA inválida').optional().describe('IANA, ej. America/Cancun'),
};

const SUPABASE_URL = process.env.VITE_SUPABASE_URL;
const ANON_KEY = process.env.VITE_SUPABASE_ANON_KEY;
const ISSUER = `${SUPABASE_URL}/auth/v1`;
const RESOURCE_METADATA_URL = 'https://nutri.vryahn.com/.well-known/oauth-protected-resource';

const JWKS = createRemoteJWKSet(new URL(`${ISSUER}/.well-known/jwks.json`));

// Supabase does not support per-resource audiences. OAuth and login JWTs share
// aud=authenticated, so require client_id to filter out ordinary session tokens.
async function verifyToken(authHeader) {
  if (!authHeader?.startsWith('Bearer ')) return null;
  try {
    const { payload } = await jwtVerify(authHeader.slice(7), JWKS, {
      issuer: ISSUER,
      audience: 'authenticated',
      algorithms: ['ES256'],
    });
    return acceptMcpClaims(payload);
  } catch {
    return null;
  }
}

function toolResult(summary, structured) {
  return {
    content: [{ type: 'text', text: `${summary}\n${JSON.stringify(structured)}` }],
    structuredContent: structured,
  };
}

const portionSchema = z.object({ name: z.string().min(1), grams: z.number().positive() });
function partialKeySchema(keys, valueSchema, invalidLabel) {
  const valid = keys.join(', ');
  return z.partialRecord(z.enum(keys), valueSchema, {
    error: (issue) => issue.code === 'unrecognized_keys'
      ? `${invalidLabel}: ${issue.keys.join(', ')}. Válidas: ${valid}`
      : undefined,
  });
}

const microsSchema = partialKeySchema(
  MICROS.map(({ key }) => key), z.number(), 'Claves de micro inválidas',
).describe('Micros por 100 g; unidades en las claves.');
const metricsSchema = partialKeySchema(
  BODY_METRICS.map(({ key }) => key), z.number(), 'Claves de medida inválidas',
).describe('Medidas: unidades en las claves. sueno_corto: horas (umbral); grasa_visceral: nivel.');
const boundSchema = z.object({ min: z.number().nullable().optional(), max: z.number().nullable().optional() }).nullable();
const boundsSchema = partialKeySchema(
  [...BOUND_KEYS], boundSchema, 'Claves de nutriente inválidas',
).describe('Parche por nutriente: {min?, max?}; null quita el límite.');
const operationIdSchema = z.string().uuid().optional().describe(
  'UUID por escritura. Si la reintentas, reutiliza el mismo UUID y los mismos argumentos. Usa otro UUID para una escritura nueva.',
);
const kcalDescription = `Energía por 100 g. Atwater: ${ATWATER_FORMULA}. Cuando no hay un total positivo de polioles, se suman los polioles individuales.`;

// ── Supabase calls (I/O). Validation/decision logic lives in src/lib/mcp.js. ──

async function searchCatalog(supabase, uid, query, limit) {
  const like = `%${query}%`;
  const [{ data: foods, error: foodsErr }, { data: recipes, error: recipesErr }] = await Promise.all([
    supabase
      .from('foods')
      .select('id,name,brand,kcal,protein_g,carbs_g,fat_g,portions,density_g_ml,source,owner')
      .or(`name.ilike.${like},brand.ilike.${like}`)
      .limit(limit),
    supabase.from('recipes').select('id,name,portions,source,owner').ilike('name', like).limit(limit),
  ]);
  if (foodsErr) throw new Error(foodsErr.message);
  if (recipesErr) throw new Error(recipesErr.message);

  let nutrientsByRecipe = {};
  if (recipes.length) {
    const { data, error } = await supabase
      .from('recipe_per_100g')
      .select('recipe_id,kcal,protein_g,carbs_g,fat_g')
      .in('recipe_id', recipes.map((r) => r.id));
    if (error) throw new Error(error.message);
    nutrientsByRecipe = Object.fromEntries(data.map((n) => [n.recipe_id, n]));
  }

  const items = [
    ...foods.map((f) => ({
      type: 'food',
      id: f.id,
      name: f.name,
      brand: f.brand,
      kcal: f.kcal,
      protein_g: f.protein_g,
      carbs_g: f.carbs_g,
      fat_g: f.fat_g,
      portions: f.portions,
      density_g_ml: f.density_g_ml,
      source: f.source,
      is_mine: f.owner === uid,
    })),
    ...recipes.map((r) => {
      const n = nutrientsByRecipe[r.id] || {};
      return {
        type: 'recipe',
        id: r.id,
        name: r.name,
        brand: null,
        kcal: n.kcal ?? null,
        protein_g: n.protein_g ?? null,
        carbs_g: n.carbs_g ?? null,
        fat_g: n.fat_g ?? null,
        portions: r.portions,
        density_g_ml: null,
        source: r.source,
        is_mine: r.owner === uid,
      };
    }),
  ];
  return items.slice(0, limit);
}

async function write(supabase, tool, payload, operationId) {
  const { data, error } = await supabase.rpc('mcp_write', {
    p_tool: tool,
    p_payload: payload,
    ...(operationId ? { p_id: operationId } : {}),
  });
  if (error) throw new Error(error.message);
  return data;
}

async function readMealLabels(supabase) {
  const { data, error } = await supabase.from('meal_labels')
    .select('name').is('archived_at', null).order('sort_order');
  if (error) throw new Error('No se pudieron consultar las secciones. Vuelve a intentarlo.');
  return data;
}

async function logEntry(supabase, { operation_id, ...entry }) {
  if (!entry.food_id && !entry.recipe_id && !entry.item) {
    throw new Error('se requiere food_id, recipe_id o item');
  }
  if (entry.label?.trim()) {
    // Replay against the original spelling even after a rename or archive.
    // mcp_write still verifies the entire payload before returning the receipt.
    const { data: saved, error } = operation_id
      ? await supabase.from('mcp_entry_labels').select('name').eq('id', operation_id).maybeSingle()
      : {};
    if (error) throw new Error('No se pudo comprobar el registro anterior. Reintenta con el mismo operation_id.');
    entry.label = resolveMealLabel(saved ? [saved] : await readMealLabels(supabase), entry.label);
  } else if (entry.label !== undefined) entry.label = null;
  return write(supabase, 'log_entry', entry, operation_id);
}

async function createMealLabel(supabase, { name, user_request }) {
  assertMealLabelCreationRequest(name, user_request);
  const labels = await readMealLabels(supabase);
  const equivalent = equivalentMealLabels(labels, name);
  if (equivalent.length) {
    throw new Error(`Ya existe una sección activa con ese nombre o uno equivalente: ${equivalent.map((label) => label.name).join(', ')}.`);
  }
  try {
    return await write(supabase, 'create_meal_label', { name });
  } catch {
    throw new Error('No se pudo crear la sección. Consulta las secciones en Nutri antes de volver a intentarlo.');
  }
}

async function deleteEntry(supabase, entryId) {
  const { data, error } = await supabase.from('entries').delete().eq('id', entryId).select('id');
  if (error) throw new Error(error.message);
  return { deleted: data.length > 0, entry_id: entryId };
}

async function readDayEntries(supabase, day) {
  const entries = [];
  const pageSize = 1000;
  while (true) {
    const { data, error } = await supabase.from('entry_nutrients')
      .select('id,day,item,meal,meal_label_id,food_id,recipe_id,grams,kcal,protein_g,carbs_g,fat_g,micros,micros_complete,created_at')
      .eq('day', day).order('created_at').order('id').range(entries.length, entries.length + pageSize - 1);
    if (error) throw new Error(error.message);
    entries.push(...data);
    if (data.length < pageSize) return entries;
  }
}

async function getDay(supabase, { day, time_zone }) {
  const d = day || todayLocal(time_zone);
  const [{ data: totals, error: totalsError }, { data: prefs, error: prefsError }, entries, mealLabels] = await Promise.all([
    supabase.from('daily_totals').select('*').eq('day', d).maybeSingle(),
    supabase.from('prefs').select('water_food_id:data->>water_food_id').maybeSingle(),
    readDayEntries(supabase, d),
    readMealLabels(supabase),
  ]);
  if (totalsError) throw new Error(totalsError.message);
  if (prefsError) throw new Error(prefsError.message);
  const { plainMl, totalMl, totalCoverage } = waterSummary(entries, totals ? [totals] : [], prefs?.water_food_id);
  const labels = mealLabels.map(({ name }) => name);
  const water = { plain_ml: plainMl, total_ml: totalMl, total_coverage: totalCoverage };
  if (!totals && !entries.length) {
    return { day: d, logged: false, labels, water, message: `Sin registros para ${d}.` };
  }
  const possible = potentialDuplicateEntryIds(entries, prefs?.water_food_id);
  return { day: d, logged: true, totals: totals || null, entries, labels, water,
    micro_coverage: Object.fromEntries(MICROS.map(({ key }) => [key, microCoverage(totals, key)])),
    possible_duplicate_ids: [...possible] };
}

async function getTargets(supabase, { day, time_zone }) {
  const d = day || todayLocal(time_zone);
  const { data: targets, error } = await supabase.from('targets').select('*');
  if (error) throw new Error(error.message);
  const { target: resolved, expiredUntil } = targetResolution(targets || [], d);
  if (expiredUntil) return { day: d, resolved: null, expired_until: expiredUntil, message: `Referencia vencida. Último día de vigencia ${expiredUntil}.` };
  if (!resolved) return { day: d, resolved: null, message: `Sin objetivo que aplique al ${d}.` };
  return { day: d, resolved };
}

async function setTargetBounds(supabase, { day, time_zone, bounds, operation_id }) {
  // Validate and normalize the supplied nutrients without reading or rewriting
  // existing bounds. Retain explicit removals for the database patch.
  const normalized = mergeBounds({}, bounds);
  const patch = Object.fromEntries(Object.keys(bounds).map((key) => [key, normalized[key] ?? null]));
  return write(supabase, 'set_target_bounds', { day, time_zone, bounds: patch }, operation_id);
}

async function createFood(supabase, uid, input) {
  assertValidMicros(input.micros);
  assertNonNegative({
    kcal: input.kcal,
    protein_g: input.protein_g,
    carbs_g: input.carbs_g,
    fat_g: input.fat_g,
    density_g_ml: input.density_g_ml,
  });
  assertValidPortions(input.portions);

  const draft = {
    protein_g: input.protein_g,
    carbs_g: input.carbs_g,
    fat_g: input.fat_g,
    micros: input.micros || {},
  };
  const food = {
    name: input.name,
    brand: input.brand ?? null,
    kcal: resolveKcal({ kcal: input.kcal, ...draft }),
    ...draft,
    portions: input.portions || [],
    density_g_ml: input.density_g_ml ?? null,
  };
  const warnings = buildWarnings(food);

  const { data, error } = await supabase
    .from('foods')
    .insert({ ...food, owner: uid, source: 'ia_personal' })
    .select()
    .single();
  if (error) throw new Error(error.message);
  return { ...data, warnings };
}

async function createRecipe(supabase, { operation_id, name, cooked_weight_g, items, portions }) {
  assertValidPortions(portions);
  const grouped = groupRecipeIngredients(items.map(({ food_id, grams }) => ({ food: { id: food_id }, grams })));
  const recipe = await write(supabase, 'create_recipe', {
    name,
    cooked_weight_g,
    items: grouped.map(({ food, grams }) => ({ food_id: food.id, grams })),
    portions: portions || [],
  }, operation_id);
  return { ...recipe, warnings: buildWarnings(recipe) };
}

async function updateFood(supabase, uid, foodId, patch) {
  const { data: existing, error: getErr } = await supabase.from('foods').select('*').eq('id', foodId).maybeSingle();
  if (getErr) throw new Error(getErr.message);
  if (!existing) throw new Error('food no encontrado');

  if (patch.micros !== undefined) assertValidMicros(patch.micros);
  assertNonNegative({
    kcal: patch.kcal,
    protein_g: patch.protein_g,
    carbs_g: patch.carbs_g,
    fat_g: patch.fat_g,
    density_g_ml: patch.density_g_ml,
  });
  if (patch.portions !== undefined) assertValidPortions(patch.portions);

  const merged = {
    name: patch.name ?? existing.name,
    brand: patch.brand !== undefined ? patch.brand : existing.brand,
    kcal: patch.kcal !== undefined ? Number(patch.kcal) : existing.kcal,
    protein_g: patch.protein_g ?? existing.protein_g,
    carbs_g: patch.carbs_g ?? existing.carbs_g,
    fat_g: patch.fat_g ?? existing.fat_g,
    micros: patch.micros ?? existing.micros,
    portions: patch.portions ?? existing.portions,
    density_g_ml: patch.density_g_ml !== undefined ? patch.density_g_ml : existing.density_g_ml,
  };
  const warnings = buildWarnings(merged);
  const changedFields = Object.keys(patch).filter((k) => patch[k] !== undefined);
  const path = decideUpdatePath(existing.owner, uid, changedFields);

  if (path === 'fork') {
    const { data, error } = await supabase
      .from('foods')
      .insert({ ...merged, owner: uid, source: 'ia_personal', reviewed_at: null })
      .select()
      .single();
    if (error) throw new Error(error.message);
    return { forked: true, ...data, warnings };
  }

  const updatePayload = { ...merged, reviewed_at: null };
  if (path === 'update') updatePayload.source = 'ia_personal';
  const { data, error } = await supabase.from('foods').update(updatePayload).eq('id', foodId).select().single();
  if (error) throw new Error(error.message);
  return { forked: false, ...data, warnings };
}

async function logMeasurement(supabase, { operation_id, ...measurement }) {
  const { metrics, expected_metrics } = measurement;
  assertValidBodyMetrics(metrics);
  if (expected_metrics && Object.keys(expected_metrics).length) assertValidBodyMetrics(expected_metrics);
  const result = await write(supabase, 'log_measurement', measurement, operation_id);
  return { ...result, warnings: bodyMetricWarnings(metrics) };
}

async function getMeasurements(supabase, { from, to }) {
  let q = supabase.from('body_metrics').select('id,day,metrics,note').order('day', { ascending: false });
  if (from) q = q.gte('day', from);
  if (to) q = q.lte('day', to);
  const { data, error } = await q;
  if (error) throw new Error(error.message);
  return data;
}

// ── MCP server: a fresh instance per request (stateless) ───────────────────

export function buildServer(supabase, uid) {
  const server = new McpServer(
    {
      name: 'nutrimetry',
      title: 'Nutrimetry',
      version: '1.0.0',
      websiteUrl: 'https://nutri.vryahn.com',
      icons: [{ src: 'https://nutri.vryahn.com/icon.svg', mimeType: 'image/svg+xml' }],
    },
    {
      instructions:
        'Registro nutricional personal. Valores por 100 g; cantidades siempre en gramos. Busca con search_catalog antes de registrar y usa food_id/recipe_id en log_entry.',
    }
  );

  server.registerTool(
    'search_catalog',
    {
      title: 'Buscar en el catálogo',
      annotations: { readOnlyHint: true, openWorldHint: false },
      description:
        'Busca alimentos y recetas por nombre/marca (ilike). Valores por 100 g. is_mine indica si el ítem es propio (owner del food/receta); el catálogo base compartido (owner NULL) aparece con is_mine:false.',
      inputSchema: {
        query: z.string().min(1).describe('texto a buscar en name/brand'),
        limit: z.number().int().min(1).max(50).default(10),
      },
    },
    async ({ query, limit }) => {
      const items = await searchCatalog(supabase, uid, query, limit);
      return toolResult(`${items.length} resultado(s) para "${query}".`, { items });
    }
  );

  const mealLabelDescription = 'Usa una sección activa de get_day.labels. Se prioriza el nombre exacto y luego una coincidencia única sin distinguir mayúsculas, acentos, espacios o signos. Si hay varias, pide el nombre exacto. Si no existe, pregunta al usuario. Registrar un consumo nunca autoriza crear una sección.';
  server.registerTool(
    'log_entry',
    {
      title: 'Registrar consumo',
      annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: false },
      description:
        `Registra un consumo (cantidad SIEMPRE en gramos; el agua se registra con el food "Agua", grams = ml). Preferir food_id/recipe_id (de search_catalog); item (nombre) es fallback y puede enganchar un homónimo. label: ${mealLabelDescription}`,
      inputSchema: {
        food_id: z.string().uuid().optional(),
        recipe_id: z.string().uuid().optional(),
        item: z.string().optional().describe('nombre del alimento/receta, fallback si no hay id'),
        grams: z.number().positive(),
        label: z.string().nullish().describe(mealLabelDescription),
        ...localDate,
        operation_id: operationIdSchema,
      },
    },
    async (input) => {
      const entries = await logEntry(supabase, input);
      return toolResult('Registrado.', { entries });
    }
  );

  server.registerTool(
    'create_meal_label',
    {
      title: 'Crear sección de comida',
      annotations: { readOnlyHint: false, destructiveHint: false, idempotentHint: true, openWorldHint: false },
      description: 'Solo cuando el usuario pida expresamente crear una sección nueva. Copia su petición textual en user_request. Mencionar una sección al registrar un consumo no autoriza crearla. Nunca la uses para resolver un error de log_entry.',
      inputSchema: {
        name: z.string().trim().min(1),
        user_request: z.string().trim().min(1).describe('Orden literal e independiente del usuario con el nombre completo, por ejemplo «Crea la sección Merienda». No la redactes ni la completes tú.'),
      },
    },
    async (input) => {
      const result = await createMealLabel(supabase, input);
      return toolResult(result.created ? 'Sección creada.' : 'La sección ya existe.', result);
    }
  );

  server.registerTool(
    'delete_entry',
    {
      title: 'Borrar registro',
      annotations: { readOnlyHint: false, destructiveHint: true, idempotentHint: true, openWorldHint: false },
      description: 'Borra un registro de consumo por id (RLS limita a los propios).',
      inputSchema: { entry_id: z.string().uuid() },
    },
    async ({ entry_id }) => {
      const result = await deleteEntry(supabase, entry_id);
      return toolResult(result.deleted ? 'Borrado.' : 'No encontrado.', result);
    }
  );

  server.registerTool(
    'get_day',
    {
      title: 'Ver registros del día',
      annotations: { readOnlyHint: true, openWorldHint: false },
      description: 'Totales y registros del día. labels enumera los nombres de las secciones activas en orden, aunque no haya registros. water separa agua simple registrada (plain_ml) y agua total observada (total_ml), con total_coverage (complete, partial, unknown). micro_coverage indica cobertura por nutriente. Solo califica valores complete. possible_duplicate_ids son posibles repeticiones, pueden ser porciones distintas.',
      inputSchema: localDate,
    },
    async (input) => {
      const result = await getDay(supabase, input);
      return toolResult(result.logged ? `Día ${result.day}: ${result.entries.length} registro(s).` : result.message, result);
    }
  );

  server.registerTool(
    'get_targets',
    {
      title: 'Ver objetivo del día',
      annotations: { readOnlyHint: true, openWorldHint: false },
      description: 'Objetivo resuelto para una fecha (día específico si existe, si no la fase dow vigente), con label/goal de la fase y `bounds` ({clave:{min,max}} explícitos por nutriente; vacío = arquetipo por defecto). Una fase vencida devuelve resolved:null y expired_until. Default hoy.',
      inputSchema: localDate,
    },
    async (input) => {
      const result = await getTargets(supabase, input);
      return toolResult(result.resolved ? `Objetivo resuelto para ${result.day}.` : result.message, result);
    }
  );

  server.registerTool(
    'set_target_bounds',
    {
      title: 'Fijar mín/máx por nutriente',
      annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: false },
      description:
        'Fija límites explícitos mín/máx por nutriente en el objetivo que aplica a una fecha: su día específico si existe, si no TODA la fase vigente/programada (las fases pasadas o vencidas se rechazan). Patch por clave: {min,max} reemplaza el bound de ese nutriente, null lo quita, las claves no enviadas se conservan; un lado vacío sigue siendo el implícito de la app (p. ej. máx de proteína no borra su piso). Usa las claves listadas en el esquema de bounds. El piso operativo de sodio en Nutri es de 1,500 mg.',
      inputSchema: {
        ...localDate,
        bounds: boundsSchema,
        operation_id: operationIdSchema,
      },
    },
    async (input) => {
      const result = await setTargetBounds(supabase, input);
      return toolResult(result.scope ? `Mín/máx guardados (${result.scope === 'phase' ? `fase desde ${result.valid_from}` : `día ${result.day}`}).` : result.message, result);
    }
  );

  server.registerTool(
    'create_food',
    {
      title: 'Crear alimento',
      annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: false },
      description:
        'Crea un alimento en tu catálogo, TODO por 100 g. Guarda bajo responsabilidad del usuario; los avisos ⚠ (kcal vs macros, valores implausibles, componentes inconsistentes) se muestran también en la app y NO bloquean el guardado. Las claves de micros inválidas SÍ bloquean (error).',
      inputSchema: {
        name: z.string().min(1),
        brand: z.string().optional(),
        kcal: z.number().optional().describe(`${kcalDescription} Si se omite, se calcula con esa fórmula.`),
        protein_g: z.number(),
        carbs_g: z.number(),
        fat_g: z.number(),
        micros: microsSchema.optional(),
        portions: z.array(portionSchema).optional(),
        density_g_ml: z.number().positive().optional().describe('solo líquidos'),
      },
    },
    async (input) => {
      const food = await createFood(supabase, uid, input);
      return toolResult(`Alimento "${food.name}" creado.`, food);
    }
  );

  server.registerTool(
    'create_recipe',
    {
      title: 'Crear receta',
      annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: false },
      description:
        'Crea una receta a partir de ingredientes existentes en el catálogo (food_id + gramos). cooked_weight_g es el peso final tras cocinar. Devuelve los valores por 100 g calculados.',
      inputSchema: {
        name: z.string().min(1),
        cooked_weight_g: z.number().positive(),
        items: z.array(z.object({ food_id: z.string().uuid(), grams: z.number().positive() })).min(1),
        portions: z.array(portionSchema).optional(),
        operation_id: operationIdSchema,
      },
    },
    async (input) => {
      const recipe = await createRecipe(supabase, input);
      return toolResult(`Receta "${recipe.name}" creada.`, recipe);
    }
  );

  server.registerTool(
    'update_food',
    {
      title: 'Editar alimento',
      annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: false },
      description:
        'Edita un food. Si es propio, actualiza en sitio (portions-only no cambia la fuente; cualquier otro campo marca source:"ia_personal" y limpia reviewed_at). Si es del catálogo base o de otro dueño (no editable), crea tu propia copia (forked:true) sin tocar el original. Prohibido: borrar foods o editar recetas vía MCP — hazlo en la app.',
      inputSchema: {
        food_id: z.string().uuid(),
        name: z.string().optional(),
        brand: z.string().optional(),
        kcal: z.number().optional().describe(kcalDescription),
        protein_g: z.number().optional(),
        carbs_g: z.number().optional(),
        fat_g: z.number().optional(),
        micros: microsSchema.optional(),
        portions: z.array(portionSchema).optional(),
        density_g_ml: z.number().positive().optional(),
      },
    },
    async ({ food_id, ...patch }) => {
      const result = await updateFood(supabase, uid, food_id, patch);
      return toolResult(result.forked ? 'Se creó tu propia copia (fork).' : 'Actualizado.', result);
    }
  );

  server.registerTool(
    'log_measurement',
    {
      title: 'Registrar medición corporal',
      annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: false },
      description:
        'Guarda las claves enviadas y conserva las demás. Para corregir una clave existente, lee la medición y confirma su valor previo con expected_metrics.',
      inputSchema: {
        ...localDate,
        metrics: metricsSchema,
        expected_metrics: metricsSchema.optional().describe('Valores previos confirmados de las claves que se corrigen.'),
        operation_id: operationIdSchema,
      },
    },
    async (input) => {
      const result = await logMeasurement(supabase, input);
      return toolResult(`Medición guardada para ${result.day}.`, result);
    }
  );

  server.registerTool(
    'get_measurements',
    {
      title: 'Ver mediciones corporales',
      annotations: { readOnlyHint: true, openWorldHint: false },
      description: 'Mediciones corporales por rango de fechas (ambos extremos opcionales), orden descendente por día. Devuelve los datos registrados en Medidas. Nutri calcula el FFMI sin normalizar con el peso y la grasa de Medidas y la altura del Perfil. Anthropometry registra el FFMI normalizado de la BIA.',
      inputSchema: {
        from: z.string().optional().describe('AAAA-MM-DD, inicio del rango'),
        to: z.string().optional().describe('AAAA-MM-DD, fin del rango'),
      },
    },
    async (input) => {
      const rows = await getMeasurements(supabase, input);
      return toolResult(`${rows.length} medición(es).`, { measurements: rows });
    }
  );

  return server;
}

export default async function handler(req, res) {
  if (req.method !== 'POST') {
    res.setHeader('Allow', 'POST');
    res.status(405).json({ jsonrpc: '2.0', error: { code: -32000, message: 'Method not allowed.' }, id: null });
    return;
  }

  const authHeader = req.headers.authorization;
  const uid = await verifyToken(authHeader);
  if (!uid) {
    res.setHeader('WWW-Authenticate', `Bearer resource_metadata="${RESOURCE_METADATA_URL}"`);
    res.status(401).json({ error: 'unauthorized', error_description: 'Bearer token requerido o inválido.' });
    return;
  }

  const supabase = createClient(SUPABASE_URL, ANON_KEY, {
    db: { schema: 'nutri' },
    auth: { persistSession: false, autoRefreshToken: false },
    global: { headers: { Authorization: authHeader } },
  });

  const server = buildServer(supabase, uid);
  const transport = new StreamableHTTPServerTransport({ sessionIdGenerator: undefined });
  res.on('close', () => {
    transport.close();
    server.close();
  });

  try {
    await server.connect(transport);
    await transport.handleRequest(req, res, req.body);
  } catch {
    console.error('MCP request handling failed');
    if (!res.headersSent) {
      res.status(500).json({ jsonrpc: '2.0', error: { code: -32603, message: 'Internal server error' }, id: null });
    }
  }
}
