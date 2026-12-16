package app.nutrimetry.android

import android.app.Application
import android.graphics.Typeface
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject
import java.util.Locale

private var definitions: JSONObject? = null
private var nativeLabels: JSONObject? = null
internal var nutriLanguage by mutableStateOf("es")
private var sans: FontFamily = FontFamily.SansSerif
private var displayFont: FontFamily = FontFamily.SansSerif
internal var nutriMono: FontFamily = FontFamily.Monospace
    private set

class NutriApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        fun text(asset: String) = assets.open(asset).bufferedReader().use { it.readText() }
        definitions = JSONObject(text("Contracts.json"))
        val labels = text("NativeTranslations.txt").lineSequence().map { it.trim().removeSuffix(",") }
            .filter { it.startsWith('"') }.joinToString(",")
        nativeLabels = JSONObject("{$labels}")
        sans = FontFamily(Typeface.createFromAsset(assets, "Inter.ttf"))
        displayFont = FontFamily(Typeface.createFromAsset(assets, "SpaceGrotesk.ttf"))
        nutriMono = FontFamily(Typeface.createFromAsset(assets, "JetBrainsMono.ttf"))
        nutriLanguage = getSharedPreferences("nutri", MODE_PRIVATE).getString("language", null)
            ?: if (Locale.getDefault().language == "en") "en" else "es"
    }
}

internal fun contract(key: String): JSONObject {
    val source = definitions ?: checkNotNull(DiaryNutrient::class.java.getResourceAsStream("/Contracts.json"))
        .bufferedReader().use { JSONObject(it.readText()) }.also { definitions = it }
    return source.getJSONObject(key)
}

internal fun tr(text: String): String {
    if (nutriLanguage != "en") return text
    return contract("strings").diaryText(text) ?: nativeLabels?.diaryText(text) ?: journalEnglish(text) ?: when (text) {
        "Hoy" -> "Today"
        "Alimentos" -> "Foods"
        "Recetas" -> "Recipes"
        "Objetivos" -> "Targets"
        "Idioma y unidades" -> "Language and units"
        "Reintentar" -> "Retry"
        "Entrar" -> "Sign in"
        "Explorar la demo" -> "Explore the demo"
        else -> text
    }
}

@Composable
fun NutriTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val ink = Color(0xff071010)
    val foreground = if (dark) Color(0xffe9f7f6) else Color(0xff0a1c1c)
    val muted = if (dark) Color(0xff9cb2b1) else Color(0xff415454)
    val panel = if (dark) Color(0xff182525) else Color(0xffebf3f3)
    val accent = if (dark) Color(0xff3cb8ae) else Color(0xff076f69)
    val background = if (dark) ink else Color(0xfff3f9f9)
    val surface = if (dark) Color(0xff101a1a) else Color(0xfffcffff)
    val border = if (dark) Color(0xff2d3939) else Color(0xffcdd9d9)
    val scheme = (if (dark) darkColorScheme() else lightColorScheme()).copy(
        primary = accent, onPrimary = if (dark) ink else Color.White,
        background = background, onBackground = foreground,
        surface = surface, onSurface = foreground, surfaceTint = surface,
        surfaceVariant = panel, onSurfaceVariant = muted, outline = muted, outlineVariant = border,
        surfaceContainer = surface, surfaceContainerLow = surface,
        surfaceContainerHigh = panel, surfaceContainerHighest = panel,
        primaryContainer = panel, onPrimaryContainer = accent,
        secondary = accent, secondaryContainer = panel, onSecondaryContainer = accent,
        tertiary = if (dark) Color(0xff6389e2) else Color(0xff4669bf),
        error = if (dark) Color(0xffe47777) else Color(0xffa23138)
    )
    fun style(size: Int, family: FontFamily = sans, weight: FontWeight = FontWeight.Normal) =
        TextStyle(fontFamily = family, fontSize = size.sp, lineHeight = (size * 1.28).sp, fontWeight = weight)
    val typography = Typography(
        headlineLarge = style(26, displayFont, FontWeight.Bold), headlineMedium = style(22, displayFont, FontWeight.Bold),
        headlineSmall = style(20, displayFont, FontWeight.SemiBold), titleLarge = style(19, displayFont, FontWeight.SemiBold),
        titleMedium = style(16, displayFont, FontWeight.SemiBold), titleSmall = style(15, displayFont, FontWeight.SemiBold),
        bodyLarge = style(16), bodyMedium = style(14), bodySmall = style(12),
        labelLarge = style(14, sans, FontWeight.Medium), labelMedium = style(12, sans, FontWeight.Medium),
        labelSmall = style(11, sans, FontWeight.SemiBold)
    )
    MaterialTheme(colorScheme = scheme, typography = typography, shapes = Shapes(
        small = RoundedCornerShape(10.dp), medium = RoundedCornerShape(12.dp), large = RoundedCornerShape(16.dp)
    ), content = content)
}

internal class ModuleControls {
    var add: (() -> Unit)? = null
    var hasAction by mutableStateOf(false)
    var actions = emptyMap<String, () -> Unit>()
    var labels by mutableStateOf(emptyList<String>())
    var leading by mutableStateOf<(@Composable () -> Unit)?>(null)
}

internal val LocalModuleControls = staticCompositionLocalOf<ModuleControls?> { null }

@Composable
internal fun ModuleActions(add: (() -> Unit)?, vararg menu: Pair<String, () -> Unit>) {
    val controls = LocalModuleControls.current ?: return
    SideEffect {
        controls.add = add
        controls.hasAction = add != null
        controls.actions = menu.toMap()
        controls.labels = menu.map { it.first }
    }
    DisposableEffect(controls) {
        onDispose { controls.add = null; controls.hasAction = false; controls.labels = emptyList() }
    }
}

@Composable
internal fun ModuleLeading(content: @Composable () -> Unit) {
    val controls = LocalModuleControls.current ?: return
    val latest by rememberUpdatedState(content)
    DisposableEffect(controls) {
        controls.leading = { latest() }
        onDispose { controls.leading = null }
    }
}

internal fun contractRows(key: String): List<JSONObject> {
    contract("strings")
    return requireNotNull(definitions).getJSONArray(key).nutriObjects()
}
