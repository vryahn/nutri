package app.nutrimetry.android

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import java.io.File

internal fun SemanticsNodeInteraction.saveScreenshot(name: String) {
    val output = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir") ?: return
    val bitmap = captureToImage().asAndroidBitmap()
    File(output).mkdirs()
    File(output, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
}

// ModalBottomSheet owns another window. The activity bitmap alone omits it.
internal fun saveSheetScreenshot(name: String) {
    if (BuildConfig.SUPABASE_URL != "https://nutri-test.invalid") return
    val output = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir") ?: return
    val bitmap = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
    File(output).mkdirs()
    File(output, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
}

class LoginTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun credentialsRequired() {
        ui.runOnIdle { nutriLanguage = "es" }
        ui.onNodeWithTag("login.submit").assertIsEnabled()
        ui.onRoot().saveScreenshot("login")
        ui.onNodeWithTag("login.submit").performClick()
        ui.onNodeWithText("Email o contraseña incorrectos.").assertExists()
        ui.onNodeWithTag("email").performTextInput("test@example.invalid")
        ui.onNodeWithTag("password").performTextInput("fixture")
        ui.onNodeWithTag("login.submit").assertIsEnabled()
    }
}

class ScreensTest {
    @org.junit.Before fun spanish() { nutriLanguage = "es" }
    @get:Rule val ui = createComposeRule()
    private val data = Snapshot("2026-12-15", emptyList(),
        listOf(JSONObject("""{"name":"Manzana","id":"apple","kcal":50,"brand":"Ejemplo"}""")),
        emptyList(), emptyList(), listOf(JSONObject("""{"day":"2026-12-15","kcal":2100}""")), JSONObject())

    @Test fun lightCatalogAndRecipeForm() {
        val store = Store(InstrumentationRegistry.getInstrumentation().targetContext) { _, _, _ -> error("Unexpected request") }
        ui.setContent { NutriTheme(false) { SurfaceForTest { Catalog(data, store) {} } } }
        ui.onNodeWithText("Manzana").assertIsDisplayed()
        ui.onNodeWithText("Ejemplo").assertIsDisplayed()
        ui.onRoot().saveScreenshot("catalogo")
        ui.onNodeWithText("Recetas").performClick()
        ui.onNodeWithTag("catalog_create").performClick()
        ui.onNodeWithText("Guardar").assertIsNotEnabled()
    }

    @Test fun darkTargets() {
        ui.setContent { NutriTheme(true) { SurfaceForTest { Targets(data) {} } } }
        ui.onNodeWithText("Fecha específica").assertIsDisplayed()
        ui.onNodeWithText("2100 kcal", substring = true).assertExists()
        ui.onRoot().saveScreenshot("objetivos")
    }
}

@androidx.compose.runtime.Composable
internal fun SurfaceForTest(content: @androidx.compose.runtime.Composable () -> Unit) {
    androidx.compose.material3.Surface(content = content)
}
