package app.nutrimetry.android

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.pow

internal val catalogMacroKeys = diaryMacros.map { it.key }
internal val catalogMicroKeys = diaryMicros.map { it.key }
internal val catalogRequiredMicros = listOf("sodio_mg", "potasio_mg", "magnesio_mg")
internal val catalogFoodSources = mapOf(
    "manual" to "Manual", "etiqueta" to "Etiqueta", "gemini" to "IA",
    "off" to "OFF", "usda" to "USDA", "cronometer" to "Cronometer", "ia_personal" to "IA personal"
)
internal val catalogDensities = linkedMapOf(
    1.0 to "Agua, café, té o caldo", 1.03 to "Leche", 1.04 to "Jugo o refresco",
    1.05 to "Yogur bebible o licuado", 0.99 to "Bebida alcohólica", 0.92 to "Aceite", 1.4 to "Miel o jarabe"
)

internal fun catalogJson(vararg values: Pair<String, Any?>) = JSONObject().apply {
    for ((key, value) in values) put(key, value ?: JSONObject.NULL)
}

internal fun JSONArray?.catalogObjects(): List<JSONObject> =
    (0 until (this?.length() ?: 0)).mapNotNull { this?.optJSONObject(it) }

internal fun JSONArray?.catalogStrings(): List<String> =
    (0 until (this?.length() ?: 0)).mapNotNull { this?.opt(it) as? String }

internal fun JSONObject.catalogName() = optString("name")
internal fun JSONObject.catalogDisplayName() =
    listOfNotNull(diaryText("name"), diaryText("brand")).joinToString(" · ")

internal fun JSONObject.catalogValue(key: String): Double? =
    if (key in catalogMacroKeys) diaryNumber(key) else optJSONObject("micros")?.diaryNumber(key)

internal fun JSONObject.copyCatalog() = JSONObject(toString())
internal fun catalogDraftNumber(value: Double?) = value?.displayValue().orEmpty()

internal fun catalogRound(value: Double, digits: Int): Double {
    val factor = 10.0.pow(digits)
    return floor(value * factor + 0.5) / factor
}

internal fun catalogNumber(value: Double?, digits: Int = 2) =
    value?.let { catalogRound(it, digits).takeIf(Double::isFinite)?.displayValue() }.orEmpty()

internal fun catalogAmount(value: String): Double? = value.trim().replace(',', '.').toDoubleOrNull()
    ?.takeIf { it.isFinite() && it >= 0 }

internal fun catalogGramsPerUnit(unit: String, density: Double?): Double? = when (unit) {
    "g" -> 1.0
    "oz" -> 28.349523125
    "ml" -> density?.takeIf { it.isFinite() && it > 0 }
    "fl oz" -> density?.takeIf { it.isFinite() && it > 0 }?.times(29.5735295625)
    else -> null
}

internal fun catalogToGrams(amount: Double?, unit: String, density: Double?): Double? {
    val factor = catalogGramsPerUnit(unit, density) ?: return null
    return amount?.times(factor)?.takeIf { it.isFinite() && it > 0 }
}

internal data class CatalogPortion(
    val name: String = "", val grams: String = "", val unit: String? = null, val input: String? = null,
    val id: String = UUID.randomUUID().toString()
)

internal fun JSONObject.catalogPortions() = optJSONArray("portions").catalogObjects().map {
    CatalogPortion(it.catalogName(), catalogDraftNumber(it.diaryNumber("grams")))
}

internal fun catalogPortionsPayload(portions: List<CatalogPortion>) = JSONArray(portions.mapNotNull { portion ->
    val grams = catalogAmount(portion.grams)?.takeIf { it > 0 }
    if (portion.name.isBlank() || grams == null) null else catalogJson("name" to portion.name.trim(), "grams" to grams)
})

private val polyols = listOf("eritritol_g", "xilitol_g", "sorbitol_g", "maltitol_g", "manitol_g", "isomalt_g", "lactitol_g")

internal fun foodEnergy(food: JSONObject): Double {
    fun amount(key: String) = food.catalogValue(key) ?: 0.0
    val totalPolyols = amount("polioles_g").takeIf { it != 0.0 } ?: polyols.sumOf(::amount)
    return floor(amount("protein_g") * 4 + amount("carbs_g") * 4 + amount("fat_g") * 9 +
        amount("alcohol_g") * 7 - amount("fibra_g") * 2 - totalPolyols * 1.6 + 0.5)
}

internal data class FoodWarnings(val kcal: Boolean, val composition: Boolean, val component: String?) {
    val present get() = kcal || composition || component != null
}

private val foodComponents = listOf(
    Triple(listOf("grasa_sat_g", "grasa_trans_g"), "fat_g", "grasa saturada + trans supera la grasa total"),
    Triple(listOf("azucar_g"), "carbs_g", "azúcar supera los carbohidratos"),
    Triple(listOf("azucar_anadido_g"), "azucar_g", "azúcar añadido supera el azúcar total"),
    Triple(listOf("fibra_g"), "carbs_g", "fibra supera los carbohidratos"),
    Triple(listOf("polioles_g"), "carbs_g", "polialcoholes superan los carbohidratos"),
    Triple(polyols, "polioles_g", "los polialcoholes desglosados superan su total"),
    Triple(listOf("glucosa_g", "fructosa_g", "galactosa_g", "lactosa_g", "maltosa_g", "sacarosa_g"),
        "azucar_g", "los azúcares desglosados superan el azúcar total"),
    Triple(listOf("fibra_soluble_g", "fibra_insoluble_g"), "fibra_g", "fibra soluble + insoluble supera la fibra total"),
    Triple(listOf("grasa_sat_g", "grasa_trans_g", "grasa_mono_g", "grasa_poli_g"),
        "fat_g", "los tipos de grasa superan la grasa total"),
    Triple(listOf("ala_g", "epa_g", "dha_g"), "omega3_g", "ALA + EPA + DHA superan el omega-3 total"),
    Triple(listOf("la_g", "aa_g"), "omega6_g", "LA + AA superan el omega-6 total")
)

internal fun foodWarnings(food: JSONObject, normalized: JSONObject = food, maxima: JSONObject = contract("microMax")): FoodWarnings {
    val energy = foodEnergy(food)
    val kcal = food.diaryNumber("kcal")?.let { abs(it - energy) > maxOf(20.0, energy * 0.25) } == true &&
        catalogMacroKeys.drop(1).any { food.diaryNumber(it) != null }
    val macros = catalogMacroKeys.drop(1).map { normalized.diaryNumber(it) ?: 0.0 }
    val totalMass = macros.sum() + (normalized.catalogValue("alcohol_g") ?: 0.0) + (normalized.catalogValue("agua_ml") ?: 0.0)
    val composition = totalMass > 105 || macros.any { it > 100 } || maxima.keys().asSequence().any {
        (normalized.catalogValue(it) ?: 0.0) > (maxima.diaryNumber(it) ?: Double.POSITIVE_INFINITY)
    }
    val component = foodComponents.firstOrNull { (parts, total, _) ->
        val limit = normalized.catalogValue(total)
        limit != null && parts.mapNotNull(normalized::catalogValue).sum() > limit + 0.5
    }?.third
    return FoodWarnings(kcal, composition, component)
}

internal fun foodIssue(values: Map<String, Double>): String? {
    val macros = JSONObject(values.filterKeys { it in catalogMacroKeys })
    val food = macros.put("micros", JSONObject(values.filterKeys { it in catalogMicroKeys }))
    val warnings = foodWarnings(food, maxima = catalogJson("sodio_mg" to 40000, "potasio_mg" to 16000, "magnesio_mg" to 1200))
    return when {
        warnings.composition -> "Revisa los macros por 100 g."
        warnings.component != null -> warnings.component
        warnings.kcal -> "La energía declarada difiere de los macros."
        else -> null
    }
}

internal fun foodWarningPending(row: JSONObject): Boolean =
    row.diaryText("owner") != null && row.diaryText("reviewed_at") == null && foodWarnings(row).present

internal fun foodNutrientLabel(key: String): String = catalogTr(
    when (key) {
        "kcal" -> "Kcal"
        "protein_g" -> "Proteína"
        "carbs_g" -> "Carbs"
        "fat_g" -> "Grasa"
        else -> diaryMicros.firstOrNull { it.key == key }?.label ?: key
    }
)

internal fun catalogCheckedNumber(input: String, label: String, min: Double = 0.0): Double? {
    if (input.isBlank()) return null
    return catalogAmount(input)?.takeIf { it >= min }
        ?: throw IllegalArgumentException(catalogTr("Valor inválido") + " · " + label)
}

internal data class FoodDraft(
    val original: JSONObject = JSONObject(),
    val name: String = original.catalogName(),
    val brand: String = original.diaryText("brand").orEmpty(),
    val macros: Map<String, String> = catalogMacroKeys.associateWith { catalogDraftNumber(original.diaryNumber(it)) },
    val micros: Map<String, String> = original.optJSONObject("micros")?.let { values ->
        values.keys().asSequence().mapNotNull { key -> values.diaryNumber(key)?.let { key to it.displayValue() } }.toMap()
    }.orEmpty(),
    val portions: List<CatalogPortion> = original.catalogPortions(),
    val density: String = catalogDraftNumber(original.diaryNumber("density_g_ml")),
    val densitySelection: String = densityChoice(catalogAmount(density)),
    val basis: String = "100",
    val unit: String = "g",
    val source: String = original.diaryText("source") ?: "manual",
    val reviewed: Boolean = original.diaryText("reviewed_at") != null
) {
    val editing get() = original.diaryText("id") != null
    val base get() = editing && original.diaryText("owner") == null
    val densityValue get() = catalogAmount(density)?.takeIf { it > 0 }
    val grams get() = catalogToGrams(if (basis.isBlank() && unit == "g") 100.0 else catalogAmount(basis), unit, densityValue)
        ?.takeIf { (100.0 / it).isFinite() }

    fun entered() = JSONObject(macros.mapNotNull { (key, raw) -> catalogAmount(raw)?.let { key to it } }.toMap())
        .put("micros", JSONObject(micros.mapNotNull { (key, raw) -> catalogAmount(raw)?.let { key to it } }.toMap()))

    fun warnings(): FoodWarnings {
        val raw = entered()
        return foodWarnings(raw, grams?.let { normalizeFood(raw, it) } ?: raw)
    }

    fun payload(reviewAt: String? = null): JSONObject {
        require(name.isNotBlank()) { catalogTr("Escribe el nombre del alimento.") }
        val equivalent = requireNotNull(grams) {
            catalogTr(if (unit == "ml") "Indica una base y una densidad válidas para convertir ml a gramos."
            else "Indica una cantidad base mayor que cero.")
        }
        val densityValue = catalogCheckedNumber(density, catalogTr("Densidad"), 0.000001)
        val raw = catalogJson()
        for (key in catalogMacroKeys) {
            val value = catalogCheckedNumber(macros[key].orEmpty(), foodNutrientLabel(key))
            if (key != "kcal" && value == null) {
                error(catalogTr("Falta %n. Usa 0 solo cuando esté declarado.").replace("%n", foodNutrientLabel(key)))
            }
            if (value != null) raw.put(key, value)
        }
        val nutrients = catalogJson()
        micros.forEach { (key, value) -> catalogCheckedNumber(value, foodNutrientLabel(key))?.let { nutrients.put(key, it) } }
        raw.put("micros", nutrients)
        if (!raw.has("kcal")) {
            val estimated = foodEnergy(raw)
            require(estimated.isFinite() && estimated >= 0) { catalogTr("Indica las kcal declaradas y verifica macros y fibra.") }
            raw.put("kcal", estimated)
        }
        val normalized = normalizeFood(raw, equivalent)
        require(catalogMacroKeys.all(normalized::has) &&
            normalized.optJSONObject("micros")?.length() == nutrients.length()) { catalogTr("Valores nutricionales fuera de rango.") }
        return normalized.put("name", name.trim()).put("brand", brand.trim().ifEmpty { null } ?: JSONObject.NULL)
            .put("density_g_ml", densityValue ?: JSONObject.NULL).put("portions", catalogPortionsPayload(portions))
            .put("source", source).put("reviewed_at", reviewAt ?: JSONObject.NULL)
    }

    fun withLookup(row: JSONObject, newSource: String, per: String): FoodDraft {
        val chosenDensity = row.diaryNumber("density_g_ml")?.takeIf { it > 0 }?.let { estimate ->
            catalogDensities.keys.minByOrNull { abs(it - estimate) }?.takeIf { abs(it - estimate) <= 0.015 } ?: estimate
        } ?: densityValue
        val values = checkedFoodNumbers(row)
        return copy(
            name = row.diaryText("name") ?: name,
            brand = row.diaryText("brand") ?: brand,
            macros = catalogMacroKeys.associateWith { catalogDraftNumber(values.diaryNumber(it)) },
            micros = catalogMicroKeys.mapNotNull { key -> values.catalogValue(key)?.let { key to it.displayValue() } }.toMap(),
            density = catalogDraftNumber(chosenDensity),
            densitySelection = densityChoice(chosenDensity),
            source = newSource, basis = "100", unit = if (per == "100ml") "ml" else "g", reviewed = false
        )
    }
}

private fun densityChoice(value: Double?): String = when {
    value == null || value <= 0 -> ""
    value in catalogDensities -> value.displayValue()
    else -> "other"
}

private fun normalizeFood(food: JSONObject, grams: Double): JSONObject {
    if (grams == 100.0) return food.copyCatalog()
    val factor = 100 / grams
    fun scale(value: Double?, digits: Int) = value?.times(factor)?.takeIf(Double::isFinite)
        ?.let { catalogRound(it, digits).takeIf(Double::isFinite) ?: it }
    val macros = catalogMacroKeys.mapNotNull { key -> scale(food.diaryNumber(key), if (key == "kcal") 1 else 2)?.let { key to it } }.toMap()
    val micro = food.optJSONObject("micros") ?: JSONObject()
    val micros = micro.keys().asSequence().mapNotNull { key -> scale(micro.diaryNumber(key), 3)?.let { key to it } }.toMap()
    return JSONObject(macros).put("micros", JSONObject(micros))
}

internal fun checkedFoodNumbers(row: JSONObject): JSONObject = row.copyCatalog().apply {
    for (key in catalogMacroKeys) {
        val value = row.diaryNumber(key)
        if (value == null || value < 0.0) remove(key) else put(key, value)
    }
    val micros = catalogMicroKeys.mapNotNull { key -> row.catalogValue(key)?.takeIf { it >= 0.0 }?.let { key to it } }
    put("micros", JSONObject(micros.toMap()))
}

internal data class FoodImportRow(val label: String, val payload: JSONObject?, val warnings: List<String>)

internal val foodCsvHeaders = listOf("name", "brand") + catalogMacroKeys +
    listOf("density_g_ml", "source") + catalogMicroKeys

internal fun prepareFoodImport(text: String): List<FoodImportRow> {
    if (text.isBlank()) return emptyList()
    val lines = parseCsv(text)
    if (lines.isEmpty()) return emptyList()
    val headers = lines.first().map { it.trim().removePrefix("\uFEFF").lowercase() }
    require(headers.toSet().size == headers.size) { catalogTr("El CSV tiene columnas duplicadas.") }
    return lines.drop(1).filter { cells -> cells.any(String::isNotBlank) }.map { cells ->
        val row = headers.zip(cells).toMap()
        val name = row["name"].orEmpty().trim()
        try {
            require(cells.size == headers.size) { catalogTr("La fila no coincide con las columnas del CSV.") }
            val payload = FoodDraft(name = name, brand = row["brand"].orEmpty(),
                macros = row.filterKeys { it in catalogMacroKeys }, micros = row.filterKeys { it in catalogMicroKeys },
                density = row["density_g_ml"].orEmpty(), source = row["source"].orEmpty().trim().ifEmpty { "manual" })
                .payload()
            val alerts = foodWarnings(payload)
            FoodImportRow("$name · ${catalogNumber(payload.diaryNumber("kcal"), 1)} kcal", payload,
                listOfNotNull("kcal".takeIf { alerts.kcal }, "macros".takeIf { alerts.composition }, "componentes".takeIf { alerts.component != null }))
        } catch (error: IllegalArgumentException) {
            FoodImportRow(name.ifEmpty { catalogTr("(sin nombre)") }, null, listOf(error.message.orEmpty()))
        } catch (error: IllegalStateException) {
            FoodImportRow(name.ifEmpty { catalogTr("(sin nombre)") }, null, listOf(error.message.orEmpty()))
        }
    }
}

internal fun catalogMutation(
    kind: String, resource: String, body: Any? = null, filter: JSONObject = JSONObject(),
    expected: JSONObject? = null, id: String = UUID.randomUUID().toString()
) = catalogJson("p_kind" to kind, "p_resource" to resource, "p_body" to body,
    "p_filter" to filter, "p_expected" to expected, "p_id" to id)

internal fun foodGuard(row: JSONObject): JSONObject {
    val keys = catalogMacroKeys + listOf("name", "brand", "micros", "portions", "density_g_ml", "source", "reviewed_at")
    return JSONObject(keys.filter(row::has).associateWith { row.get(it) })
}

internal fun catalogFoodWrite(draft: FoodDraft, owner: String, reviewAt: Instant?, creationId: String, attemptId: String): JSONObject {
    val payload = draft.payload(reviewAt?.toString())
    return if (draft.editing && draft.original.diaryText("owner") == owner) {
        catalogMutation("update", "foods", payload, catalogJson("id" to "eq.${draft.original.getString("id")}"),
            foodGuard(draft.original), attemptId)
    } else catalogMutation("insert", "foods", payload.put("id", creationId).put("owner", owner).put("created_at", Instant.now().toString()), id = attemptId)
}

internal fun catalogSameValue(first: Any?, second: Any?): Boolean = when {
    first == null || first == JSONObject.NULL -> second == null || second == JSONObject.NULL
    first is Number && second is Number -> first.toDouble() == second.toDouble()
    first is JSONObject && second is JSONObject -> first.length() == second.length() &&
        first.keys().asSequence().all { second.has(it) && catalogSameValue(first.opt(it), second.opt(it)) }
    first is JSONArray && second is JSONArray -> first.length() == second.length() &&
        (0 until first.length()).all { catalogSameValue(first.opt(it), second.opt(it)) }
    else -> first == second
}

internal fun catalogTr(text: String): String {
    val translated = tr(text)
    return if (nutriLanguage == "en" && translated == text) catalogEnglish[text] ?: text else translated
}

private val catalogEnglish = mapOf(
    "%a · falta %b. Completa los datos o elige un alimento del catálogo." to "%a · %b is missing. Complete the values or choose a food from your catalog.",
    "Alimento no disponible" to "Food unavailable",
    "Cantidad inválida" to "Invalid quantity",
    "Densidad" to "Density",
    "El CSV tiene columnas duplicadas." to "The CSV has duplicate columns.",
    "El archivo debe estar en UTF-8." to "The file must use UTF-8.",
    "El ingrediente nuevo necesita un nombre." to "Name the new ingredient.",
    "El servidor no confirmó el cambio." to "The server did not confirm the change.",
    "El servidor no confirmó todos los alimentos." to "The server did not confirm every food.",
    "El servidor no identificó la receta guardada." to "The server did not identify the saved recipe.",
    "Elegir foto" to "Choose photo",
    "Escribe el nombre del alimento." to "Enter the food name.",
    "Falta %n. Usa 0 solo cuando esté declarado." to "%n is missing. Enter 0 only if the source reports zero.",
    "Indica las kcal declaradas y verifica macros y fibra." to "Enter the reported kcal and check the macros and fiber.",
    "Ingresa un nombre y al menos un ingrediente." to "Enter a name and at least one ingredient.",
    "La IA no devolvió ingredientes válidos." to "AI returned no valid ingredients.",
    "La fila no coincide con las columnas del CSV." to "The row does not match the CSV columns.",
    "Los datos cambiaron en otro dispositivo. Vuelve a cargar e inténtalo de nuevo." to "The data changed on another device. Reload and try again.",
    "No se pudo descargar la plantilla." to "Could not download the template.",
    "Reintenta el guardado anterior antes de cambiar el borrador." to "Retry the previous save before changing the draft.",
    "Respuesta de IA inválida." to "Invalid AI response.",
    "Seleccionado" to "Selected",
    "Valor inválido" to "Invalid value",
    "Vector de búsqueda inválido." to "Invalid search vector.",
    "Sin copia local. Conéctate para cargar el catálogo." to "No local copy. Connect to load the catalog.",
    "No se pudo abrir la receta." to "Could not open the recipe.",
    "No se pudo borrar la receta." to "Could not delete the recipe.",
    "No se pudo guardar el alimento." to "Could not save the food.",
    "No se pudo guardar el favorito." to "Could not save the favorite.",
    "No se pudo guardar el alias." to "Could not save the alias.",
    "No se pudo restaurar." to "Could not restore the item.",
    "Alimento del catálogo base — al guardar se creará tu propia copia." to "Saving a food from the base catalog creates your own copy.",
    "Los datos cambiaron en otra sesión." to "The data changed in another session."
)
