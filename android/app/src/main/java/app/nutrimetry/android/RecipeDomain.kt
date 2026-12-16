package app.nutrimetry.android

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID
import kotlin.math.abs

internal data class RecipeIngredient(
    val food: JSONObject,
    val amount: String = "",
    val unit: String = "g",
    val canonical: Double? = null,
    val label: String = "",
    val aiOrigin: String = "",
    val usdaQuery: String = "",
    val fromAI: Boolean = false,
    val staged: Boolean = false,
    val id: String = UUID.randomUUID().toString()
) {
    val grams: Double? get() {
        if (canonical != null) return canonical.takeIf { it > 0 && it.isFinite() }
        val grams = catalogToGrams(catalogAmount(amount), unit, food.diaryNumber("density_g_ml")) ?: return null
        return if (unit == "g") grams else catalogRound(grams, 1).takeIf { it > 0 && it.isFinite() }
    }

    fun switchUnit(next: String) = copy(unit = next).withGrams(grams)

    fun withGrams(grams: Double?): RecipeIngredient {
        val factor = catalogGramsPerUnit(unit, food.diaryNumber("density_g_ml"))
        val display = if (grams == null || factor == null) "" else catalogNumber(grams / factor, when (unit) {
            "g" -> 9
            "ml" -> 1
            else -> 2
        })
        return copy(amount = display, canonical = grams)
    }
}

internal data class RecipeDraft(
    val row: JSONObject = JSONObject(),
    val revision: String? = null,
    val snapshot: JSONObject? = null,
    val name: String = row.catalogName(),
    val cooked: String = catalogDraftNumber(row.diaryNumber("cooked_weight_g")),
    val source: String = row.diaryText("source") ?: "manual",
    val ingredients: List<RecipeIngredient> = emptyList(),
    val portions: List<CatalogPortion> = row.catalogPortions(),
    val creationId: String = UUID.randomUUID().toString()
) {
    val recordId get() = row.diaryText("id")
    val cookedGrams get() = catalogAmount(cooked)?.takeIf { it > 0 }
    val staged get() = ingredients.filter(RecipeIngredient::staged)

    fun request(attemptId: String): JSONObject {
        require(name.isNotBlank() && ingredients.isNotEmpty()) { catalogTr("Ingresa un nombre y al menos un ingrediente.") }
        val cookedWeight = catalogCheckedNumber(cooked, catalogTr("Peso cocido"), 0.000001)
        for (item in ingredients) {
            require(item.grams != null && item.food.diaryText("id") != null) {
                catalogTr("Cantidad inválida") + " · " + item.food.catalogName()
            }
        }
        val items = recipeAmounts(ingredients).map { (food, grams) ->
            catalogJson("food_id" to food.getString("id"), "grams" to grams)
        }
        val newFoods = staged.map { stagedRecipeFood(it.food) }
        val body = catalogJson("p_recipe_id" to recordId, "p_expected" to revision, "p_creation_id" to creationId,
            "p_new_foods" to JSONArray(newFoods), "p_name" to name.trim(), "p_cooked_weight_g" to cookedWeight,
            "p_portions" to catalogPortionsPayload(portions), "p_source" to source, "p_items" to JSONArray(items))
        return catalogMutation("rpc", "save_recipe_checked", body, id = attemptId)
    }

    companion object {
        fun fromSnapshot(snapshot: JSONObject, useUS: Boolean): RecipeDraft {
            val row = snapshot.getJSONObject("recipe")
            val revision = requireNotNull(snapshot.diaryText("revision")) { catalogTr("La receta ya no está disponible.") }
            val items = snapshot.optJSONArray("items").catalogObjects().map { item ->
                val food = item.optJSONObject("foods") ?: catalogJson(
                    "id" to item.diaryText("food_id"), "name" to catalogTr("Alimento no disponible")
                )
                RecipeIngredient(food, unit = if (useUS) "oz" else "g").withGrams(item.diaryNumber("grams"))
            }
            return RecipeDraft(row = row, revision = revision, snapshot = snapshot, ingredients = items)
        }
    }
}

internal fun stagedRecipeFood(food: JSONObject): JSONObject {
    val input = catalogMacroKeys.associateWith { key -> food.diaryText(key) ?: catalogDraftNumber(food.diaryNumber(key)) }
    val draft = FoodDraft(food, name = food.catalogName().trim(), macros = input)
    require(draft.name.isNotBlank()) { catalogTr("El ingrediente nuevo necesita un nombre.") }
    for (key in catalogMacroKeys) {
        require(!draft.macros[key].isNullOrBlank()) {
            catalogTr("%a · falta %b. Completa los datos o elige un alimento del catálogo.")
                .replace("%a", draft.name).replace("%b", foodNutrientLabel(key))
        }
    }
    return draft.payload().put("id", food.getString("id"))
}

internal fun recipeAmounts(ingredients: List<RecipeIngredient>): List<Pair<JSONObject, BigDecimal>> {
    return ingredients.mapNotNull { row -> row.grams?.let { row.food to it.toBigDecimal() } }
        .groupBy { (food, _) -> food.diaryText("id") ?: UUID.randomUUID().toString() }.values.map { rows ->
            rows.first().first to rows.fold(BigDecimal.ZERO) { sum, (_, grams) -> sum + grams }
        }
}

internal fun recipePreview(ingredients: List<RecipeIngredient>, cooked: Double?): JSONObject? {
    val amounts = recipeAmounts(ingredients)
    val weight = cooked?.takeIf { it.isFinite() && it > 0 }?.toBigDecimal()
        ?: amounts.fold(BigDecimal.ZERO) { sum, (_, grams) -> sum + grams }
    if (amounts.isEmpty() || weight.signum() <= 0) return null
    val nutrients = JSONObject()
    val micros = JSONObject()
    val complete = JSONObject()
    for (key in catalogMacroKeys + catalogMicroKeys) {
        val macro = key in catalogMacroKeys
        val values = amounts.mapNotNull { (food, grams) ->
            val value = if (macro && food.opt(key) is String) catalogAmount(food.optString(key)) else food.catalogValue(key)
            value?.let {
                val contribution = value.toBigDecimal().multiply(grams).movePointLeft(2)
                if (macro) contribution else contribution.setScale(3, RoundingMode.HALF_UP)
            }
        }
        if (values.isEmpty()) continue
        val sum = values.fold(BigDecimal.ZERO, BigDecimal::add).movePointRight(2)
        val precision = when {
            !macro -> 3
            key == "kcal" -> 1
            else -> 2
        }
        val amount = sum.divide(weight, precision, RoundingMode.HALF_UP).toDouble()
        if (!amount.isFinite()) continue
        if (macro) nutrients.put(key, amount) else {
            micros.put(key, amount)
            if (values.size == amounts.size) complete.put(key, true)
        }
    }
    return nutrients.put("micros", micros).put("micros_complete", complete)
}

internal fun consolidateRecipeIngredient(rows: List<RecipeIngredient>, added: RecipeIngredient): List<RecipeIngredient> {
    val index = rows.indexOfFirst { !it.staged && !added.staged && it.fromAI == added.fromAI &&
        it.food.diaryText("id") == added.food.diaryText("id") }
    if (index < 0) return rows + added
    return rows.toMutableList().apply {
        val row = get(index)
        set(index, row.withGrams(((row.grams ?: 0.0) + (added.grams ?: 0.0)).takeIf { it > 0 }))
    }
}

private val recipeAmountPattern = Regex("([+-]?[0-9]+(?:[.,][0-9]+)?)\\s*(kg|ml|grs|gramos|gr|g|l)\\b", RegexOption.IGNORE_CASE)
private val recipePlainAmount = Regex("([+-]?[0-9]+(?:[.,][0-9]+)?)\\b")
private val recipeUnsupportedUnit = Regex(
    "^(mg|mcg|µg|μg|ug|oz|fl\\s*oz|lb|lbs|tsp|tbsp|cups?|tazas?|cucharadas?|cucharaditas?|piezas?|pieces?)\\b",
    RegexOption.IGNORE_CASE
)

internal fun recipeSearchTerm(text: String): String =
    recipeAmountPattern.find(text)?.range?.let { text.replaceRange(it, " ").trim() } ?: text.trim()

internal fun explicitRecipeAmount(text: String): Pair<Double, String>? {
    val match = recipeAmountPattern.find(text) ?: return null
    val value = match.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
    return when (match.groupValues[2].lowercase()) {
        "kg" -> value * 1000 to "g"
        "l" -> value * 1000 to "ml"
        "ml" -> value to "ml"
        else -> value to "g"
    }
}

internal fun estimateCookedRecipeWeight(explicit: Pair<Double, String>?, estimate: Double?): Double? {
    if (explicit == null || explicit.first <= 0 || !explicit.first.isFinite()) {
        return estimate?.takeIf { it > 0 && it.isFinite() }
    }
    val (amount, unit) = explicit
    if (unit == "g") return amount
    val inferred = (estimate ?: return null) / amount
    if (inferred <= 0.5 || inferred >= 2 || !inferred.isFinite()) return null
    val density = catalogDensities.keys.minByOrNull { abs(it - inferred) }?.takeIf { abs(it - inferred) <= 0.015 } ?: inferred
    return catalogRound(amount * density, 0).takeIf { it.isFinite() && it > 0 }
}

internal data class RecipePasteLine(
    val line: String, val matches: List<JSONObject> = emptyList(), val ingredient: RecipeIngredient? = null,
    val message: String = "Revisa el nombre y la cantidad de esta línea."
)

internal fun recipePasteLine(line: String, catalog: List<JSONObject>, selected: JSONObject? = null): RecipePasteLine {
    val unresolved = RecipePasteLine(line)
    val explicit = recipeAmountPattern.find(line)
    val plain = recipePlainAmount.findAll(line).lastOrNull()
    val range = (explicit ?: plain)?.range ?: return unresolved
    val prefix = line.substring(0, range.first)
    val suffix = line.substring(range.last + 1)
    if (Regex("\\d\\s*/\\s*$").containsMatchIn(prefix) || Regex("^\\s*/\\s*\\d").containsMatchIn(suffix)) return unresolved
    if (explicit == null && (recipeUnsupportedUnit.containsMatchIn(suffix.trim()) ||
            (prefix.isNotBlank() && suffix.trim().firstOrNull()?.isLetter() == true))) return unresolved
    val amount = explicitRecipeAmount(line) ?: (plain?.groupValues?.get(1)?.let(::catalogAmount)
        ?.let { it to "g" }) ?: return unresolved
    if (amount.first <= 0 || !amount.first.isFinite()) return unresolved

    fun normalize(text: String) = diarySearchKey(text.replace(Regex("[,;:\\t]"), " "))
        .replace(Regex("\\s+"), " ").trim()
    val term = normalize(line.replaceRange(range, " "))
    if (term.isEmpty()) return unresolved
    val names = catalog.map { normalize(it.catalogName()) to it }.filter { it.first.isNotEmpty() }
    val matches = if (selected != null) listOf(selected) else {
        val exact = names.filter { (name) -> name == term }
        val prefixMatches = names.filter { (name) -> name.startsWith(term) || term.startsWith(name) }
        val contains = names.filter { (name) -> name.contains(term) || term.contains(name) }
        exact.ifEmpty { prefixMatches.ifEmpty { contains } }.map { it.second }
    }
    if (matches.size > 1) return unresolved.copy(matches = matches, message = "Elige el alimento para esta línea.")
    val food = matches.singleOrNull() ?: return unresolved
    val grams = catalogToGrams(amount.first, amount.second, food.diaryNumber("density_g_ml"))
        ?: return unresolved.copy(matches = matches, message = "Falta densidad. Corrige la cantidad a gramos o elige un alimento con densidad.")
    val canonical = if (amount.second == "g") grams else catalogRound(grams, 1)
    if (!canonical.isFinite() || canonical <= 0) return unresolved
    return unresolved.copy(matches = matches, ingredient = RecipeIngredient(
        food, amount = amount.first.displayValue(), unit = amount.second, canonical = canonical
    ))
}

internal fun recipeAiIngredients(result: JSONObject, foods: List<JSONObject>, aliases: JSONObject, unit: String): List<RecipeIngredient> {
    val ingredients = result.optJSONArray("ingredients").catalogObjects().take(15).mapNotNull { suggestion ->
        val name = suggestion.diaryText("name_es")?.trim()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
        val existing = aliases.diaryText(name.lowercase())?.let { id -> foods.firstOrNull { it.diaryText("id") == id } }
        val hint = suggestion.diaryText("db_match")?.trim()?.takeIf(String::isNotEmpty)
        val match = existing ?: hint?.let { text -> foods.filter { it.catalogName().trim().equals(text, true) }.singleOrNull() }
        val grams = suggestion.diaryNumber("grams")?.takeIf { it > 0 && it <= 2000 }
        val food = match ?: checkedFoodNumbers(suggestion).put("name", name).put("source", "gemini")
            .put("id", UUID.randomUUID().toString())
        RecipeIngredient(food, unit = unit, label = when {
            existing != null -> "alias"
            match != null -> "catálogo"
            else -> "IA"
        }, aiOrigin = name, usdaQuery = suggestion.optString("usda_query"), fromAI = true, staged = match == null)
            .withGrams(grams)
    }
    return ingredients.fold(emptyList(), ::consolidateRecipeIngredient)
}

internal fun localRecipeRevision(request: JSONObject): String = "local:" + request.getString("p_id")

internal fun projectRecipeSnapshot(
    base: JSONObject?, pending: List<JSONObject>, id: String, owner: String, catalog: List<JSONObject>
): JSONObject? {
    var snapshot = base
    val foods = catalog.associateBy { it.optString("id") }
    for (request in pending) {
        val body = request.optJSONObject("p_body") ?: continue
        when (request.optString("p_resource")) {
            "save_recipe_checked" -> {
                if ((body.diaryText("p_recipe_id") ?: body.diaryText("p_creation_id")) != id) continue
                val recipe = snapshot?.optJSONObject("recipe")?.copyCatalog() ?: catalogJson("id" to id, "owner" to owner)
                for (key in listOf("name", "source", "portions", "cooked_weight_g")) recipe.put(key, body.get("p_$key"))
                val previous = snapshot?.optJSONArray("items").catalogObjects().mapNotNull { item ->
                    item.optJSONObject("foods")?.let { food -> item.optString("food_id") to food }
                }.toMap()
                val items = body.optJSONArray("p_items").catalogObjects().map { item ->
                    val foodId = item.getString("food_id")
                    item.copyCatalog().put("recipe_id", id).put("foods", foods[foodId] ?: previous[foodId] ?: JSONObject.NULL)
                }
                snapshot = catalogJson("recipe" to recipe, "items" to JSONArray(items), "revision" to localRecipeRevision(request))
            }
            "delete_recipe_with_snapshot" -> if (body.diaryText("p_recipe_id") == id) snapshot = null
            "restore_recipe" -> {
                val restored = body.diaryText("p_snapshot")?.let(::JSONObject) ?: continue
                if (restored.optJSONObject("recipe")?.diaryText("id") == id) {
                    snapshot = restored.put("revision", localRecipeRevision(request))
                }
            }
        }
    }
    return snapshot
}
