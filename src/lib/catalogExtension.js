import { embedText } from './ai.js';
import { searchCatalog } from './catalog.js';
import { isWaterSentinel } from './domain.js';
import { supabase } from './supabase.js';

// Only invoked from “Buscar más opciones”. Keep the text matches if the
// embedding or semantic RPC fails, and stop sending requests after cancellation.
export async function getMoreCatalogResults(query, frequency, waterFoodId, signal) {
  const term = query.trim();
  const pattern = '%' + term.replace(/[\\%_*]/g, '\\$&') + '%';
  const foodColumns = 'id,name,brand,source,kcal,protein_g,carbs_g,fat_g,micros,portions,density_g_ml';
  const fetchMatches = (table, columns, field) => supabase.from(table).select(columns)
    .ilike(field, pattern).order('id').limit(16).abortSignal(signal);
  const [byName, byBrand, recipes] = await Promise.all([
    fetchMatches('foods', foodColumns, 'name'),
    fetchMatches('foods', foodColumns, 'brand'),
    fetchMatches('recipes', 'id,name,portions', 'name'),
  ]);
  const includeFood = (food) => food.id !== waterFoodId && !isWaterSentinel(food);
  const matches = searchCatalog(term, {
    foods: [...byName.data || [], ...byBrand.data || []].filter(includeFood),
    recipes: recipes.data || [],
  }, frequency, waterFoodId);

  if (!signal.aborted && term.length >= 3) {
    try {
      const vector = await embedText(term);
      if (vector && !signal.aborted) {
        const { data } = await supabase.rpc('match_foods', { q: JSON.stringify(vector), n: 8 }).abortSignal(signal);
        matches.push(...(data || []).filter(includeFood).map((food) => ({ ...food, type: 'food' })));
      }
    } catch { /* Text matches remain usable. */ }
  }
  return { matches, failed: !!(byName.error || byBrand.error || recipes.error) };
}
