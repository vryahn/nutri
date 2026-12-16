package app.nutrimetry.android

import android.content.ContextWrapper
import androidx.compose.material3.Surface
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID

class CatalogFlowsTest {
    @get:Rule val ui = createComposeRule()

    private val owner = UUID.randomUUID().toString()
    private val base = UUID.randomUUID().toString()
    private val yogurt = UUID.randomUUID().toString()
    private val recipe = UUID.randomUUID().toString()
    private val oatsRow = JSONObject("""{"id":"$base","owner":null,"name":"Avena integral","source":"usda","kcal":389,
        "protein_g":17,"carbs_g":66,"fat_g":7,"micros":{"fibra_g":10,"sodio_mg":2}}""".trimIndent())
    private val yogurtRow = JSONObject("""{"id":"$yogurt","owner":"$owner","name":"Yogur natural","source":"manual","kcal":70,
        "protein_g":4,"carbs_g":5,"fat_g":4,"micros":{"sodio_mg":45,"potasio_mg":142}}""".trimIndent())
    private val recipeRow = JSONObject("""{"id":"$recipe","owner":"$owner","name":"Avena con yogur","source":"manual","kcal":151.6,
        "cooked_weight_g":215}""")
    private val captured = mutableListOf<JSONObject>()
    private lateinit var store: Store
    private lateinit var directory: File

    @Before fun setUp() {
        nutriLanguage = "es"
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        directory = File(app.cacheDir, UUID.randomUUID().toString())
        val context = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = directory
        }
        store = Store(context) { path, _, body ->
            when (path) {
                "auth/v1/token" -> """{"user":{"id":"$owner","is_anonymous":true},"access_token":"fixture","refresh_token":"fixture","expires_in":3600}"""
                "rest/v1/rpc/recipe_edit_snapshot" -> catalogJson("recipe" to recipeRow, "revision" to "fixture-revision",
                    "items" to JSONArray(listOf(catalogJson("foods" to oatsRow, "grams" to 55),
                        catalogJson("foods" to yogurtRow, "grams" to 160)))).toString()
                "rest/v1/rpc/offline_mutation" -> {
                    val request = requireNotNull(body)
                    synchronized(captured) { captured += request }
                    val value = request.optJSONArray("p_body") ?: JSONArray(listOfNotNull(request.optJSONObject("p_body")))
                    catalogJson("value" to value, "snapshots" to JSONObject()).toString()
                }
                "rest/v1/foods" -> JSONArray(listOf(oatsRow, yogurtRow)).toString()
                "rest/v1/recipes" -> JSONArray(listOf(recipeRow)).toString()
                else -> "[]"
            }
        }
        runBlocking { store.login("demo@example.invalid", "fixture") }
    }

    @After fun tearDown() { directory.deleteRecursively() }

    private fun show(recipes: Boolean = false) {
        val snapshot = Snapshot("2026-12-15", emptyList(), listOf(oatsRow, yogurtRow),
            listOf(recipeRow), emptyList(), emptyList(), JSONObject())
        ui.setContent {
            NutriTheme(true) { Surface { Catalog(snapshot, store, {}, null, recipes) } }
        }
    }

    @Test fun foodFiltersSwipesAndOwnedEdit() {
        show()
        val oats = ui.onNodeWithTag("foods.card.$base")
        oats.assertIsDisplayed().performTouchInput { swipeLeft() }
        oats.assertIsDisplayed()
        ui.onNodeWithText("Editar alimento").assertDoesNotExist()

        val filters = ui.onNodeWithTag("foods.filters")
        filters.performClick()
        ui.onNodeWithText("Manual").performClick()
        oats.assertDoesNotExist()
        ui.onNodeWithTag("foods.card.$yogurt").assertIsDisplayed()
        filters.performClick()
        ui.onNodeWithText("Solo alimentos con avisos").performClick()
        ui.onNodeWithText("Sin resultados con estos filtros.").assertIsDisplayed()
        filters.performClick()
        ui.onNodeWithText("Solo alimentos con avisos").performClick()
        ui.onNodeWithText("Yogur natural").performClick()
        ui.onNodeWithText("Editar alimento").assertIsDisplayed()
    }

    @Test fun demoFoodLookupRejectsInvalidEanAndPrefillsLabel() {
        show()
        ui.onNodeWithText("Avena integral").performClick()
        val ai = ui.onNodeWithTag("catalog.ai.text")
        val submit = ui.onNodeWithTag("catalog.ai.submit")
        submit.assertIsNotEnabled()
        ai.performTextInput("12345678")
        submit.performClick()
        ui.onNodeWithText("Código de barras inválido: dígito verificador no coincide, revísalo").assertExists()
        ai.performTextReplacement("Yogur")
        submit.performClick()
        ui.onNodeWithTag("foods.name").performScrollTo().assertTextContains("Yogur griego natural")
        ui.onNodeWithTag("foods.nutrient.sodio_mg").performScrollTo().assertTextContains("45")
    }

    @Test fun compactRecipePreviewPreservesPartialAndMissingMicros() {
        show(recipes = true)
        ui.onNodeWithText("Avena con yogur").performClick()
        ui.onNodeWithTag("recipes.preview.micros").performScrollTo().performClick()
        ui.onNodeWithText("Potasio").performScrollTo().assertExists()
        ui.onAllNodesWithText("(parcial)", substring = true).assertCountEquals(2)
        ui.onAllNodesWithText("Sin dato").assertCountEquals(5)
    }

    @Test fun csvSendsOnlyValidRows() {
        show()
        ui.onNodeWithTag("foods.filters").performClick()
        ui.onNodeWithText("Importar").performClick()
        val commit = ui.onNodeWithTag("catalog.csv.commit")
        commit.assertIsNotEnabled()
        ui.onNodeWithTag("catalog.csv.text").performTextInput(
            "name,kcal,protein_g,carbs_g,fat_g\nMuestra CSV,100,5,20,0\nInválido,100,,20,0"
        )
        commit.assertIsEnabled().performClick()
        ui.onNodeWithText("Muestra CSV").assertExists()
        ui.onNodeWithText("Inválido").assertDoesNotExist()
        val request = synchronized(captured) { captured.single() }
        assertEquals("foods", request.getString("p_resource"))
        assertEquals(1, request.getJSONArray("p_body").length())
    }
}
