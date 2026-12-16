package app.nutrimetry.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Base64
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.sqrt

internal fun validCatalogEan(code: String): Boolean {
    if (code.length !in setOf(8, 12, 13, 14) || code.any { it !in '0'..'9' }) return false
    return code.reversed().mapIndexed { index, digit -> (digit - '0') * if (index % 2 == 0) 1 else 3 }.sum() % 10 == 0
}

internal fun enteredFoodBarcode(text: String): String? {
    val digits = text.filterNot { it.isWhitespace() || it == '-' }
    if (digits.length !in 8..14 || digits.any { it !in '0'..'9' }) return null
    require(validCatalogEan(digits)) { catalogTr("Código de barras inválido: dígito verificador no coincide, revísalo") }
    return digits
}

internal fun foodCatalogIdentity(entered: String?, extracted: String): Pair<String?, Boolean> {
    val detected = extracted.takeIf(::validCatalogEan)
    val conflict = entered != null && detected != null && entered.trimStart('0') != detected.trimStart('0')
    return if (conflict) null to true else (entered ?: detected) to false
}

internal fun photoMatchesOFF(photo: JSONObject, off: JSONObject): Boolean =
    listOf("name", "brand").all { key ->
        fun normalize(row: JSONObject) = diarySearchKey(row.optString(key))
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
        val value = normalize(photo)
        value.isNotEmpty() && value == normalize(off)
    }

internal data class ResolvedFood(val row: JSONObject, val source: String, val basis: String, val mismatch: List<String> = emptyList())

internal fun resolveFoodSources(generated: JSONObject, off: JSONObject?): ResolvedFood {
    val ai = checkedFoodNumbers(generated)
    val basis = if (ai.optString("basis") == "100ml") "100ml" else "100g"
    val catalog = off?.let(::checkedFoodNumbers)
    val sameBasis = catalog?.optString("per") == basis
    if (ai.optString("mode") == "etiqueta") {
        val mismatch = if (catalog == null || !sameBasis) emptyList() else (catalogMacroKeys + catalogMicroKeys).filter { key ->
            val a = ai.catalogValue(key)
            val b = catalog.catalogValue(key)
            a != null && b != null && maxOf(a, b) > 5 && abs(a - b) / maxOf(a, b) > 0.25
        }
        if (catalog != null) fillCatalogFood(ai, catalog, if (sameBasis) catalogMicroKeys else emptyList(), sameBasis)
        return ResolvedFood(ai, "etiqueta", basis, mismatch)
    }
    if (catalog != null) {
        if (sameBasis) fillCatalogFood(catalog, ai, catalogRequiredMicros, true)
        if (catalog.optString("per") == "100ml") ai.diaryNumber("density_g_ml")?.takeIf { it > 0 }
            ?.let { catalog.put("density_g_ml", it) }
        return ResolvedFood(catalog, "off", catalog.optString("per"))
    }
    return ResolvedFood(ai, "gemini", basis)
}

private fun fillCatalogFood(preferred: JSONObject, fallback: JSONObject, keys: List<String>, macros: Boolean) {
    for (key in listOf("name", "brand")) {
        if (preferred.diaryText(key) == null) fallback.diaryText(key)?.let { preferred.put(key, it) }
    }
    if (macros) for (key in catalogMacroKeys) {
        if (!preferred.has(key)) fallback.diaryNumber(key)?.let { preferred.put(key, it) }
    }
    val micros = preferred.getJSONObject("micros")
    for (key in keys) if (!micros.has(key)) fallback.catalogValue(key)?.let { micros.put(key, it) }
}

internal fun catalogEncode(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

private const val FOOD_COLUMNS = "id,owner,name,brand,kcal,protein_g,carbs_g,fat_g,micros,portions,density_g_ml,source,reviewed_at,created_at"

internal suspend fun searchCatalogNames(store: Store, table: String, query: String, limit: Int? = null): List<JSONObject> {
    require(table == "foods" || table == "recipes")
    val term = query.trim().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_").replace("*", "\\*")
    val criteria = buildList {
        add("name=${catalogEncode("ilike.%$term%")}")
        add("order=name.asc,id.asc")
        if (table == "foods") add("select=$FOOD_COLUMNS")
        if (limit != null) add("limit=$limit")
    }.joinToString("&")
    val rows = store.get(table, criteria)
    return if (table == "foods") rows.filterNot(::isDiaryWaterSentinel) else rows
}

internal suspend fun foodEmbedding(store: Store, text: String): String {
    val payload = catalogJson("content" to catalogJson("parts" to JSONArray(listOf(catalogJson("text" to text)))),
        "outputDimensionality" to 768)
    val result = store.ai(catalogJson("kind" to "embed", "model" to "gemini-embedding-001", "payload" to payload))
    val values = result.getJSONObject("embedding").getJSONArray("values")
    require(values.length() == 768) { catalogTr("Vector de búsqueda inválido.") }
    val vector = List(768) { values.getDouble(it) }
    val length = sqrt(vector.sumOf { it * it })
    require(length.isFinite() && length > 0) { catalogTr("Vector de búsqueda inválido.") }
    return vector.joinToString(",", "[", "]") { (it / length).toString() }
}

internal suspend fun indexCatalogFood(store: Store, saved: JSONObject, owner: String) {
    val name = saved.catalogName()
    val brand = saved.diaryText("brand")
    val vector = foodEmbedding(store, listOfNotNull(name, brand).joinToString(" "))
    coroutineContext.ensureActive()
    if (store.owner != owner) throw CancellationException()
    val match = "id=eq.${saved.getString("id")}&name=${catalogEncode("eq.$name")}&brand=" +
        (brand?.let { catalogEncode("eq.$it") } ?: "is.null")
    store.write("foods", "PATCH", match, catalogJson("embedding" to vector))
}

internal suspend fun searchSemanticFoods(store: Store, query: String): List<JSONObject> {
    val owner = store.owner
    val vector = foodEmbedding(store, query)
    coroutineContext.ensureActive()
    if (owner != store.owner) throw CancellationException()
    return JSONArray(store.rpc("match_foods", catalogJson("q" to vector, "n" to 8, "max_dist" to 0.65)))
        .catalogObjects().filterNot(::isDiaryWaterSentinel)
}

private suspend fun catalogHttp(url: String): JSONObject = withContext(Dispatchers.IO) {
    val connection = URL(url).openConnection() as HttpURLConnection
    try {
        connection.connectTimeout = 15000
        connection.readTimeout = 20000
        connection.setRequestProperty("User-Agent", "Nutrimetry/1.0 (https://nutri.vryahn.com)")
        check(connection.responseCode in 200..299)
        connection.inputStream.bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
    } finally {
        connection.disconnect()
    }
}

internal suspend fun fetchCatalogOFF(code: String): JSONObject {
    require(validCatalogEan(code))
    val result = catalogHttp("https://world.openfoodfacts.org/api/v2/product/$code.json?fields=product_name,brands,nutriments,nutrition_data_per,additives_tags")
    check(result.optInt("status") != 0)
    return mapCatalogOFF(result.getJSONObject("product"))
}

internal fun mapCatalogOFF(product: JSONObject): JSONObject {
    val raw = product.optJSONObject("nutriments") ?: JSONObject()
    fun value(key: String) = raw.diaryNumber(key + "_100g")?.takeIf { it >= 0 }
    val micros = JSONObject()
    val record = catalogJson(
        "name" to product.optString("product_name"), "brand" to product.optString("brands").substringBefore(',').trim(),
        "per" to if (product.optString("nutrition_data_per") == "100ml") "100ml" else "100g",
        "source" to "off", "micros" to micros
    )
    fun put(row: JSONObject, key: String, amount: Double?, digits: Int, multiplier: Int = 1) {
        amount?.let { catalogRound(it * multiplier, digits).takeIf(Double::isFinite) }?.let { row.put(key, it) }
    }
    put(record, "kcal", value("energy-kcal") ?: value("energy")?.div(4.184), 1)
    for ((key, label) in mapOf("protein_g" to "proteins", "carbs_g" to "carbohydrates", "fat_g" to "fat")) {
        put(record, key, value(label), 2)
    }
    val grams = mapOf(
        "grasa_sat_g" to "saturated-fat", "grasa_trans_g" to "trans-fat", "azucar_g" to "sugars",
        "fibra_g" to "fiber", "polioles_g" to "polyols", "almidon_g" to "starch",
        "fructosa_g" to "fructose", "glucosa_g" to "glucose", "sacarosa_g" to "sucrose",
        "maltosa_g" to "maltose", "lactosa_g" to "lactose", "grasa_mono_g" to "monounsaturated-fat",
        "grasa_poli_g" to "polyunsaturated-fat", "omega3_g" to "omega-3-fat", "omega6_g" to "omega-6-fat"
    )
    for ((key, label) in grams) put(micros, key, value(label), if (key.startsWith("omega")) 3 else 2)
    val miligrams = mapOf("potasio_mg" to "potassium", "magnesio_mg" to "magnesium", "calcio_mg" to "calcium",
        "hierro_mg" to "iron", "cafeina_mg" to "caffeine")
    for ((key, label) in miligrams) put(micros, key, value(label), if (key == "hierro_mg") 2 else 1, 1000)
    put(micros, "sodio_mg", value("sodium") ?: value("salt")?.div(2.5), 1, 1000)
    val sweeteners = mapOf(
        "e420" to "sorbitol", "e421" to "manitol", "e953" to "isomalt", "e965" to "maltitol",
        "e966" to "lactitol", "e967" to "xilitol", "e968" to "eritritol", "e964" to "poliglicitol",
        "e950" to "acesulfamo K", "e951" to "aspartamo", "e952" to "ciclamato", "e954" to "sacarina",
        "e955" to "sucralosa", "e956" to "alitamo", "e957" to "taumatina", "e959" to "neohesperidina DC",
        "e960" to "glucósidos de esteviol", "e961" to "neotamo", "e962" to "sal de aspartamo-acesulfamo", "e969" to "advantamo"
    )
    val codes = product.optJSONArray("additives_tags").catalogStrings().mapNotNull { Regex("e[0-9]{3}").find(it.lowercase())?.value }
    return record.put("sweeteners", JSONArray(codes.distinct().mapNotNull { code ->
        sweeteners[code]?.let { catalogJson("name" to it, "code" to code.uppercase()) }
    }))
}

private val fdcNutrients = mapOf(
    1003 to "protein_g", 1005 to "carbs_g", 1004 to "fat_g", 1258 to "grasa_sat_g",
    1257 to "grasa_trans_g", 2000 to "azucar_g", 1235 to "azucar_anadido_g", 1079 to "fibra_g",
    1093 to "sodio_mg", 1092 to "potasio_mg", 1090 to "magnesio_mg", 1087 to "calcio_mg",
    1089 to "hierro_mg", 1051 to "agua_ml", 1018 to "alcohol_g", 1253 to "colesterol_mg",
    1106 to "vit_a_mcg", 1162 to "vit_c_mg", 1114 to "vit_d_mcg", 1109 to "vit_e_mg",
    1185 to "vit_k_mcg", 1165 to "vit_b1_mg", 1166 to "vit_b2_mg", 1167 to "vit_b3_mg",
    1170 to "vit_b5_mg", 1175 to "vit_b6_mg", 1176 to "vit_b7_mcg", 1177 to "vit_b9_mcg",
    1178 to "vit_b12_mcg", 1180 to "colina_mg", 1095 to "zinc_mg", 1091 to "fosforo_mg",
    1103 to "selenio_mcg", 1098 to "cobre_mg", 1101 to "manganeso_mg", 1100 to "yodo_mcg",
    1096 to "cromo_mcg", 1102 to "molibdeno_mcg", 1099 to "fluoruro_mcg", 1107 to "beta_caroteno_mcg",
    1122 to "licopeno_mcg", 1123 to "luteina_zeaxantina_mcg", 1007 to "ceniza_g", 1009 to "almidon_g",
    1010 to "sacarosa_g", 1011 to "glucosa_g", 1012 to "fructosa_g", 1075 to "galactosa_g",
    1013 to "lactosa_g", 1014 to "maltosa_g", 1057 to "cafeina_mg", 1058 to "teobromina_mg",
    1105 to "retinol_mcg", 1108 to "alfa_caroteno_mcg", 1120 to "beta_criptoxantina_mcg", 1125 to "tocoferol_beta_mg",
    1126 to "tocoferol_gamma_mg", 1127 to "tocoferol_delta_mg", 1283 to "fitosteroles_mg", 1292 to "grasa_mono_g",
    1293 to "grasa_poli_g", 1404 to "ala_g", 1278 to "epa_g", 1272 to "dha_g",
    1269 to "la_g", 1271 to "aa_g", 1210 to "triptofano_g", 1211 to "treonina_g",
    1212 to "isoleucina_g", 1213 to "leucina_g", 1214 to "lisina_g", 1215 to "metionina_g",
    1216 to "cistina_g", 1217 to "fenilalanina_g", 1218 to "tirosina_g", 1219 to "valina_g",
    1220 to "arginina_g", 1221 to "histidina_g", 1222 to "alanina_g", 1223 to "acido_aspartico_g",
    1224 to "acido_glutamico_g", 1225 to "glicina_g", 1226 to "prolina_g", 1227 to "serina_g",
    1228 to "hidroxiprolina_g",
)

internal suspend fun searchCatalogFDC(store: Store, query: String): List<JSONObject> {
    if (query.isBlank() || store.anonymous) return emptyList()
    return store.ai(catalogJson("kind" to "usda", "model" to "search", "payload" to catalogJson("query" to query)))
        .optJSONArray("foods").catalogObjects().filter { row ->
            row.optInt("fdcId") > 0 && row.optString("dataType") in setOf("", "Foundation", "SR Legacy")
        }.distinctBy { it.optInt("fdcId") }.take(6)
}

internal suspend fun fetchCatalogFDC(store: Store, id: Int): JSONObject {
    require(id > 0)
    return mapCatalogFDC(store.ai(catalogJson("kind" to "usda", "model" to "food", "payload" to catalogJson("fdcId" to id))))
}

internal fun mapCatalogFDC(data: JSONObject): JSONObject {
    val micros = JSONObject()
    val food = catalogJson("source" to "usda", "name" to data.optString("description"), "brand" to "", "micros" to micros)
    val energy = mapOf(1008 to 3, 2048 to 2, 2047 to 1)
    var energyRank = 0
    for (row in data.optJSONArray("foodNutrients").catalogObjects()) {
        val amount = row.diaryNumber("amount")?.takeIf { it >= 0 } ?: continue
        val nutrient = row.optJSONObject("nutrient") ?: continue
        val id = nutrient.optInt("id")
        val unit = nutrient.optString("unitName").lowercase().replace("ug", "µg").replace("mcg", "µg")
        val rank = energy[id] ?: 0
        if (rank > energyRank && unit == "kcal") {
            catalogRound(amount, 1).takeIf(Double::isFinite)?.let { food.put("kcal", it); energyRank = rank }
        }
        val key = fdcNutrients[id] ?: continue
        val macro = key in catalogMacroKeys
        val desired = if (macro) "g" else diaryMicros.firstOrNull { it.key == key }?.unit
        val converted = when {
            unit == desired || (unit == "g" && desired == "ml") -> amount
            (unit == "g" && desired == "mg") || (unit == "mg" && desired == "µg") -> amount * 1000
            else -> continue
        }
        val value = catalogRound(converted, if (macro) 2 else 3).takeIf(Double::isFinite) ?: continue
        if (macro) food.put(key, value) else micros.put(key, value)
    }
    return food
}

internal suspend fun translateCatalogFDC(name: String, english: Boolean): String {
    if (english || name.isBlank()) return name
    val result = catalogTry {
        catalogHttp("https://api.mymemory.translated.net/get?q=${catalogEncode(name)}&langpair=en%7Ces")
    }
    return if (result?.optInt("responseStatus") == 200) {
        result.optJSONObject("responseData")?.diaryText("translatedText") ?: name
    } else name
}

internal suspend fun <T> catalogTry(action: suspend () -> T): T? = try {
    action()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}

private fun schemaType(type: String, nullable: Boolean = false) =
    catalogJson("type" to type).apply { if (nullable) put("nullable", true) }

private fun schemaObject(properties: Map<String, JSONObject>, required: List<String> = emptyList()) =
    catalogJson("type" to "OBJECT", "properties" to JSONObject(properties), "required" to JSONArray(required))

private fun catalogSchema(recipe: Boolean): JSONObject {
    val macros = catalogMacroKeys.associateWith { schemaType("NUMBER", true) }
    val micros = catalogMicroKeys.associateWith { schemaType("NUMBER", true) }
    return if (!recipe) {
        schemaObject(macros + mapOf("micros" to schemaObject(micros, catalogMicroKeys),
            "mode" to schemaType("STRING"), "basis" to schemaType("STRING"), "ean" to schemaType("STRING", true),
            "confidence" to schemaType("STRING"), "usda_query" to schemaType("STRING", true),
            "name" to schemaType("STRING"), "brand" to schemaType("STRING", true),
            "density_g_ml" to schemaType("NUMBER", true)), listOf("mode", "name", "micros"))
    } else {
        val ingredient = schemaObject(macros + mapOf("micros" to schemaObject(micros),
            "name_es" to schemaType("STRING"), "grams" to schemaType("NUMBER"),
            "db_match" to schemaType("STRING", true), "usda_query" to schemaType("STRING", true)), listOf("name_es", "grams"))
        schemaObject(mapOf("name" to schemaType("STRING"), "confidence" to schemaType("STRING"),
            "total_weight_g" to schemaType("NUMBER", true), "kcal_total_estimate" to schemaType("NUMBER", true),
            "ingredients" to catalogJson("type" to "ARRAY", "items" to ingredient)), listOf("name", "ingredients"))
    }
}

private fun standardCatalogSchema(schema: JSONObject): JSONObject = schema.copyCatalog().apply {
    val kind = schema.optString("type").lowercase()
    put("type", if (schema.optBoolean("nullable")) JSONArray(listOf(kind, "null")) else kind)
    remove("nullable")
    schema.optJSONObject("properties")?.let { raw ->
        val keys = raw.keys().asSequence().toList()
        put("properties", JSONObject(keys.associateWith { standardCatalogSchema(raw.getJSONObject(it)) }))
        put("required", JSONArray(keys.sorted()))
        put("additionalProperties", false)
    }
    schema.optJSONObject("items")?.let { put("items", standardCatalogSchema(it)) }
}

internal suspend fun estimateCatalogAI(
    store: Store, recipe: Boolean, text: String, images: List<ByteArray>, english: Boolean,
    catalogNames: List<String> = emptyList()
): JSONObject {
    if (store.anonymous) return catalogDemoAi(recipe, english)
    val owner = requireNotNull(store.owner) { catalogTr("Sesión requerida.") }
    val prompt = contract("prompts").getString(if (recipe) "recipe" else "food")
        .replace("{{name_lang}}", if (english) "in English" else "en español")
        .replace("{{catalog}}", catalogNames.joinToString(", ").ifBlank { "(vacío)" })
    val description = text.trim().ifEmpty { "Analiza las imágenes." }
    val jpeg = images.take(2).map { Base64.getEncoder().encodeToString(it) }
    val schema = catalogSchema(recipe)
    val geminiParts = JSONArray(listOf(catalogJson("text" to description)) + jpeg.map {
        catalogJson("inline_data" to catalogJson("mime_type" to "image/jpeg", "data" to it))
    })
    val mistralParts = JSONArray(listOf(catalogJson("type" to "text", "text" to description)) + jpeg.map {
        catalogJson("type" to "image_url", "image_url" to "data:image/jpeg;base64,$it")
    })

    var failure: Exception? = null
    val deadline = System.nanoTime() + 90_000_000_000L
    for (model in listOf("gemini-3.8-flash", "gemini-3.6-flash", "gemini-2.5-flash", "mistral-small-latest")) {
        coroutineContext.ensureActive()
        if (owner != store.owner) throw CancellationException()
        if (System.nanoTime() >= deadline) break
        val gemini = model.startsWith("gemini")
        val kind = if (gemini) "gemini" else "mistral"
        val payload = if (gemini) catalogJson(
            "systemInstruction" to catalogJson("parts" to JSONArray(listOf(catalogJson("text" to prompt)))),
            "contents" to JSONArray(listOf(catalogJson("parts" to geminiParts))),
            "generationConfig" to catalogJson("response_mime_type" to "application/json", "response_schema" to schema,
                "temperature" to 0, "mediaResolution" to "MEDIA_RESOLUTION_HIGH")
        ) else catalogJson(
            "model" to model, "temperature" to 0,
            "messages" to JSONArray(listOf(catalogJson("role" to "system", "content" to prompt),
                catalogJson("role" to "user", "content" to mistralParts))),
            "response_format" to catalogJson("type" to "json_schema", "json_schema" to catalogJson("name" to "nutri",
                "strict" to true, "schema" to standardCatalogSchema(schema)))
        )
        try {
            val result = store.ai(catalogJson("kind" to kind, "model" to model, "payload" to payload))
            if (owner != store.owner) throw CancellationException()
            val json = if (gemini) result.getJSONArray("candidates").getJSONObject(0).getJSONObject("content")
                .getJSONArray("parts").catalogObjects().joinToString("") { it.optString("text") }
            else result.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
            val record = JSONObject(json)
            require(if (recipe) record.optJSONArray("ingredients")?.length()?.let { it > 0 } == true
                else record.optString("mode") in setOf("estimacion", "etiqueta")) { catalogTr("Respuesta de IA inválida.") }
            return record.put("ai_model", "$kind:$model")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failure = error
        }
    }
    throw IllegalStateException(catalogTr("No se pudo obtener datos. Revisa la conexión o intenta con otra descripción/foto."), failure)
}

private fun catalogDemoAi(recipe: Boolean, english: Boolean): JSONObject {
    if (!recipe) return JSONObject("""{"mode":"estimacion","basis":"100g","confidence":"media","name":"Yogur griego natural","kcal":94.5,"protein_g":8.8,"carbs_g":4.8,"fat_g":4.3,"micros":{"grasa_sat_g":2.5,"azucar_g":4,"sodio_mg":45,"potasio_mg":141,"magnesio_mg":11,"calcio_mg":111},"demo":true}""")
        .apply { if (english) put("name", "Greek yogurt, plain") }
    val data = JSONObject("""
        {"name":"Avena con plátano y chía","confidence":"media","total_weight_g":560,"kcal_total_estimate":620,"ingredients":[
        {"name_es":"Avena, cocida","grams":250,"kcal":71,"protein_g":2.5,"carbs_g":12,"fat_g":1.5,"micros":{"fibra_g":1.7,"sodio_mg":4,"potasio_mg":61,"magnesio_mg":27}},
        {"name_es":"Leche entera","grams":200,"kcal":61,"protein_g":3.2,"carbs_g":4.8,"fat_g":3.3,"micros":{"calcio_mg":113,"sodio_mg":43,"potasio_mg":132,"azucar_g":4.8}},
        {"name_es":"Plátano, crudo","grams":100,"kcal":89,"protein_g":1.1,"carbs_g":22.8,"fat_g":0.3,"micros":{"fibra_g":2.6,"azucar_g":12.2,"potasio_mg":358,"magnesio_mg":27}},
        {"name_es":"Semilla de chía","grams":15,"kcal":486,"protein_g":16.5,"carbs_g":42.1,"fat_g":30.7,"micros":{"fibra_g":34.4,"calcio_mg":631,"magnesio_mg":335,"potasio_mg":407}}],"demo":true}
    """.trimIndent())
    if (english) {
        data.put("name", "Oatmeal with banana and chia")
        data.optJSONArray("ingredients").catalogObjects()
            .zip(listOf("Oatmeal, cooked", "Whole milk", "Banana, raw", "Chia seeds"))
            .forEach { (row, name) -> row.put("name_es", name) }
    }
    return data
}
