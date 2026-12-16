package app.nutrimetry.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class CatalogParityTest {
    @Test fun canonicalMicrosAndCategoriesMatchSharedContract() {
        val shared = contractRows("micros")
        assertEquals(108, shared.size)
        assertEquals(diaryMicros.map { it.key }, shared.map { it.getString("key") })
        assertTrue(shared.all { it.optString("cat").isNotBlank() })
    }

    @Test fun labelBasisUsesExplicitDensityAndLeavesPortionsAbsolute() {
        val original = JSONObject("""{"name":"Leche","kcal":104,"protein_g":10.4,"carbs_g":20.8,"fat_g":0,"micros":{"fibra_g":0},
            "portions":[{"name":"vaso","grams":250}]}""".trimIndent())
        val missingDensity = FoodDraft(original, basis = "100", unit = "ml")
        assertNull(missingDensity.grams)
        assertThrows(IllegalArgumentException::class.java) { missingDensity.payload() }
        val row = missingDensity.copy(density = "1,04").payload()
        assertEquals(100.0, row.getDouble("kcal"), 1e-10)
        assertEquals(10.0, row.getDouble("protein_g"), 1e-10)
        assertEquals(0.0, row.getJSONObject("micros").getDouble("fibra_g"), 1e-10)
        assertFalse(row.getJSONObject("micros").has("magnesio_mg"))
        assertEquals(250.0, row.getJSONArray("portions").getJSONObject(0).getDouble("grams"), 1e-10)
    }

    @Test fun energyAndReviewUseComponentsAndGuardTheOriginal() {
        val row = JSONObject("""{"id":"food","owner":"owner","name":"Mezcla","kcal":249,"protein_g":10,"carbs_g":20,"fat_g":15,"micros":
            {"fibra_g":5,"eritritol_g":10,"agua_ml":70,"alcohol_g":3,"omega3_g":1,"ala_g":2,"vit_a_mcg":90000}}""".trimIndent())
        assertEquals(250.0, foodEnergy(row), 1e-10)
        val warnings = foodWarnings(row)
        assertFalse(warnings.kcal)
        assertTrue(warnings.composition)
        assertEquals("ALA + EPA + DHA superan el omega-3 total", warnings.component)
        val draft = FoodDraft(row, name = "Nuevo nombre")
        val instant = Instant.parse("2026-12-15T00:00:00Z")
        val update = catalogFoodWrite(draft, "owner", instant, "unused", "attempt")
        assertEquals("update", update.getString("p_kind"))
        assertEquals("Mezcla", update.getJSONObject("p_expected").getString("name"))
        assertEquals(instant.toString(), update.getJSONObject("p_body").getString("reviewed_at"))
        val copy = catalogFoodWrite(FoodDraft(row.copyCatalog().put("owner", JSONObject.NULL)), "owner", null, "copy-id", "second")
        assertEquals("insert", copy.getString("p_kind"))
        assertEquals("copy-id", copy.getJSONObject("p_body").getString("id"))
    }

    @Test fun csvPreviewsValidRowsExplicitZerosAndAtypicalValues() {
        val text = """name,kcal,protein_g,carbs_g,fat_g,sodio_mg
            |"Avena, cocida",,10,30,5,0
            |"Muestra ⚠",10,10,20,5,
            |Falta dato,100,,20,0,
            |"Negativo",80,5,20,-2,0""".trimMargin()
        val preview = prepareFoodImport(text)
        assertEquals(4, preview.size)
        assertEquals(2, preview.count { it.payload != null })
        assertEquals(205.0, preview[0].payload!!.getDouble("kcal"), 1e-10)
        assertEquals(0.0, preview[0].payload!!.getJSONObject("micros").getDouble("sodio_mg"), 1e-10)
        assertFalse(preview[1].payload!!.getJSONObject("micros").has("sodio_mg"))
        assertEquals(listOf("kcal"), preview[1].warnings)
        assertNull(preview[2].payload)
        assertNull(preview[3].payload)
    }

    @Test fun foodSourcesProtectIdentityBasisAndExplicitZero() {
        assertEquals("4006381333931", enteredFoodBarcode("4006-381333931"))
        assertThrows(IllegalArgumentException::class.java) { enteredFoodBarcode("12345678") }
        assertEquals("036000291452" to false, foodCatalogIdentity("036000291452", "0036000291452"))
        assertEquals(null to true, foodCatalogIdentity("4006381333931", "036000291452"))
        val label = JSONObject("""{"mode":"etiqueta","basis":"100ml","kcal":50,"protein_g":0,"name":"Bebida","micros":{"sodio_mg":0}}""")
        val off = JSONObject("""{"name":"Bebida","brand":"Marca","per":"100g","kcal":100,"protein_g":10,"fat_g":5,"micros":{"sodio_mg":25,"calcio_mg":110}}""")
        val differentBasis = resolveFoodSources(label, off)
        assertEquals("etiqueta", differentBasis.source)
        assertEquals("100ml", differentBasis.basis)
        assertNull(differentBasis.row.diaryNumber("fat_g"))
        assertEquals("Marca", differentBasis.row.getString("brand"))
        assertTrue(differentBasis.mismatch.isEmpty())
        val sameBasis = resolveFoodSources(label, off.put("per", "100ml"))
        assertEquals(0.0, sameBasis.row.catalogValue("protein_g")!!, 1e-10)
        assertEquals(0.0, sameBasis.row.catalogValue("sodio_mg")!!, 1e-10)
        assertEquals(110.0, sameBasis.row.catalogValue("calcio_mg")!!, 1e-10)
        assertTrue("kcal" in sameBasis.mismatch)
        assertTrue(photoMatchesOFF(JSONObject("""{"name":"BéBida","brand":"Marca"}"""), off))
        assertFalse(photoMatchesOFF(JSONObject("""{"name":"Bebida","brand":"Otra"}"""), off))
    }

    @Test fun offAndUsdaMapPublishedUnitsAndKeepUnknowns() {
        val off = mapCatalogOFF(JSONObject("""{"product_name":"Ejemplo","brands":"Una, Otra","nutrition_data_per":"100ml",
             "nutriments":{"energy_100g":418.4,"salt_100g":1,"sugars_100g":0,"calcium_100g":0.23},"additives_tags":["en:e955","en:e955"]}""".trimIndent()))
        assertEquals("100ml", off.getString("per"))
        assertEquals("Una", off.getString("brand"))
        assertEquals(100.0, off.getDouble("kcal"), 1e-10)
        assertEquals(400.0, off.catalogValue("sodio_mg")!!, 1e-10)
        assertEquals(230.0, off.catalogValue("calcio_mg")!!, 1e-10)
        assertNull(off.catalogValue("sucralosa_mg"))
        assertEquals("E955", off.getJSONArray("sweeteners").getJSONObject(0).getString("code"))
        assertEquals(1, off.getJSONArray("sweeteners").length())

        val fdc = mapCatalogFDC(JSONObject("""{"description":"Oats","foodNutrients":[
            {"amount":230,"nutrient":{"id":2048,"unitName":"kcal"}},
            {"amount":210,"nutrient":{"id":1008,"unitName":"kcal"}},
            {"amount":0.07,"nutrient":{"id":1090,"unitName":"g"}},
            {"amount":0.03,"nutrient":{"id":1103,"unitName":"mg"}},
            {"amount":0,"nutrient":{"id":1079,"unitName":"g"}}]}""".trimIndent()))
        assertEquals(210.0, fdc.getDouble("kcal"), 1e-10)
        assertEquals(70.0, fdc.catalogValue("magnesio_mg")!!, 1e-10)
        assertEquals(30.0, fdc.catalogValue("selenio_mcg")!!, 1e-10)
        assertEquals(0.0, fdc.catalogValue("fibra_g")!!, 1e-10)
        assertNull(fdc.catalogValue("sodio_mg"))
    }

    @Test fun recipePasteAndUnitsAreUnambiguous() {
        val oil = JSONObject("""{"id":"oil","name":"Aceite de oliva","density_g_ml":0.92}""")
        val other = oil.copyCatalog().put("id", "another")
        val rice = JSONObject("""{"id":"rice","name":"Arroz"}""")
        val parsed = recipePasteLine("15 ml aceite de oliva", listOf(oil, rice)).ingredient!!
        assertEquals(13.8, parsed.grams!!, 1e-10)
        val ambiguous = recipePasteLine("15 ml aceite de oliva", listOf(oil, other))
        assertNull(ambiguous.ingredient)
        assertEquals(2, ambiguous.matches.size)
        assertEquals(13.8, recipePasteLine(ambiguous.line, emptyList(), other).ingredient!!.grams!!, 1e-10)
        assertNull(recipePasteLine("1/2 g arroz", listOf(rice)).ingredient)
        assertNull(recipePasteLine("2 cups arroz", listOf(rice)).ingredient)
        assertNull(recipePasteLine("30 ml arroz", listOf(rice)).ingredient)
        assertEquals(120.0, recipePasteLine("Arroz, 120", listOf(rice)).ingredient!!.grams!!, 1e-10)

        val precise = RecipeIngredient(oil, amount = "123.4567")
        assertEquals(123.4567, precise.switchUnit("ml").switchUnit("fl oz").switchUnit("g").grams!!, 1e-10)
        assertEquals(150.0, estimateCookedRecipeWeight(explicitRecipeAmount("Postre 150 g"), 600.0)!!, 1e-10)
        assertNull(estimateCookedRecipeWeight(explicitRecipeAmount("Bebida 500 ml"), 100.0))
        assertEquals(515.0, estimateCookedRecipeWeight(explicitRecipeAmount("Leche 0,5 l"), 515.0)!!, 1e-10)
    }

    @Test fun cookedRecipeCoverageAndAtomicWriteEnvelope() {
        val a = JSONObject("""{"id":"a","name":"A","kcal":100,"protein_g":5,"micros":{"sodio_mg":10,"fibra_g":0}}""")
        val b = JSONObject("""{"id":"b","name":"B","kcal":200,"protein_g":10,"micros":{"potasio_mg":30,"fibra_g":2}}""")
        val items = listOf(RecipeIngredient(a, "50"), RecipeIngredient(a, "50"), RecipeIngredient(b, "200"))
        val result = recipePreview(items, 250.0)!!
        assertEquals(200.0, result.getDouble("kcal"), 1e-10)
        assertEquals(10.0, result.getDouble("protein_g"), 1e-10)
        assertEquals(4.0, result.catalogValue("sodio_mg")!!, 1e-10)
        assertFalse(result.getJSONObject("micros_complete").optBoolean("sodio_mg"))
        assertTrue(result.getJSONObject("micros_complete").optBoolean("fibra_g"))
        assertNull(result.catalogValue("magnesio_mg"))
        val draft = RecipeDraft(row = catalogJson("id" to "recipe", "name" to "Prueba"), revision = "before",
            cooked = "250", ingredients = items)
        val request = draft.request("operation")
        val body = request.getJSONObject("p_body")
        assertEquals("save_recipe_checked", request.getString("p_resource"))
        assertEquals("before", body.getString("p_expected"))
        assertEquals(2, body.getJSONArray("p_items").length())
        assertEquals(100.0, body.getJSONArray("p_items").getJSONObject(0).getDouble("grams"), 1e-10)
    }

    @Test fun recipeAiUsesAliasAndStagedIngredientsRequireNutrients() {
        val apple = JSONObject("""{"id":"apple","name":"Manzana","kcal":50}""")
        val result = catalogJson("ingredients" to JSONArray(listOf(
            catalogJson("name_es" to "Manzana verde", "grams" to 40),
            catalogJson("name_es" to "Nuevo", "grams" to 20, "kcal" to 55, "protein_g" to "1,25", "carbs_g" to 4, "fat_g" to 0)
        )))
        val ingredients = recipeAiIngredients(result, listOf(apple), catalogJson("manzana verde" to "apple"), "oz")
        assertEquals("alias", ingredients[0].label)
        assertEquals(40.0, ingredients[0].grams!!, 1e-10)
        assertTrue(ingredients[1].staged)
        val missing = ingredients[1].food.copyCatalog().apply { remove("protein_g") }
        assertThrows(IllegalArgumentException::class.java) { stagedRecipeFood(missing) }
        val edited = ingredients[1].food.copyCatalog().put("protein_g", "1,25")
        assertEquals(1.25, stagedRecipeFood(edited).getDouble("protein_g"), 1e-10)
    }
}
