package app.nutrimetry.android

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TodayTest {
    @org.junit.Before fun spanish() { nutriLanguage = "es" }
    @get:Rule
    val compose = createComposeRule()

    private val food = JSONObject(
        """{"id":"tuna","name":"Atún","brand":"Ejemplo","kcal":200,"protein_g":20,"carbs_g":1,"fat_g":6,
           "micros":{"sodio_mg":120,"potasio_mg":0},"portions":[{"name":"Porción","grams":150}]}""",
    )
    private val recipe = JSONObject(
        """{"id":"soup","name":"Sopa","kcal":50,"protein_g":2,"carbs_g":5,"fat_g":1,
           "micros":{"sodio_mg":80},"micros_complete":{}}""",
    )
    private val label = JSONObject("""{"id":"lunch","name":"Comida"}""")
    private val initial = Snapshot(
        day = "2026-12-15",
        entries = emptyList(),
        foods = listOf(food),
        recipes = listOf(recipe),
        labels = listOf(label),
        targets = emptyList(),
        prefs = JSONObject("""{"water_glass_ml":250}"""),
    )

    @Test
    fun localCatalogRecordsPortionAndPreservesIdentityOnUndo() {
        val snapshot = mutableStateOf(initial)
        var lastSave: JSONObject? = null
        compose.setContent {
            NutriTheme {
                Today(snapshot.value, { snapshot.value = snapshot.value.copy(day = it) }, {
                    val saved = JSONObject(it.toString()).put("id", it.optString("id", "entry"))
                    lastSave = saved
                    val before = snapshot.value
                    val projected = project(saved, before).put("pending", true)
                    snapshot.value = before.copy(entries = before.entries.filterNot { row -> row.optString("id") == saved.optString("id") } + projected)
                }, { id ->
                    snapshot.value = snapshot.value.copy(entries = snapshot.value.entries.filterNot { it.optString("id") == id })
                })
            }
        }

        compose.onNodeWithTag("today_list").performScrollToNode(hasTestTag("today_add"))
        compose.onNodeWithTag("today_add").performClick()
        compose.onNodeWithTag("today_search").performTextInput("atun Ejemplo")
        compose.onNodeWithTag("today_item_tuna").performClick()
        compose.onNodeWithTag("today_label").performClick()
        compose.onNodeWithTag("today_label_lunch").performClick()
        compose.onNodeWithText("+ Porción · 150 g").performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithTag("today_amount").assertTextContains("150")
        compose.onNodeWithTag("today_save").assertIsEnabled().assertIsDisplayed().performClick()
        compose.waitUntil(5_000) { snapshot.value.entries.size == 1 }
        compose.runOnIdle {
            assertEquals(150.0, lastSave!!.getDouble("grams"), 0.0)
            assertEquals("lunch", lastSave!!.getString("meal_label_id"))
            assertEquals(300.0, snapshot.value.entries.single().getDouble("kcal"), 0.0)
        }

        compose.onNodeWithTag("today_list").performScrollToNode(hasTestTag("today_entry_entry"))
        compose.onNodeWithTag("today_entry_entry").performClick()
        compose.onNodeWithTag("today_amount").performTextClearance()
        compose.onNodeWithTag("today_amount").performTextInput("75")
        compose.onNodeWithTag("today_amount").assertTextContains("75").performImeAction()
        compose.onNodeWithTag("today_save").assertIsEnabled().assertIsDisplayed().performClick()
        compose.waitUntil(5_000) { snapshot.value.entries.singleOrNull()?.optDouble("grams") == 75.0 }
        compose.runOnIdle { assertEquals(75.0, snapshot.value.entries.single().getDouble("grams"), 0.0) }

        compose.onNodeWithTag("today_entry_entry").performClick()
        compose.onNodeWithTag("today_delete").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil(3_000) { snapshot.value.entries.isEmpty() }
        compose.onNodeWithTag("today_entry_entry").assertDoesNotExist()
        compose.onNodeWithTag("today_undo").performClick()
        compose.waitUntil(5_000) { snapshot.value.entries.size == 1 }
        compose.runOnIdle {
            assertTrue(lastSave!!.getBoolean("restore_deleted"))
            assertEquals("entry", snapshot.value.entries.single().getString("id"))
            assertEquals(75.0, snapshot.value.entries.single().getDouble("grams"), 0.0)
        }
    }

    @Test
    fun dayControlsAndConfiguredWaterGlassUseSelectedDate() {
        val snapshot = mutableStateOf(initial)
        var lastSave: JSONObject? = null
        compose.setContent {
            NutriTheme {
                Today(snapshot.value, { snapshot.value = snapshot.value.copy(day = it) }, { lastSave = it }, {})
            }
        }
        compose.onNodeWithTag("today_previous_day").performClick()
        compose.onNodeWithTag("today_water_add").assertIsDisplayed().performClick()
        compose.waitUntil(5_000) { compose.runOnUiThread { lastSave != null } }
        compose.runOnIdle {
            assertEquals("2026-12-14", lastSave!!.getString("day"))
            assertEquals(250.0, lastSave!!.getDouble("water_ml"), 0.0)
        }
        compose.onNodeWithTag("today_next_day").performClick()
        compose.runOnIdle { assertEquals("2026-12-15", snapshot.value.day) }
    }
    @Test
    fun compactSummaryOpensEachLayoutAndCustomization() {
        val day = initial.day
        val targets = listOf(JSONObject("""{"day":"$day","kcal":2050,"protein_g":110,"carbs_g":245,"fat_g":70}"""))
        val entry = project(journalObject("id" to "entry", "food_id" to "tuna", "day" to day, "meal_label_id" to "lunch", "grams" to 150), initial)
        val populated = initial.copy(entries = listOf(entry), targets = targets)
        compose.setContent { NutriTheme(true) { SurfaceForTest { Today(populated, {}, {}, {}) } } }
        compose.onNodeWithTag("today_summary").assertIsDisplayed()
        compose.onRoot().saveScreenshot("hoy-compacto")
        compose.onNodeWithTag("today_summary").performClick()
        compose.onNodeWithText("ESTADO ACTUAL").assertIsDisplayed()
        compose.onNodeWithTag("today_summary_cycle").performClick()
        compose.onNodeWithText("OBJETIVOS").assertIsDisplayed()
        compose.waitForIdle()
        saveSheetScreenshot("hoy-objetivos")
        compose.onNodeWithTag("today_summary_cycle").performClick()
        compose.onNodeWithText("MINI").assertIsDisplayed()
        compose.onNodeWithTag("today_summary_customize").performClick()
        compose.onNodeWithText("Personalizar resumen").assertIsDisplayed()
        compose.onNodeWithTag("today_sheet_close").performClick()
        compose.onNodeWithText("MINI").assertIsDisplayed()
    }

    @Test
    fun liveDraftReplacesOneRowAndKeepsPartialSodiumAsObservedAmount() {
        val water = JSONObject("""{"id":"water","food_id":"water","grams":350,"kcal":0,"micros":{"agua_ml":350},"micros_complete":{"agua_ml":true}}""")
        val current = JSONObject("""{"id":"existing","food_id":"tuna","grams":150,"kcal":300,"micros":{"sodio_mg":85.9},"micros_complete":{"sodio_mg":true}}""")
        val target = JSONObject("""{"kcal":2050,"protein_g":110,"carbs_g":245,"fat_g":70}""")
        val amount = mutableStateOf(85.9)
        compose.setContent { NutriTheme(true) {
            SurfaceForTest { androidx.compose.foundation.layout.Column {
                val intake = JSONObject(current.toString()).put("micros", JSONObject().put("sodio_mg", amount.value))
                JournalLiveSummary(listOf(intake), listOf(water), target, JSONObject())
            } }
        } }
        compose.onNodeWithText("86 mg").assertIsDisplayed()
        compose.onNodeWithText("Parcial").assertIsDisplayed()
        compose.runOnIdle { amount.value = 88.9 }
        compose.onNodeWithText("89 mg").assertIsDisplayed()
        compose.onRoot().saveScreenshot("hoy-diferencia-parcial")
    }

    @Test
    fun swipeDeletesTheIntakeAndUndoRestoresIt() {
        val row = journalObject("id" to "entry", "food_id" to "tuna", "meal_label_id" to "lunch", "grams" to 150, "day" to initial.day)
        val projected = project(row, initial)
        val snapshot = mutableStateOf(initial.copy(entries = listOf(projected)))
        compose.setContent { NutriTheme(true) {
            Today(snapshot.value, {}, { saved -> snapshot.value = snapshot.value.copy(entries = listOf(project(saved, initial))) },
                { snapshot.value = snapshot.value.copy(entries = emptyList()) })
        } }
        val intake = "today_entry_entry"
        compose.onNodeWithTag("today_list").performScrollToNode(hasTestTag(intake))
        compose.onNodeWithTag(intake).performTouchInput { swipeLeft() }
        compose.waitUntil(3_000) { snapshot.value.entries.isEmpty() }
        compose.onNodeWithTag(intake).assertDoesNotExist()
        compose.onNodeWithTag("today_undo").performClick()
        compose.waitUntil(5_000) { snapshot.value.entries.size == 1 }
        compose.onNodeWithTag("today_list").performScrollToNode(hasTestTag(intake))
        compose.onNodeWithTag(intake).assertIsDisplayed()
    }

}
