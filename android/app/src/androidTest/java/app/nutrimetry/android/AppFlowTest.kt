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
        val store = Store(context) { path, _, _ ->
            when (path.substringAfterLast('/')) {
                "token" -> """{"user":{"id":"$owner","is_anonymous":true},"access_token":"fixture","refresh_token":"fixture","expires_in":3600}"""
                "foods" -> """[{"id":"apple","name":"Manzana","kcal":52,"protein_g":0.3,"carbs_g":14,"fat_g":0.2,"micros":{"sodio_mg":1}}]"""
                "recipes" -> """[{"id":"recipe","owner":"$owner","name":"Ensalada","cooked_weight_g":250}]"""
                "recipe_per_100g" -> """[{"recipe_id":"recipe","kcal":80,"protein_g":3,"fat_g":4,"carbs_g":8}]"""
                "meal_labels" -> """[{"id":"breakfast","name":"Desayuno","sort_order":0}]"""
                "entry_nutrients" -> """[{"id":"item","food_id":"apple","item":"Manzana","day":"$day","meal_label_id":"breakfast","grams":100,"kcal":52,"protein_g":0.3,"carbs_g":14,"fat_g":0.2,"micros":{"sodio_mg":1}}]"""
                "daily_totals" -> """[{"day":"$day","kcal":52,"protein_g":0.3,"carbs_g":14,"fat_g":0.2,"micros":{"sodio_mg":1}}]"""
                "target_edit_rows" -> (0..6).joinToString(",", "[", "]") {
                    """{"id":"t$it","dow":$it,"valid_from":"${day.minusDays(40)}","label":"Fase de demostración","goal":"mantenimiento","kcal":2050,"protein_g":110,"carbs_g":245,"fat_g":70,"micros":{"agua_ml":3000}}"""
                }
                "body_metrics" -> """[{"id":"m","day":"$day","metrics":{"peso_kg":75.5}}]"""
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
        for (size in listOf(375,768,1280)) {
            ui.runOnIdle { width = size; dark = size != 768; model.measures = false }
            for (tab in 0..4) {
                ui.onNodeWithTag("tab_$tab").performClick()
                ui.runOnIdle { assertEquals(tab,model.page) }
                ui.onNodeWithTag("context.add").assertIsDisplayed()
                if (tab == 3) ui.onNodeWithText("Fase de demostración").assertExists()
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
