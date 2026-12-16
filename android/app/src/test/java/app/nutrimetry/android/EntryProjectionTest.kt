package app.nutrimetry.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EntryProjectionTest {
    @Test fun foodUsesSqlRoundingAndKeepsDeclaredZero() {
        val food = JSONObject("""{
            "id":"food", "name":"Ejemplo", "brand":"Marca", "kcal":95.5, "protein_g":3.33,
            "micros":{"sodio_mg":0,"fibra_g":1.333,"potasio_mg":null}
        }""")
        val entry = JSONObject("""{"food_id":"food","grams":150,"meal_label_id":"section"}""")
        val label = JSONObject("""{"id":"section","name":"Comida"}""")
        val row = project(entry, snapshot(foods = listOf(food), labels = listOf(label)))
        assertEquals(143.3, row.getDouble("kcal"), 0.0)
        assertEquals(5.0, row.getDouble("protein_g"), 0.0)
        assertEquals("Comida", row.getString("meal"))
        assertEquals("Marca", row.getString("brand"))
        assertTrue(row.isNull("carbs_g"))
        assertEquals(0.0, row.getJSONObject("micros").getDouble("sodio_mg"), 0.0)
        assertEquals(2.0, row.getJSONObject("micros").getDouble("fibra_g"), 0.0)
        assertTrue(row.getJSONObject("micros_complete").getBoolean("sodio_mg"))
        assertFalse(row.getJSONObject("micros").has("potasio_mg"))
        assertFalse(row.getJSONObject("micros_complete").has("potasio_mg"))
    }

    @Test fun recipeRetainsObservedPartialMicros() {
        val recipe = JSONObject("""{
            "id":"recipe", "name":"Mezcla", "kcal":40, "micros":{"sodio_mg":30,"potasio_mg":16},
            "micros_complete":{"sodio_mg":true}
        }""")
        val entry = JSONObject("""{"recipe_id":"recipe","grams":50}""")
        val row = project(entry, snapshot(recipes = listOf(recipe)))
        assertEquals(20.0, row.getDouble("kcal"), 0.0)
        assertEquals(8.0, row.getJSONObject("micros").getDouble("potasio_mg"), 0.0)
        assertTrue(row.getJSONObject("micros_complete").getBoolean("sodio_mg"))
        assertFalse(row.getJSONObject("micros_complete").has("potasio_mg"))
    }

    @Test fun absentCatalogDoesNotReuseNutrientsAtOldQuantity() {
        val entry = JSONObject("""{"food_id":"missing","grams":150,"kcal":100,"item":"Ejemplo"}""")
        val row = project(entry, snapshot())
        assertTrue(row.isNull("kcal"))
        assertEquals("Ejemplo", row.getString("item"))
        assertEquals(0, row.getJSONObject("micros").length())
    }

    private fun snapshot(foods: List<JSONObject> = emptyList(), recipes: List<JSONObject> = emptyList(),
        labels: List<JSONObject> = emptyList()) = Snapshot(
        "2026-12-15", emptyList(), foods, recipes, labels, emptyList(), JSONObject(),
    )
}
