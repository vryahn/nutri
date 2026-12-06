// Gemini client and helpers shared between Foods.jsx and Recipes.jsx ("Datos con IA").
import { MICROS, microCoverage } from './domain.js';
import { getLang } from './i18n.js';
import { supabase, isDemo } from './supabase.js';

// "name" in the user's active language, not always Spanish (the rest of the
// prompt remains in Spanish — Gemini understands the instruction all the same).
function nameLangInstruction() {
  return getLang() === 'en' ? 'in English' : 'en español';
}

// Las keys SOLO existen en dev (dev server, vitest y el harness de evals). En el
// build de producción `import.meta.env.DEV` es el literal false, así que el
// minificador borra la rama directa y ninguna key llega al bundle: ahí todo va por
// el proxy /api/ai, que las tiene del lado servidor.
const GEMINI_KEY = import.meta.env.DEV ? import.meta.env.VITE_GEMINI_KEY : undefined;
const MISTRAL_KEY = import.meta.env.DEV ? import.meta.env.VITE_MISTRAL_KEY : undefined;
const GROQ_KEY = import.meta.env.DEV ? import.meta.env.VITE_GROQ_KEY : undefined;
const DIRECT = !!(GEMINI_KEY || MISTRAL_KEY || GROQ_KEY);

// En producción siempre hay proxy; en dev, solo si hay alguna key en .env
// (sin ninguna, los módulos de IA se ocultan como siempre).
export const AI_AVAILABLE = !import.meta.env.DEV || DIRECT;

// ── Modo demo (cuenta anónima): la IA NO se llama ───────────────────────────
// Un visitante no quema cuota de nadie. Las funciones públicas devuelven estos
// fixtures con la MISMA forma que la respuesta real, marcados demo:true para que
// la UI lo diga. Los micros usan claves EXACTAS de MICROS (contrato cerrado).
export const DEMO_FOOD = {
  mode: 'estimacion',
  basis: '100g',
  ean: null,
  confidence: 'media',
  usda_query: null,
  name: 'Yogur griego natural',
  brand: '',
  kcal: 94.5,
  protein_g: 8.8,
  carbs_g: 4.8,
  fat_g: 4.3,
  micros: { grasa_sat_g: 2.5, azucar_g: 4, sodio_mg: 45, potasio_mg: 141, magnesio_mg: 11, calcio_mg: 111 },
  density_g_ml: '',
  ai_model: 'demo',
  demo: true,
};

export const DEMO_RECIPE = {
  name: 'Avena con plátano y chía',
  confidence: 'media',
  total_weight_g: 560,
  kcal_total_estimate: 620,
  ingredients: [
    { name_es: 'Avena, cocida', grams: 250, db_match: null, usda_query: null, kcal: 71, protein_g: 2.5, carbs_g: 12, fat_g: 1.5, micros: { fibra_g: 1.7, sodio_mg: 4, potasio_mg: 61, magnesio_mg: 27 } },
    { name_es: 'Leche entera', grams: 200, db_match: null, usda_query: null, kcal: 61, protein_g: 3.2, carbs_g: 4.8, fat_g: 3.3, micros: { calcio_mg: 113, sodio_mg: 43, potasio_mg: 132, azucar_g: 4.8 } },
    { name_es: 'Plátano, crudo', grams: 100, db_match: null, usda_query: null, kcal: 89, protein_g: 1.1, carbs_g: 22.8, fat_g: 0.3, micros: { fibra_g: 2.6, azucar_g: 12.2, potasio_mg: 358, magnesio_mg: 27 } },
    { name_es: 'Semilla de chía', grams: 15, db_match: null, usda_query: null, kcal: 486, protein_g: 16.5, carbs_g: 42.1, fat_g: 30.7, micros: { fibra_g: 34.4, calcio_mg: 631, magnesio_mg: 335, potasio_mg: 407 } },
  ],
  demo: true,
};

const DEMO_ANSWER = {
  es: 'Ejemplo de demo: en los últimos 7 días promediaste ~1,950 kcal y ~140 g de proteína; el día más alto en sodio fue por los chilaquiles.',
  en: 'Demo example: over the last 7 days you averaged ~1,950 kcal and ~140 g of protein; your highest-sodium day was driven by the chilaquiles.',
};

// Los fixtures viven en español (los tests validan sus claves); en inglés solo
// se traducen los nombres visibles — los números no cambian.
function demoFood() {
  const f = structuredClone(DEMO_FOOD);
  if (getLang() === 'en') f.name = 'Greek yogurt, plain';
  return f;
}

const DEMO_RECIPE_EN = ['Oatmeal, cooked', 'Whole milk', 'Banana, raw', 'Chia seeds'];
function demoRecipe() {
  const r = structuredClone(DEMO_RECIPE);
  if (getLang() === 'en') {
    r.name = 'Oatmeal with banana and chia';
    r.ingredients.forEach((i, idx) => { i.name_es = DEMO_RECIPE_EN[idx]; });
  }
  return r;
}

// Fallback cascade on error/quota exhaustion: Gemini 3.8 → 3.6 → 2.5 → Mistral.
// In direct mode a step is skipped if its key is not configured; through the proxy
// the client cannot know which keys the server holds, so every step is attempted and
// its 501 ("not configured") simply falls through to the next one. See callAI.
const AI_CHAIN = [
  { kind: 'gemini', model: 'gemini-3.8-flash' },
  { kind: 'gemini', model: 'gemini-3.6-flash' },
  { kind: 'gemini', model: 'gemini-2.5-flash' },
  { kind: 'mistral', model: 'mistral-small-latest' },
];

// Most commonly consumed liquids with their density (g/ml). The user picks from this
// list and only types a value manually via "Otro…". Gemini receives these canonical
// values and its estimate is snapped to the nearest preset (±0.015) to land on the correct option.
export const DENSITY_PRESETS = [
  { label: 'Agua, café, té o caldo', value: 1 },
  { label: 'Leche', value: 1.03 },
  { label: 'Jugo o refresco', value: 1.04 },
  { label: 'Yogur bebible o licuado', value: 1.05 },
  { label: 'Bebida alcohólica', value: 0.99 },
  { label: 'Aceite', value: 0.92 },
  { label: 'Miel o jarabe', value: 1.4 },
];

export function snapDensity(v) {
  const n = Number(v);
  if (!(n > 0)) return '';
  const near = DENSITY_PRESETS.find((p) => Math.abs(p.value - n) <= 0.015);
  return near ? near.value : n;
}

// Compresses the photo onto a JPEG canvas (an uncompressed phone photo weighs several MB).
async function toJpegCanvas(file, maxSide) {
  const bitmap = await createImageBitmap(file);
  const scale = Math.min(1, maxSide / Math.max(bitmap.width, bitmap.height));
  const canvas = document.createElement('canvas');
  canvas.width = Math.round(bitmap.width * scale);
  canvas.height = Math.round(bitmap.height * scale);
  canvas.getContext('2d').drawImage(bitmap, 0, 0, canvas.width, canvas.height);
  return canvas;
}

// Decodes a URL (e.g. an objectURL) into a ready HTMLImageElement, with naturalWidth/Height.
// Used by the avatar cropper (ProfileSheet): it needs the element for previewing and for drawImage.
export function loadImage(src) {
  return new Promise((resolve, reject) => {
    const img = new Image();
    img.onload = () => resolve(img);
    img.onerror = reject;
    img.src = src;
  });
}

// Inline base64 for the AI prompts (Gemini/Mistral).
export async function toJpegBase64(file, maxSide = 1024) {
  const canvas = await toJpegCanvas(file, maxSide);
  return canvas.toDataURL('image/jpeg', 0.8).split(',')[1];
}

// Blob to upload to Storage (body progress photos). maxSide 1280 preserves
// somewhat more detail than the AI ones; ~200-500 KB after compression.
export async function toJpegBlob(file, maxSide = 1280) {
  const canvas = await toJpegCanvas(file, maxSide);
  return new Promise((resolve) => canvas.toBlob(resolve, 'image/jpeg', 0.8));
}

// Hierarchy: transcribed label > readable EAN > USDA-style estimate prioritizing Mexico.
function geminiPrompt() {
  const units = MICROS.map((m) => `${m.key} (${m.unit})`).join(', ');
  return `Eres un asistente de nutrición para México. Devuelve SIEMPRE los valores por 100 unidades de porción comestible (100 g, o 100 ml si el alimento es líquido y la etiqueta declara por ml).
Puedes recibir hasta dos imágenes del MISMO producto (p. ej. frente del empaque con nombre/marca/código de barras y tabla nutrimental): combínalas como una sola fuente. Si ambas muestran etiqueta nutrimental, transcribe solo la más legible — nunca promedies valores entre imágenes.
Sigue esta jerarquía, en orden:
1. Si alguna imagen contiene una etiqueta nutrimental (NOM-051 o similar) legible: TRANSCRIBE los valores declarados, NO estimes. Si la etiqueta declara por gramos, normaliza a 100 g con el tamaño de porción declarado (p. ej. porción de 30 g → multiplica cada valor por 100/30) y basis = "100g". Si la etiqueta declara por mililitros (p. ej. "por 100 ml" o "por porción de 240 ml"), normaliza a 100 ml de la MISMA forma pero sin convertir a gramos — nunca inventes una densidad — y basis = "100ml". mode = "etiqueta".
2. Si hay un código de barras con dígitos impresos legibles, devuélvelos en "ean" (solo dígitos, 8-14 caracteres). Si no se leen completos y sin ambigüedad, ean = null — nunca adivines dígitos.
3. Si no hay etiqueta legible: estima con base tipo USDA FoodData Central, priorizando productos y preparaciones comunes en México, siempre por 100 g (basis = "100g"). mode = "estimacion".
Unidades: kcal en kcal; protein_g, carbs_g y fat_g en gramos; micros: ${units}.
OBLIGATORIOS: kcal, protein_g, carbs_g, fat_g, sodio_mg, potasio_mg y magnesio_mg deben traer SIEMPRE la mejor estimación disponible, aunque sea aproximada. Devuelve null SOLO si es imposible dar una cifra mínimamente fundada — nunca rellenes con 0 inventado ni omitas por pereza.
El resto de los micros (incluida grasa saturada/trans, azúcares y fibra): SOLO con dato fiable de etiqueta o base tipo USDA; si no, null. Un 0 real (p. ej. grasa trans en una manzana) sí es válido cuando el valor real es cero.
COMPLETITUD (crítico): NO omitas ningún valor que la etiqueta o tu fuente declare. Si la etiqueta lista polialcoholes/edulcorantes (eritritol, xilitol, sorbitol, maltitol, sucralosa, aspartamo, acesulfamo K, glucósidos de esteviol, etc.), azúcares individuales (glucosa, fructosa, sacarosa…), tipos de grasa (mono/poliinsaturada, omega-3/6, ALA/EPA/DHA), aminoácidos, cafeína u otros micros de la lista, TRANSCRÍBELOS todos a su clave. Los edulcorantes de alta intensidad (en mg) solo si la etiqueta declara la cantidad — nunca los estimes; si solo mencionan su presencia sin cifra, déjalos en null.
Si el alimento es genérico y SIN marca (nunca para productos empaquetados, que devolverían variantes de EE. UU.), da "usda_query": su nombre en inglés apto para buscar en USDA FoodData Central; si no aplica, null.
Si es líquido o bebida, da "density_g_ml" usando estos valores canónicos cuando el tipo coincida: ${DENSITY_PRESETS.map((p) => `${p.label.toLowerCase()} ${p.value}`).join(', ')}; para otro líquido, tu mejor estimación; si no es líquido, null.
"confidence": "alta"|"media"|"baja" según qué tan fundada está tu respuesta. "name" corto, ${nameLangInstruction()}. "brand" solo si es identificable.`;
}

const GEMINI_SCHEMA = {
  type: 'OBJECT',
  properties: {
    mode: { type: 'STRING' },
    basis: { type: 'STRING' },
    ean: { type: 'STRING', nullable: true },
    confidence: { type: 'STRING' },
    usda_query: { type: 'STRING', nullable: true },
    name: { type: 'STRING' },
    brand: { type: 'STRING', nullable: true },
    kcal: { type: 'NUMBER', nullable: true },
    protein_g: { type: 'NUMBER', nullable: true },
    carbs_g: { type: 'NUMBER', nullable: true },
    fat_g: { type: 'NUMBER', nullable: true },
    density_g_ml: { type: 'NUMBER', nullable: true },
    micros: {
      type: 'OBJECT',
      properties: Object.fromEntries(MICROS.map((m) => [m.key, { type: 'NUMBER', nullable: true }])),
      // Without required, Gemini omits keys (constrained decoding) and the flash
      // models return an empty micros object even with a readable label; required + nullable
      // forces every key (null when there is no data). 'micros' also goes in the top-level
      // required: without that, the model omits the entire object and the inner
      // required never applies (verified live). RECIPE_SCHEMA is left without required
      // on purpose: 108 keys × 15 ingredients would inflate the output, and there they are a fallback.
      required: MICROS.map((m) => m.key),
    },
  },
  required: ['mode', 'name', 'micros'],
};

// Ingredient-decomposition prompt: in addition to names/grams/db_match/usda_query,
// Gemini returns for EACH ingredient its per-100 g values as a reviewable FALLBACK (prefill,
// never a silent save: each ingredient without a catalog match is shown as an editable
// card with individual save). Precision priority in the UI: catalog > USDA > AI.
function recipePrompt(catalogNames) {
  const units = MICROS.map((m) => `${m.key} (${m.unit})`).join(', ');
  return `Eres un asistente de nutrición para México. El usuario describe un platillo, bebida o receta (texto y/o hasta dos fotos; si hay dos, son del MISMO platillo — combínalas). Descompón en ingredientes con su cantidad en GRAMOS tal como van en la preparación.
Prefiere pocos ingredientes compuestos ("leche entera", no "leche + grasa"). Máximo 15.
Se te da la lista EXACTA de alimentos del catálogo del usuario. Para cada ingrediente, si uno de esos nombres corresponde claramente al ingrediente, devuelve ese nombre LITERAL en "db_match"; si no hay correspondencia clara, "db_match" = null. Nunca inventes nombres que no estén en la lista.
Catálogo del usuario: ${catalogNames.length ? catalogNames.join(', ') : '(vacío)'}
Para ingredientes genéricos sin match, da "usda_query" (nombre en inglés apto para buscar en USDA FoodData Central); si no aplica, null.
Para CADA ingrediente da además sus valores nutricionales por 100 g de porción comestible, como respaldo revisable (base tipo USDA priorizando México). OBLIGATORIOS siempre con tu mejor estimación disponible: kcal, protein_g, carbs_g, fat_g, sodio_mg, potasio_mg, magnesio_mg (null SOLO si es imposible fundarlo, nunca 0 inventado). Resto de micros: solo con dato fiable, si no null. Unidades: kcal en kcal; protein_g/carbs_g/fat_g en gramos; micros: ${units}.
Si el usuario indica tamaño total (p. ej. "350ml"), conviértelo a gramos con densidad razonable y devuélvelo en "total_weight_g"; si no lo indica, tu mejor estimación del peso total preparado; null si imposible.
"kcal_total_estimate": tu estimación gruesa de kcal TOTALES del platillo completo (solo para verificación cruzada, jamás se persiste); null si no puedes fundarla.
"name": nombre corto de la receta, ${nameLangInstruction()}. "confidence": "alta"|"media"|"baja".`;
}

const RECIPE_SCHEMA = {
  type: 'OBJECT',
  properties: {
    name: { type: 'STRING' },
    confidence: { type: 'STRING' },
    total_weight_g: { type: 'NUMBER', nullable: true },
    kcal_total_estimate: { type: 'NUMBER', nullable: true },
    ingredients: {
      type: 'ARRAY',
      items: {
        type: 'OBJECT',
        properties: {
          name_es: { type: 'STRING' },
          grams: { type: 'NUMBER' },
          db_match: { type: 'STRING', nullable: true },
          usda_query: { type: 'STRING', nullable: true },
          kcal: { type: 'NUMBER', nullable: true },
          protein_g: { type: 'NUMBER', nullable: true },
          carbs_g: { type: 'NUMBER', nullable: true },
          fat_g: { type: 'NUMBER', nullable: true },
          micros: {
            type: 'OBJECT',
            properties: Object.fromEntries(MICROS.map((m) => [m.key, { type: 'NUMBER', nullable: true }])),
          },
        },
        required: ['name_es', 'grams'],
      },
    },
  },
  required: ['name', 'ingredients'],
};

// Translates the Gemini-style schema (UPPERCASE types) into standard JSON Schema (Mistral, strict mode).
export function toJsonSchema(g) {
  const t = { OBJECT: 'object', STRING: 'string', NUMBER: 'number', ARRAY: 'array' }[g.type] || String(g.type).toLowerCase();
  const node = { type: g.nullable ? [t, 'null'] : t };
  if (g.properties) {
    node.properties = Object.fromEntries(Object.entries(g.properties).map(([k, v]) => [k, toJsonSchema(v)]));
    node.required = Object.keys(g.properties); // Mistral's strict mode requires every key in required
    node.additionalProperties = false;
  }
  if (g.items) node.items = toJsonSchema(g.items);
  return node;
}

// L2 normalization. gemini-embedding-001 only returns normalized output at 3072 dims;
// at 768 it must be re-normalized so that <=> is a valid cosine distance.
export function l2normalize(v) {
  if (!Array.isArray(v) || v.length === 0) return null;
  const n = Math.sqrt(v.reduce((s, x) => s + x * x, 0));
  if (!n || !Number.isFinite(n)) return null;
  return v.map((x) => x / n);
}

// ── Transporte: un solo lugar decide directo vs proxy ───────────────────────
// Directo (solo dev, con key en .env): el fetch va al proveedor, igual que antes —
// el harness de evals depende de ello. Si no, va a /api/ai con el access_token de
// la sesión y las keys se quedan en el servidor.
const DIRECT_TARGET = {
  gemini: (model) => [`https://generativelanguage.googleapis.com/v1beta/models/${model}:generateContent`, { 'x-goog-api-key': GEMINI_KEY }],
  embed: (model) => [`https://generativelanguage.googleapis.com/v1beta/models/${model}:embedContent`, { 'x-goog-api-key': GEMINI_KEY }],
  groq: () => ['https://api.groq.com/openai/v1/chat/completions', { Authorization: `Bearer ${GROQ_KEY}` }],
  mistral: () => ['https://api.mistral.ai/v1/chat/completions', { Authorization: `Bearer ${MISTRAL_KEY}` }],
};

async function aiFetch(kind, model, payload, budget) {
  let url, headers, body;
  if (DIRECT) {
    [url, headers] = DIRECT_TARGET[kind](model);
    body = payload;
  } else {
    const { data } = await supabase.auth.getSession();
    url = '/api/ai';
    headers = { Authorization: `Bearer ${data.session?.access_token || ''}` };
    body = { kind, model, payload };
  }
  const res = await fetch(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', ...headers },
    body: JSON.stringify(body),
    signal: budget ? AbortSignal.any([budget, AbortSignal.timeout(45_000)]) : AbortSignal.timeout(45_000),
  });
  if (!res.ok) throw new Error(`${kind} ${model} ${res.status}`);
  return res.json();
}

// Embedding for the catalog's semantic search. null on any failure (never throws).
export async function embedText(text) {
  if (!AI_AVAILABLE || isDemo() || !text?.trim()) return null;
  try {
    const json = await aiFetch('embed', 'gemini-embedding-001', {
      content: { parts: [{ text: text.trim() }] },
      outputDimensionality: 768,
    });
    return l2normalize(json?.embedding?.values);
  } catch {
    return null;
  }
}

async function callGemini(model, systemPrompt, parts, schema, temperature, budget) {
  const generationConfig = {
    response_mime_type: 'application/json',
    response_schema: schema,
    // Transcribing/extracting is deterministic work: temp 0 stops digits from
    // oscillating between runs (the eval already pinned it; now production matches).
    temperature: temperature ?? 0,
    // More vision tiles = better OCR of small print on nutrition labels.
    // No-op on text-only requests. Accepted by 3.6/2.5-flash (verified live);
    // if a model rejected it, the cascade falls through to the next one.
    mediaResolution: 'MEDIA_RESOLUTION_HIGH',
  };
  const data = await aiFetch('gemini', model, {
    systemInstruction: { parts: [{ text: systemPrompt }] },
    contents: [{ parts }],
    generationConfig,
  }, budget);
  return JSON.parse(data.candidates[0].content.parts[0].text);
}

async function callMistral(model, systemPrompt, parts, schema, temperature, budget) {
  const content = parts.map((p) => (p.text != null
    ? { type: 'text', text: p.text }
    : { type: 'image_url', image_url: `data:${p.inline_data.mime_type};base64,${p.inline_data.data}` }));
  const body = {
    model,
    messages: [{ role: 'system', content: systemPrompt }, { role: 'user', content }],
    response_format: { type: 'json_schema', json_schema: { name: 'nutri', strict: true, schema: toJsonSchema(schema) } },
  };
  body.temperature = temperature ?? 0; // deterministic extraction, same as callGemini
  const data = await aiFetch('mistral', model, body, budget);
  return JSON.parse(data.choices[0].message.content);
}

// Groq (OpenAI-compat). Its vision models do not support json_schema strict mode —
// only json_object (valid JSON, schema not enforced) — so the schema goes embedded
// in the system prompt and estimateFoodFromParts's normalization discards leftovers.
async function callGroq(model, systemPrompt, parts, schema, temperature, budget) {
  const content = parts.map((p) => (p.text != null
    ? { type: 'text', text: p.text }
    : { type: 'image_url', image_url: { url: `data:${p.inline_data.mime_type};base64,${p.inline_data.data}` } }));
  const sys = `${systemPrompt}\nResponde SOLO con un objeto JSON que cumpla EXACTAMENTE este JSON Schema (usa null donde no haya dato):\n${JSON.stringify(toJsonSchema(schema))}`;
  const body = {
    model,
    messages: [{ role: 'system', content: sys }, { role: 'user', content }],
    response_format: { type: 'json_object' },
    // Without this, Qwen burns the whole output on reasoning and returns empty
    // content → 400 json_validate_failed (verified live). Extraction is deterministic
    // work anyway; no reasoning needed.
    reasoning_effort: 'none',
  };
  body.temperature = temperature ?? 0; // deterministic extraction, same as callGemini
  const data = await aiFetch('groq', model, body, budget);
  return JSON.parse(data.choices[0].message.content);
}

const AI_CALLERS = { gemini: callGemini, mistral: callMistral, groq: callGroq };
const AI_KEYS = { get gemini() { return GEMINI_KEY; }, get mistral() { return MISTRAL_KEY; }, get groq() { return GROQ_KEY; } };

// Tries each model in AI_CHAIN in order; on ANY error it moves on to the next.
// In direct mode it skips a step whose key is not configured; through the proxy every
// step is attempted (its 501 is just one more error). Propagates the last error if all fail.
// Returns { data, model } — model = "kind:model" of the step that responded (for the eval harness).
async function callAI(systemPrompt, parts, schema) {
  const budget = AbortSignal.timeout(90_000);
  let lastErr;
  for (const step of AI_CHAIN) {
    if (DIRECT && !AI_KEYS[step.kind]) continue;
    try {
      const data = await AI_CALLERS[step.kind](step.model, systemPrompt, parts, schema, undefined, budget);
      return { data, model: `${step.kind}:${step.model}` };
    } catch (e) {
      lastErr = e;
      if (budget.aborted) {
        throw new Error(getLang() === 'en'
          ? 'AI timed out. Enter the data manually.'
          : 'La IA tardó demasiado. Captura los datos manualmente.', { cause: e });
      }
    }
  }
  throw lastErr || new Error('Sin proveedor de IA configurado');
}

export async function estimateRecipe(text, imageFiles, catalogNames) {
  if (isDemo()) return demoRecipe();
  const parts = [{ text: text.trim() || 'Analiza las imágenes.' }];
  for (const f of imageFiles || []) {
    parts.push({ inline_data: { mime_type: 'image/jpeg', data: await toJpegBase64(f) } });
  }
  const { data: out } = await callAI(recipePrompt(catalogNames), parts, RECIPE_SCHEMA);
  // grams outside a reasonable physical range → empty grams, the ingredient is not discarded
  // (the user enters it by hand). Truncated to 15. Nutrients = per-100 g fallback (prefill);
  // null micros are discarded just as in estimateFood.
  const ingredients = (out.ingredients || []).slice(0, 15).map((i) => {
    const micros = {};
    for (const m of MICROS) {
      const v = i.micros?.[m.key];
      if (v != null) micros[m.key] = v;
    }
    return {
      name_es: i.name_es || '',
      grams: i.grams > 0 && i.grams <= 2000 ? i.grams : '',
      db_match: i.db_match || null,
      usda_query: i.usda_query || null,
      kcal: i.kcal ?? '',
      protein_g: i.protein_g ?? '',
      carbs_g: i.carbs_g ?? '',
      fat_g: i.fat_g ?? '',
      micros,
    };
  });
  return {
    name: out.name || '',
    confidence: out.confidence || null,
    total_weight_g: out.total_weight_g ?? null,
    kcal_total_estimate: out.kcal_total_estimate ?? null,
    ingredients,
  };
}

// An amount typed by the user ALWAYS wins over the one estimated by Gemini. Extracts
// the first amount (ml|l|g|gr|kg, case-insensitive) from the text and normalizes to ml or g
// (l→×1000, kg→×1000). null if the text carries no amount.
export function parseAmount(text) {
  const m = text.match(/(\d+(?:[.,]\d+)?)\s*(ml|l|g|gr|kg)\b/i);
  if (!m) return null;
  const value = Number(m[1].replace(',', '.'));
  const unit = m[2].toLowerCase();
  if (unit === 'l') return { unit: 'ml', value: value * 1000 };
  if (unit === 'kg') return { unit: 'g', value: value * 1000 };
  if (unit === 'gr') return { unit: 'g', value };
  return { unit, value }; // 'ml' | 'g'
}

export async function estimateFood(text, imageFiles) {
  if (isDemo()) return demoFood(); // antes de comprimir fotos: no hay a dónde mandarlas
  const parts = [{ text: text.trim() || 'Analiza las imágenes.' }];
  for (const f of imageFiles || []) {
    // 2048 (vs the 1024 default): nutrition-label digits blur at 1024 and a 5
    // reads as a 6. Recipe photos stay at 1024 — dishes carry no small print.
    parts.push({ inline_data: { mime_type: 'image/jpeg', data: await toJpegBase64(f, 2048) } });
  }
  return estimateFoodFromParts(parts);
}

// Portion of the pipeline that runs after `parts` is built (no canvas/DOM): calls the cascade
// and normalizes. Used by estimateFood (browser, with toJpegBase64) and by the eval harness (node,
// which reads the photos from disk). `ai_model` = which model responded; Foods.jsx ignores it.
// opts (eval only): { model, temperature } pins ONE model (no cascade) so that the gate
// does not depend on which model happened to answer due to a 503; Foods.jsx calls without opts and uses the cascade.
// —— "Pregúntale a tu bitácora": structured 3-step RAG (planner → SQL
// in the caller → generation with citations). Entirely gated by AI_AVAILABLE in the caller.

const ASK_NUTRIENT_KEYS = ['kcal', 'protein_g', 'carbs_g', 'fat_g', ...MICROS.map((m) => m.key)];
const ASK_DEFAULT_NUTRIENTS = ['kcal', 'protein_g', 'carbs_g', 'fat_g'];
const ASK_MAX_RANGE_DAYS = 92;
const ISO_DATE_RE = /^\d{4}-\d{2}-\d{2}$/;

function isValidISODate(s) {
  if (typeof s !== 'string' || !ISO_DATE_RE.test(s)) return false;
  const date = new Date(s);
  return !Number.isNaN(date.getTime()) && date.toISOString().slice(0, 10) === s;
}

function addDaysISOLocal(iso, delta) {
  const d = new Date(`${iso}T00:00:00`);
  d.setDate(d.getDate() + delta);
  return d.toLocaleDateString('sv-SE');
}

// Pure: normalizes the planner's plan into a range and a set of nutrients that are safe
// to query. See the rules in the worktree prompt (the task's CLAUDE.md).
export function sanitizeAskPlan(plan, todayStr, validNutrients) {
  let dateFrom = plan?.date_from;
  let dateTo = plan?.date_to;
  if (!isValidISODate(dateFrom) || !isValidISODate(dateTo)) {
    dateTo = todayStr;
    dateFrom = addDaysISOLocal(todayStr, -29);
  }
  if (dateFrom > dateTo) [dateFrom, dateTo] = [dateTo, dateFrom];
  if (dateFrom > todayStr) dateFrom = todayStr;
  if (dateTo > todayStr) dateTo = todayStr;
  let clamped = false;
  const spanDays = (Date.parse(dateTo) - Date.parse(dateFrom)) / 86400000 + 1;
  if (spanDays > ASK_MAX_RANGE_DAYS) {
    dateFrom = addDaysISOLocal(dateTo, -91);
    clamped = true;
  }
  const validSet = new Set(validNutrients);
  let nutrients = Array.isArray(plan?.nutrients) ? plan.nutrients.filter((n) => validSet.has(n)) : [];
  if (!nutrients.length) nutrients = ASK_DEFAULT_NUTRIENTS;
  return { date_from: dateFrom, date_to: dateTo, need_detail: !!plan?.need_detail, nutrients, clamped };
}

const ASK_PLAN_SCHEMA = {
  type: 'OBJECT',
  properties: {
    date_from: { type: 'STRING' },
    date_to: { type: 'STRING' },
    need_detail: { type: 'BOOLEAN' },
    nutrients: { type: 'ARRAY', items: { type: 'STRING' } },
  },
  required: ['date_from', 'date_to', 'need_detail', 'nutrients'],
};

function askPlanPrompt(todayStr) {
  return `Dada una pregunta del usuario sobre su registro nutricional y la fecha de hoy (${todayStr}, formato YYYY-MM-DD), decide el rango de fechas a consultar (date_from, date_to, formato YYYY-MM-DD), si hacen falta alimentos individuales (need_detail: true cuando la pregunta pide causas, alimentos concretos o "qué comí") y qué nutrientes están implicados (nutrients: claves EXACTAS de esta lista, nunca inventes otras): ${ASK_NUTRIENT_KEYS.join(', ')}.`;
}

// Step 1 of the RAG: decides the date range, whether per-food detail is needed
// and which nutrients to query. Returns the plan already sanitized (sanitizeAskPlan).
export async function planAskQuery(question, todayStr, lang) {
  // Demo: plan por defecto (últimos 30 días, macros) sin llamar la red; la respuesta
  // también es fija, así que el plan solo sirve para no romper el pipeline.
  if (isDemo()) return sanitizeAskPlan(null, todayStr, ASK_NUTRIENT_KEYS);
  const langInstr = lang === 'en' ? 'Answer only via the schema fields.' : 'Responde solo con los campos del schema.';
  const { data } = await callAI(`${askPlanPrompt(todayStr)} ${langInstr}`, [{ text: question }], ASK_PLAN_SCHEMA);
  return sanitizeAskPlan(data, todayStr, ASK_NUTRIENT_KEYS);
}

function csvCell(v) {
  const s = String(v ?? '');
  return /[",\n]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s;
}

function roundTo1(v) {
  return Math.round(Number(v) * 10) / 10;
}

const ASK_MACROS = new Set(ASK_DEFAULT_NUTRIENTS);

// kcal/protein_g/carbs_g/fat_g live in flat fields of the row (daily_totals
// / targets); the remaining nutrients live in its `micros` jsonb.
function nutrientValue(row, key) {
  if (row == null) return null;
  if (ASK_MACROS.has(key)) return row[key] ?? null;
  return row.micros?.[key] ?? null;
}

const ASK_ENTRIES_LIMIT = 400;

// Pure: builds the compact CSV context for the generation step. `days` =
// daily_totals rows for the range; `targetByDay` = { day: targetOrResolvedRow
// | null } (resolveTarget already applied by the caller); `entries` =
// entry_nutrients rows for the range, or null if need_detail was false.
export function formatAskContext({ days, targetByDay, entries, nutrients, plan }) {
  const sortedDays = [...(days || [])].sort((a, b) => (a.day < b.day ? -1 : a.day > b.day ? 1 : 0));
  const micros = nutrients.filter((k) => !ASK_MACROS.has(k));
  const coverageColumns = micros.map((k) => `${k}_coverage`);
  const coverageValues = (row) => micros.map((k) => microCoverage(row, k));
  const values = (row, keys) => keys.map((k) => {
    const value = nutrientValue(row, k);
    return value != null && ASK_MACROS.has(k) ? roundTo1(value) : value;
  });
  const csv = (row) => row.map(csvCell).join(',');

  const lines = [
    ...(plan ? [`# Rango consultado: ${plan.date_from} a ${plan.date_to}`] : []),
    '# Totales diarios (unidades indicadas en las claves)',
    csv(['day', ...nutrients, ...coverageColumns]),
    ...sortedDays.map((d) => csv([d.day, ...values(d, nutrients), ...coverageValues(d)])),
    '# Objetivo del día (vacío si no hay)',
    csv(['day', ...nutrients]),
    ...sortedDays.map((d) => csv([d.day, ...values(targetByDay?.[d.day], nutrients)])),
  ];

  if (entries != null) {
    const total = entries.length;
    const rows = total > ASK_ENTRIES_LIMIT
      ? [...entries].sort((a, b) => Number(b.kcal || 0) - Number(a.kcal || 0)).slice(0, ASK_ENTRIES_LIMIT)
      : entries;
    // Extra columns = the question's nutrients: without them the answer cannot
    // attribute a micro (e.g. sodium) to specific foods.
    const extra = nutrients.filter((k) => k !== 'kcal');
    lines.push('# Alimentos', csv(['day', 'item', 'grams', 'kcal', ...extra, ...coverageColumns]));
    for (const r of rows) {
      lines.push(csv([r.day, r.item, roundTo1(r.grams), roundTo1(r.kcal), ...values(r, extra), ...coverageValues(r)]));
    }
    if (total > ASK_ENTRIES_LIMIT) lines.push(`(recortado a ${ASK_ENTRIES_LIMIT} alimentos de ${total})`);
  }

  return lines.join('\n');
}

const ASK_ANSWER_SCHEMA = { type: 'OBJECT', properties: { answer: { type: 'STRING' } }, required: ['answer'] };

function askAnswerPrompt(lang) {
  const idioma = lang === 'en' ? 'inglés' : 'español';
  return `Eres el asistente de datos de una app de registro nutricional personal. Usa exclusivamente las cifras del contexto y cita sus fechas y alimentos cuando consten. Indica el rango realmente consultado si difiere de la pregunta. Cada columna de cobertura corresponde a un nutriente: complete indica un valor completo de lo registrado, partial una cantidad observada incompleta y unknown un valor desconocido. Identifica explícitamente las cantidades parciales y no las uses para afirmar totales completos ni cumplimiento. Celdas vacías, días ausentes y entradas omitidas no equivalen a cero. No extrapoles ni prescribas. Responde en ${idioma}, conciso y en texto plano sin markdown.`;
}

// Step 3 of the RAG: generates the natural-language answer from the
// already-built context (formatAskContext). There is no true free-form schema — GEMINI_SCHEMA
// requires one, so a single-field object is used and `answer` is extracted.
export async function askAnswer(question, contextStr, lang) {
  if (isDemo()) return DEMO_ANSWER[(lang ?? getLang()) === 'en' ? 'en' : 'es'];
  const parts = [{ text: `Contexto:\n${contextStr}\n\nPregunta: ${question}` }];
  const { data } = await callAI(askAnswerPrompt(lang), parts, ASK_ANSWER_SCHEMA);
  return data.answer || '';
}

export async function estimateFoodFromParts(parts, opts = {}) {
  if (isDemo()) return demoFood();
  let out, model;
  if (opts.model) {
    // kind by AI_CHAIN lookup; arbitrary models outside the chain (e.g. another
    // Gemini pinned via EVAL_MODEL) fall back to the old prefix heuristic.
    const kind = AI_CHAIN.find((s) => s.model === opts.model)?.kind
      || (opts.model.startsWith('mistral') ? 'mistral' : 'gemini');
    out = await AI_CALLERS[kind](opts.model, geminiPrompt(), parts, GEMINI_SCHEMA, opts.temperature);
    model = `${kind}:${opts.model}`;
  } else {
    ({ data: out, model } = await callAI(geminiPrompt(), parts, GEMINI_SCHEMA));
  }
  const micros = {};
  for (const m of MICROS) {
    const v = out.micros?.[m.key];
    if (v != null) micros[m.key] = v;
  }
  return {
    mode: out.mode,
    basis: out.basis === '100ml' ? '100ml' : '100g',
    ean: out.ean || null,
    confidence: out.confidence || null,
    usda_query: out.usda_query || null,
    name: out.name || '',
    brand: out.brand || '',
    kcal: out.kcal ?? '',
    protein_g: out.protein_g ?? '',
    carbs_g: out.carbs_g ?? '',
    fat_g: out.fat_g ?? '',
    micros,
    density_g_ml: snapDensity(out.density_g_ml),
    ai_model: model,
  };
}
