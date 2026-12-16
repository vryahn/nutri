package app.nutrimetry.android

import android.app.Application
import android.content.ContextWrapper
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*

class AppFlowTest {
    @get:Rule val ui = createComposeRule()
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
    private val dir = File(app.cacheDir,UUID.randomUUID().toString())
    private val context = object : ContextWrapper(app) { override fun getNoBackupFilesDir() = dir }
    private val owner = UUID.randomUUID().toString()
    private val day = LocalDate.now()
    private val model: NutriModel
    private var width by mutableIntStateOf(375)
    private var dark by mutableStateOf(true)
    init {
        // Same menu, portions and closed week as the iPhone fixture in DemoData.swift.
        val foods = JSONArray("""[
            {"id":"oats","name":"Avena integral","kcal":389,"protein_g":16.9,"carbs_g":66.3,"fat_g":6.9,"micros":{"fibra_g":10.6,"sodio_mg":2,"potasio_mg":429,"magnesio_mg":177}},
            {"id":"yogurt","owner":"$owner","name":"Yogur natural","kcal":70,"protein_g":6,"carbs_g":7,"fat_g":2,"micros":{"sodio_mg":53,"calcio_mg":122,"fibra_g":0}},
            {"id":"berries","name":"Frambuesas","kcal":52,"protein_g":1.2,"carbs_g":11.9,"fat_g":0.7,"micros":{"fibra_g":6.5,"sodio_mg":0,"potasio_mg":151,"magnesio_mg":22}},
            {"id":"water","owner":"$owner","name":"Agua","kcal":0,"protein_g":0,"carbs_g":0,"fat_g":0,"micros":{"agua_ml":100,"fibra_g":0}}
        ]""").journalRows()
        val labels = JSONArray("""[{"id":"breakfast","name":"Desayuno","sort_order":0},{"id":"dinner","name":"Cena","sort_order":1}]""").journalRows()
        val recipe = checkNotNull(recipePreview(listOf(RecipeIngredient(foods[0], "55"), RecipeIngredient(foods[1], "160")), 215.0))
            .put("id","recipe").put("recipe_id","recipe").put("owner",owner).put("name","Avena con yogur").put("cooked_weight_g",215)
        val prefs = JSONObject("""{"water_food_id":"water","water_glass_ml":350,"profile":{"height_cm":175}}""")
        val data = Snapshot("$day", emptyList(), foods, listOf(recipe), labels, emptyList(), prefs)
        val days = (0..7).associate { age ->
            val date = day.minusDays(age.toLong()).toString()
            fun row(id: String, grams: Int, meal: String? = null) = project(journalObject(
                "day" to date, "id" to "$date-$id", "grams" to grams, "meal_label_id" to meal,
                (if (id == "recipe") "recipe_id" else "food_id") to id), data)
            date to listOf(row("recipe", 215, "breakfast"), row("berries", 140 - age * 3, "dinner"), row("water", 350))
        }
        val store = Store(context) { path, query, _ ->
            fun inRange(date: String) = query.split('&').all {
                when {
                    it.startsWith("day=eq.") -> date == it.substringAfter('.')
                    it.startsWith("day=gte.") -> date >= it.substringAfter('.')
                    it.startsWith("day=lte.") -> date <= it.substringAfter('.')
                    else -> true
                }
            }
            when (path.substringAfterLast('/')) {
                "token" -> """{"user":{"id":"$owner","is_anonymous":true},"access_token":"fixture","refresh_token":"fixture","expires_in":3600}"""
                "foods" -> JSONArray(foods).toString()
                "recipes", "recipe_per_100g" -> JSONArray(listOf(recipe)).toString()
                "meal_labels" -> JSONArray(labels).toString()
                "prefs" -> """[{"data":$prefs}]"""
                "entry_nutrients" -> JSONArray(days.filterKeys(::inRange).values.flatten()).toString()
                "daily_totals" -> JSONArray(days.filterKeys(::inRange).map { (date, rows) -> journalTotal(date, rows) }).toString()
                "target_edit_rows" -> (0..6).joinToString(",", "[", "]") {
                    """{"id":"t$it","dow":$it,"valid_from":"${day.minusDays(40)}","label":"Fase de demostración","goal":"mantenimiento","kcal":2050,"protein_g":110,"carbs_g":245,"fat_g":70,"micros":{"agua_ml":2100,"fibra_g":30}}"""
                }
                "body_metrics" -> """[{"id":"m","day":"$day","metrics":{"peso_kg":72,"grasa_pct":20.5}}]"""
                else -> "[]"
            }
        }
        runBlocking { store.login("test@example.invalid","fixture") }
        model = NutriModel(app,store)
    }
    @Before fun show() {
        nutriLanguage = "es"
        ui.setContent {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val scale = constraints.maxWidth.toFloat() / width
                CompositionLocalProvider(LocalDensity provides Density(scale)) { NutriTheme(dark) { Home(model) } }
            }
        }
        ui.runOnIdle { model.refresh() }
        ui.waitUntil(15000) { !model.refreshing && model.snapshot != null }
        ui.runOnIdle { assertNull(model.error); assertEquals(7,model.snapshot!!.targets.size) }
    }
    @After fun clean() {
        model.viewModelScope.cancel()
        dir.deleteRecursively()
        nutriLanguage = "es"
    }
    @Test fun navigationAndEvidence() {
        ui.runOnIdle {
            val snapshot = requireNotNull(model.snapshot)
            val total = requireNotNull(journalTotal("$day",snapshot.entries))
            assertEquals(398.7, total.getDouble("kcal"), 0.01)
            assertEquals(350.0, total.getJSONObject("micros").getDouble("agua_ml"), 0.01)
            assertEquals(151.6, snapshot.recipes.single().getDouble("kcal"), 0.01)
        }
        for (size in listOf(375,768,1280)) {
            ui.runOnIdle { width = size; dark = size != 768; model.measures = false }
            for (tab in 0..4) {
                ui.onNodeWithTag("tab_$tab").performClick()
                ui.runOnIdle { assertEquals(tab,model.page) }
                ui.onNodeWithTag("context.add").assertIsDisplayed()
                if (tab == 3) ui.onNodeWithText("Fase de demostración").assertExists()
                if (tab == 4) ui.waitUntil(8_000) { ui.onAllNodesWithText("2450 ml").fetchSemanticsNodes().isNotEmpty() }
                ui.onRoot().saveScreenshot("home-$size-$tab")
            }
            ui.onNodeWithText("Medidas").performClick()
            ui.runOnIdle { assertTrue(model.measures) }
            ui.onRoot().saveScreenshot("home-$size-body")
        }
        ui.runOnIdle { nutriLanguage = "en" }
        ui.onNodeWithTag("tab_0").assertTextContains("Today").performClick()
        ui.runOnIdle { assertEquals(0, model.page) }
    }
    @Test fun foodRoutingClearsOnCancelAndPreservesCompletedHistoricalOrigin() {
        val monday = day.minusDays(1).toString()
        val row = org.json.JSONObject().put("id","apple").put("name","Manzana")
        ui.runOnIdle { model.createFood("Avena",monday,"breakfast") }
        ui.waitForIdle()
        ui.runOnIdle { model.page = 0 }
        ui.waitForIdle()
        ui.runOnIdle {
            model.logFood(row)
            assertEquals(day.toString(),model.logItem!!.getString("day"))
            assertTrue(model.logItem!!.isNull("meal_label_id"))
            model.logItem = null
            model.createFood("Papaya",monday,"breakfast")
            model.logFood(row)
            assertEquals(monday,model.logItem!!.getString("day"))
            assertEquals("breakfast",model.logItem!!.getString("meal_label_id"))
        }
    }
    @Test fun openWizardAndSetDayTypes() {
        ui.onNodeWithTag("account.menu").performClick()
        ui.onNodeWithTag("account.wizard").performScrollTo().performClick()
        repeat(2) { ui.onNodeWithText("Siguiente").performScrollTo().performClick() }
        ui.onNodeWithText("LUN").performClick()
        ui.onNodeWithText("LUN").assert(hasStateDescription("Entreno largo"))
        ui.onNodeWithText("Tipos de día").assertExists()
        ui.onNodeWithText("Siguiente").performScrollTo().performClick()
        ui.onNodeWithText("Entreno largo").assertExists()
        ui.onNodeWithText("Siguiente").performScrollTo().performClick()
        ui.onNodeWithText("Cada tipo de día necesita kcal mayores a 0.").assertExists()
    }
}
