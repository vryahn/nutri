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
        fun family(file: String, weight: Int) = FontFamily(
            Typeface.Builder(assets, file).setFontVariationSettings("'wght' $weight").setWeight(weight).build()
                ?: Typeface.createFromAsset(assets, file)
        )
        sans = family("Inter.ttf", 450)
        displayFont = family("SpaceGrotesk.ttf", 650)
        nutriMono = family("JetBrainsMono.ttf", 500)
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
        "Actualizar" -> "Refresh"
        "Actualiza los objetivos antes de editar." -> "Refresh targets before editing."
        "Actualiza Nutri para Android. La versión web ha cambiado." -> "Update Nutri for Android. The web version has changed."
        "Ajustar mín/máx por nutriente" -> "Set minimums and maximums per nutrient"
        "Altura inválida." -> "Invalid height."
        "Anterior" -> "Previous"
        "Aplicar a toda la semana" -> "Apply to the whole week"
        "Añadir fecha específica" -> "Add a date override"
        "Borrar fecha" -> "Delete date override"
        "Cambio de carbohidratos (g)" -> "Carbohydrate change (g)"
        "Cambios pendientes" -> "Pending changes"
        "Carbs · Grasa · Aviso" -> "Carbs · Fat · Warning"
        "Carbs · Grasa · En meta" -> "Carbs · Fat · On target"
        "Completar carbohidratos" -> "Fill remaining carbohydrates"
        "Conéctate para descargar el catálogo antes de registrar agua por primera vez." -> "Go online to download the catalog before logging water for the first time."
        "Configura tu fase" -> "Set up your phase"
        "Confirmar" -> "Confirm"
        "Contraseña inválida." -> "Invalid password."
        "Correo o contraseña incorrectos." -> "Incorrect email or password."
        "Crear versión desde hoy" -> "Create a version starting today"
        "Define tu semana, tus nutrientes y las fechas especiales. Revisa el resumen antes de guardar." -> "Set up your week, nutrients, and date overrides. Review the summary before saving."
        "Demasiadas solicitudes. Inténtalo de nuevo en un momento." -> "Too many requests. Try again in a moment."
        "Editar meta" -> "Edit goal"
        "El cambio ya está en la cola." -> "The change is already queued."
        "El cambio ya no está pendiente." -> "The change is no longer pending."
        "El mínimo de sodio se ajustará a 1500 mg." -> "The sodium minimum will be set to 1,500 mg."
        "El mínimo supera el máximo." -> "The minimum is greater than the maximum."
        "El registro cambió. Vuelve a abrirlo para editar." -> "The entry changed. Reopen it to edit."
        "El registro cambió en otra sesión." -> "The entry changed in another session."
        "El registro ya no está disponible." -> "The entry is no longer available."
        "El servidor no confirmó el cambio." -> "The server did not confirm the change."
        "El servidor no confirmó el lote." -> "The server did not confirm the batch."
        "El servidor rechazó un cambio pendiente." -> "The server rejected a pending change."
        "Energía y macros" -> "Energy and macros"
        "Falta configurar la conexión de Nutri." -> "Nutri's connection needs to be configured."
        "Fecha de nacimiento inválida." -> "Invalid date of birth."
        "Fecha final" -> "End date"
        "Historial" -> "History"
        "Identificador de registro inválido." -> "Invalid entry ID."
        "Kcal máximas" -> "Maximum kcal"
        "Kcal mínimas" -> "Minimum kcal"
        "La cola cambió. Vuelve a abrir Sincronización para revisar los cambios." -> "The queue changed. Reopen Sync to review the changes."
        "La IA requiere una cuenta permanente." -> "AI features require a permanent account."
        "Las propuestas requieren revisión en el plan maestro." -> "Review proposals in the master plan."
        "Los datos cambiaron en otro dispositivo. Vuelve a cargar e inténtalo de nuevo." -> "The data changed on another device. Reload and try again."
        "Mostrar" -> "Show"
        "Máx" -> "Max"
        "Mín" -> "Min"
        "No se pudo abrir el navegador." -> "Could not open the browser."
        "No se pudo cerrar la sesión en el dispositivo." -> "Could not sign out on this device."
        "No se pudo guardar en el dispositivo." -> "Could not save on this device."
        "No se pudo guardar la sesión de forma segura." -> "Could not save the session securely."
        "No se pudo iniciar la demo." -> "Could not start the demo."
        "No se pudieron evaluar las reglas. Reintenta al recuperar la conexión." -> "Could not evaluate the rules. Try again when you're back online."
        "Nutri recibió una respuesta inesperada." -> "Nutri received an unexpected response."
        "Objetivo fuera del rango" -> "Target is outside the range"
        "Ocultar" -> "Hide"
        "Propuesta pendiente" -> "Pending proposal"
        "Referencia vencida" -> "Expired reference"
        "Revisa el plan maestro antes de cambiar las metas." -> "Review the master plan before changing targets."
        "Revisa los límites de energía." -> "Check the energy limits."
        "Revisa los valores de las reglas." -> "Check the rule values."
        "Revisar" -> "Review"
        "Revisar el plan y elevar la ingesta. La banda necesita revisión." -> "Review the plan and increase your intake. The target range needs review."
        "Se descartarán estos cambios locales y sus dependencias" -> "These local changes and their dependencies will be discarded"
        "Se reemplazarán" -> "Will be replaced"
        "Selecciona un alimento o una receta." -> "Select a food or recipe."
        "Seleccionado" -> "Selected"
        "Sin conexión con Nutri. Tus cambios siguen en el dispositivo." -> "Can't connect to Nutri. Your changes are still on this device."
        "Sin fase vigente" -> "No active phase"
        "Sin objetivo de energía" -> "No energy target"
        "Sin seleccionar" -> "Not selected"
        "Sincronización" -> "Sync"
        "Valor inválido" -> "Invalid value"
        "Ver cambio local" -> "View local change"
        "Ver día" -> "View day"
        "Vuelve a iniciar sesión para sincronizar." -> "Sign in again to sync."
        "Revisa los macros por 100 g." -> "Check the macros per 100 g."
        "La energía declarada difiere de los macros." -> "The reported energy differs from the macros."
        "Indica una base y una densidad válidas para convertir ml a gramos." ->
            "Enter a valid base amount and density to convert mL to grams."
        "Cada franja es un macronutriente (proteína, carbos, grasa) y su grosor es cuánto pesó ese día en tus calorías." ->
            "Each band represents a macronutrient (protein, carbs, or fat). Its thickness shows its share of that day's calories."
        "¿Borrar la fase programada y sus siete días?" -> "Delete the scheduled phase and all seven days?"
        "¿Descartar cambios?" -> "Discard changes?"
        "¿Modificar toda la fase vigente, incluidos los días anteriores?" -> "Change the entire active phase, including past days?"
        "¿Reemplazar las fechas indicadas?" -> "Replace these dates?"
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
        secondary = if (dark) Color(0xff069c92) else Color(0xff047972), onSecondary = if (dark) ink else Color.White,
        secondaryContainer = if (dark) Color(0xff5c6064) else Color.White, onSecondaryContainer = foreground,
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
