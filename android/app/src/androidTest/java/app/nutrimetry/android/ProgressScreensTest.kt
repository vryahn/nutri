package app.nutrimetry.android

import android.app.Application
import android.content.ContextWrapper
import android.graphics.Bitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class ProgressScreensTest {
    @get:Rule val ui = createComposeRule()
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
    private val owner = UUID.randomUUID().toString()
    private val localRoot = File(app.cacheDir, "progress-$owner")
    private val targetDate = LocalDate.now()
    private val days = (0L..7L).map(targetDate::minusDays)
    private val fixtureDay = JSONObject("""{"kcal":1900,"protein_g":145,"fat_g":80,"carbs_g":150,"micros":{"fibra_g":15},"micros_complete":{"fibra_g":true}}""")
    private val daily = days.map { fixtureDay.progressCopy().put("day", "$it") }
    private val targets = days.map { JSONObject("""{"kcal":1950,"protein_g":150,"micros":{"fibra_g":30}}""").put("day", "$it") }
    private val snapshot = Snapshot(targetDate.toString(), emptyList(), emptyList(), emptyList(), emptyList(), targets,
        JSONObject("""{"profile":{"height_cm":175}}"""))

    private fun fixture(): NutriModel {
        val context = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = localRoot
        }
        val store = Store(context) { path, query, body ->
            when (path) {
                "auth/v1/token" -> """{"user":{"id":"$owner"},"access_token":"fixture","refresh_token":"fixture","expires_in":3600}"""
                "rest/v1/daily_totals" -> JSONArray(daily).toString()
                "rest/v1/targets" -> JSONArray(targets).toString()
                "rest/v1/body_metrics" -> {
                    val day = Regex("day=eq\\.([0-9-]+)").find(query)?.groupValues?.get(1) ?: "$targetDate"
                    """[{"day":"$day","id":"6321e7bd-4ec1-4ae8-b9d0-5d112242f974","owner":"$owner","metrics":{"peso_kg":72,"grasa_pct":20},"note":null,"photo_paths":[]}]"""
                }
                "rest/v1/rpc/offline_mutation" -> {
                    if (body?.optString("p_resource") == "merge_prefs") {
                        val prefs = body.getJSONObject("p_body").getJSONObject("patch")
                        JSONObject().put("value", prefs).toString()
                    } else """{"value":[]}"""
                }
                else -> "[]"
            }
        }
        runBlocking { store.login("fixture@example.invalid", "fixture") }
        return NutriModel(app, store)
    }

    @After fun removeFixture() {
        localRoot.deleteRecursively()
        File(app.noBackupFilesDir, "nutri-progress/$owner").deleteRecursively()
        app.deleteSharedPreferences("dashboard-$owner")
    }

    @Test fun chartReopensWithProteinAndDashboardRadarShowsObservedPercent() {
        val model = fixture()
        ui.setContent { NutriTheme(true) { androidx.compose.material3.Surface { Dashboard(snapshot, model) } } }
        ui.onNodeWithTag("dashboard.preset.Hoy").performClick()
        ui.waitUntil(8_000) { ui.onAllNodesWithTag("dashboard.kpi.kcal").fetchSemanticsNodes().isNotEmpty() }
        ui.onRoot().progressScreenshot("progress-dashboard")
        ui.onNodeWithTag("dashboard.list").performScrollToNode(hasTestTag("dashboard.radar"))
        ui.onNodeWithTag("dashboard.radar").performTouchInput { click(Offset(width * 0.5f, height * 0.47f)) }
        ui.onNodeWithTag("dashboard.radar.tooltip").assertTextContains("50%", substring = true)
        ui.onNodeWithTag("dashboard.list").performScrollToNode(hasTestTag("dashboard.charts"))
        ui.onNodeWithTag("dashboard.charts").performClick()
        ui.onNodeWithTag("dashboard.chart.add").performClick()
        ui.onNodeWithTag("dashboard.chart.save").assertIsNotEnabled()
        ui.onNodeWithTag("dashboard.chart.variable.protein_g").performScrollTo().performClick()
        ui.onNodeWithTag("dashboard.chart.save").assertIsEnabled().performClick()
        ui.onNodeWithTag("dashboard.list").performScrollToNode(hasTestTag("dashboard.chart.edit"))
        ui.onNodeWithTag("dashboard.chart.edit").performClick()
        ui.onNodeWithTag("dashboard.chart.save").assertIsEnabled()
        ui.onNodeWithTag("dashboard.chart.variable.protein_g").performScrollTo().performClick()
        ui.onNodeWithTag("dashboard.chart.save").assertIsNotEnabled()
    }

    @Test fun bodyDisplaysDerivedValuesAndDateNavigationRemainsReachable() {
        val model = fixture()
        ui.setContent { NutriTheme(false) { androidx.compose.material3.Surface { Body(snapshot, model) } } }
        ui.waitUntil(8_000) { ui.onAllNodesWithText("72").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("body.metric.peso_kg").assertIsDisplayed()
        ui.onRoot().progressScreenshot("progress-body")
        ui.onNodeWithTag("body.list").performScrollToNode(hasTestTag("body.derived.ffmi"))
        ui.onNodeWithTag("body.derived.ffmi").assertIsDisplayed()
        ui.onNodeWithTag("body.list").performScrollToNode(hasTestTag("body.previous_day"))
        ui.onNodeWithTag("body.previous_day").performClick()
        ui.runOnIdle { org.junit.Assert.assertEquals(targetDate.minusDays(1).toString(), model.day) }
        ui.onNodeWithTag("body.date").performClick()
        ui.onNodeWithText(progressTr("Listo")).assertIsDisplayed()
    }
}

private fun SemanticsNodeInteraction.progressScreenshot(name: String) {
    val target = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir") ?: return
    val file = File(target, "$name.png")
    file.parentFile?.mkdirs()
    file.outputStream().use { captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
}
