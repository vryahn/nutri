package app.nutrimetry.android

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TodayTest {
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
        compose.onNodeWithText("+ Porción · 150 g").performClick()
        compose.onNodeWithTag("today_save").performClick()
        compose.runOnIdle {
            assertEquals(150.0, lastSave!!.getDouble("grams"), 0.0)
            assertEquals("lunch", lastSave!!.getString("meal_label_id"))
            assertEquals(300.0, snapshot.value.entries.single().getDouble("kcal"), 0.0)
        }

        compose.onNodeWithTag("today_list").performScrollToNode(hasTestTag("today_entry_entry"))
        compose.onNodeWithTag("today_entry_entry").performClick()
        compose.onNodeWithTag("today_amount").performTextClearance()
        compose.onNodeWithTag("today_amount").performTextInput("75")
        compose.onNodeWithTag("today_save").performClick()
        compose.runOnIdle { assertEquals(75.0, snapshot.value.entries.single().getDouble("grams"), 0.0) }

        compose.onNodeWithTag("today_entry_entry").performClick()
        compose.onNodeWithTag("today_delete").performClick()
        compose.onNodeWithTag("today_entry_entry").assertDoesNotExist()
        compose.onNodeWithTag("today_undo").performClick()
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
        compose.runOnIdle {
            assertEquals("2026-12-14", lastSave!!.getString("day"))
            assertEquals(250.0, lastSave!!.getDouble("water_ml"), 0.0)
        }
        compose.onNodeWithTag("today_next_day").performClick()
        compose.runOnIdle { assertEquals("2026-12-15", snapshot.value.day) }
    }
}
