package app.nutrimetry.android

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStreamReader
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.util.UUID

private data class FoodLookup(
    val nutrition: ResolvedFood, val fdc: List<JSONObject> = emptyList(),
    val notice: String? = null, val sweeteners: List<JSONObject> = emptyList()
)

private suspend fun lookupCatalogFood(store: Store, text: String, images: List<ByteArray>): FoodLookup {
    val barcode = enteredFoodBarcode(text)
    if (barcode != null && images.isEmpty()) {
        val off = catalogTry { fetchCatalogOFF(barcode) }
            ?: error(catalogTr("EAN no encontrado en Open Food Facts."))
        return FoodLookup(ResolvedFood(checkedFoodNumbers(off), "off", off.optString("per")),
            sweeteners = off.optJSONArray("sweeteners").catalogObjects())
    }
    val ai = estimateCatalogAI(store, false, if (barcode == null) text else "", images, nutriLanguage == "en")
    val extracted = ai.optString("ean")
    val (ean, conflict) = foodCatalogIdentity(barcode, extracted)
    val generic = if (barcode == null && ai.diaryText("brand") == null && ean == null) ai.diaryText("usda_query") else null
    val (candidate, fdc) = coroutineScope {
        val offWork = async { ean?.let { catalogTry { fetchCatalogOFF(it) } } }
        val fdcWork = async { generic?.let { catalogTry { searchCatalogFDC(store, it) } }.orEmpty() }
        offWork.await() to fdcWork.await()
    }
    val catalog = candidate?.takeIf { validCatalogEan(extracted) || photoMatchesOFF(ai, it) }
    val label = ai.optString("mode") == "etiqueta"
    val notice = when {
        conflict -> "El código de barras de la foto no coincide con el ingresado. Revisa que correspondan al mismo producto."
        candidate != null && catalog == null -> if (label) {
            "Revisa que el código de barras y la foto correspondan al mismo producto. Se usaron los datos de la foto."
        } else "Revisa que el código de barras y la foto correspondan al mismo producto. Se usaron los datos del código."
        catalog != null && label && ai.optString("basis") != catalog.optString("per") ->
            "La etiqueta y Open Food Facts usan bases distintas. Revisa si los valores son por 100 g o por 100 ml."
        else -> null
    }
    if (!label && candidate != null && catalog == null) return FoodLookup(
        ResolvedFood(checkedFoodNumbers(candidate), "off", candidate.optString("per")), notice = notice,
        sweeteners = candidate.optJSONArray("sweeteners").catalogObjects()
    )
    return FoodLookup(resolveFoodSources(ai, catalog), fdc, notice, catalog?.optJSONArray("sweeteners").catalogObjects())
}

private data class FoodSaveAttempt(val request: JSONObject, val snapshot: FoodDraft, val log: Boolean, val review: Boolean)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FoodEditor(
    initial: FoodDraft, data: Snapshot, store: Store, close: () -> Unit, onSave: (JSONObject, Boolean) -> Unit,
    onDelete: () -> Unit, working: Boolean, reload: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val owner = store.owner
    val own = owner != null && initial.original.diaryText("owner") == owner
    val useUS = data.prefs.optString("units") == "us"
    var draft by remember(initial) { mutableStateOf(initial) }
    val creationId = rememberSaveable { UUID.randomUUID().toString() }
    var more by rememberSaveable { mutableStateOf(false) }
    var lookupText by rememberSaveable { mutableStateOf("") }
    var images by remember { mutableStateOf(emptyList<ByteArray>()) }
    var lookupBusy by remember { mutableStateOf(false) }
    var lookupResult by remember { mutableStateOf<FoodLookup?>(null) }
    var lookupError by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableStateOf<FoodSaveAttempt?>(null) }
    val storedFavorites = data.prefs.optJSONArray("fav_micros").catalogStrings().toSet()
    var favorites by remember { mutableStateOf(storedFavorites) }
    var savingFavorite by remember { mutableStateOf(false) }
    LaunchedEffect(storedFavorites) { if (!savingFavorite) favorites = storedFavorites }
    val locked = saving || working
    BackHandler(locked) { /* The write owns the transition until it settles. */ }

    fun update(next: FoodDraft) {
        draft = next.copy(reviewed = false)
        error = null
    }

    fun save(review: Boolean, log: Boolean) {
        if (owner == null || locked || lookupBusy) return
        focus.clearFocus()
        val captured = draft
        val previous = attempt
        val request = try {
            if (previous != null) {
                if (previous.snapshot != captured || previous.log != log || previous.review != review) {
                    error = catalogTr("Reintenta el guardado anterior antes de cambiar el borrador.")
                    return
                }
                previous.request
            } else catalogFoodWrite(captured, owner, if (review) Instant.now() else null, creationId, UUID.randomUUID().toString())
        } catch (failure: Exception) {
            error = catalogError(failure, "No se pudo guardar el alimento.")
            return
        }
        attempt = FoodSaveAttempt(request, captured, log, review)
        saving = true
        error = null
        scope.launch {
            try {
                val receipt = store.submitMutation(request, awaitReceipt = !data.offline)
                val saved = receipt?.optJSONArray("value")?.optJSONObject(0)
                    ?: request.getJSONObject("p_body").copyCatalog()
                        .put("id", if (own) initial.original.getString("id") else creationId)
                        .put("owner", owner)
                attempt = null
                onSave(saved, log)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure is HttpError && failure.rejectsMutation) attempt = null
                error = catalogError(failure, "No se pudo guardar el alimento.")
            } finally {
                saving = false
            }
        }
    }

    fun toggleFavorite(key: String) {
        if (savingFavorite || owner == null) return
        val previous = favorites
        val next = if (key in previous) previous - key else previous + key
        favorites = next
        savingFavorite = true
        scope.launch {
            try {
                store.savePrefs(catalogJson("fav_micros" to JSONArray(next.toList())))
                reload()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                favorites = previous
                error = catalogError(failure, "No se pudo guardar el favorito.")
            } finally {
                savingFavorite = false
            }
        }
    }

    fun lookup() {
        if (lookupBusy || locked) return
        val text = lookupText
        val photos = images
        lookupBusy = true
        lookupError = null
        lookupResult = null
        scope.launch {
            try {
                val result = lookupCatalogFood(store, text, photos)
                with(result.nutrition) { update(draft.withLookup(row, source, basis)) }
                lookupResult = result
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                lookupError = catalogError(failure, "No se pudo obtener datos. Revisa la conexión o intenta con otra descripción/foto.")
            } finally {
                lookupBusy = false
            }
        }
    }

    fun useUSDA(fdc: JSONObject) {
        if (lookupBusy || locked || attempt != null) return
        lookupBusy = true
        lookupError = null
        scope.launch {
            try {
                val row = fetchCatalogFDC(store, fdc.getInt("fdcId"))
                update(draft.withLookup(row, "usda", "100g"))
                lookupResult = FoodLookup(ResolvedFood(row, "usda", "100g"), lookupResult?.fdc.orEmpty())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                lookupError = catalogTr("No se pudo obtener el detalle de USDA.")
            } finally {
                lookupBusy = false
            }
        }
    }

    val pending = attempt
    val editable = !locked && pending == null
    val canSave = draft.name.isNotBlank() && draft.grams != null && !locked && !lookupBusy
    val raw = remember(draft) { draft.entered() }
    val hasMacros = catalogMacroKeys.drop(1).any(raw::has)
    val estimate = catalogNumber(foodEnergy(raw), 1)
    val warnings = remember(draft) { draft.warnings() }
    val scheme = MaterialTheme.colorScheme

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        CatalogHeader(if (draft.editing) "Editar alimento" else "Nuevo alimento", close, !locked)
        if (draft.base) Text(catalogTr("Alimento del catálogo base — al guardar se creará tu propia copia."), color = scheme.primary)
        CatalogAiCard(lookupText, { lookupText = it }, images, { images = it },
            "Describe el alimento, pega un código de barras (EAN) o adjunta una foto de etiqueta/platillo",
            "Etiqueta legible → se transcribe. EAN → Open Food Facts. Si no, estimación IA con chips USDA para genéricos. Siempre por 100 g; revisa antes de guardar.",
            lookupBusy, !editable, lookupError, store.anonymous, ::lookup) {
            lookupResult?.let { result ->
                val outcome = result.nutrition
                val info = when (outcome.source) {
                    "etiqueta" -> "📋 " + catalogTr("Etiqueta transcrita")
                    "off" -> "✔ Open Food Facts: " + outcome.row.catalogName()
                    "usda" -> "USDA: " + outcome.row.catalogName()
                    else -> "≈ " + catalogTr("Estimación IA") + " (" + catalogTr("confianza") + " " +
                        catalogTr(outcome.row.diaryText("confidence") ?: "—") + ")"
                }
                CatalogMessage(info)
                val missing = (catalogMacroKeys + catalogRequiredMicros).filter { outcome.row.catalogValue(it) == null }
                if (missing.isNotEmpty()) FoodWarning(catalogTr("Sin dato fiable de:") + " " + missing.joinToString(", ", transform = ::foodNutrientLabel))
                if (outcome.mismatch.isNotEmpty()) FoodWarning("⚠ " + catalogTr("La etiqueta y Open Food Facts difieren en:") +
                    " " + outcome.mismatch.joinToString(", ", transform = ::foodNutrientLabel) + ".")
                result.notice?.let { FoodWarning("⚠ " + catalogTr(it)) }
                if (result.sweeteners.isNotEmpty()) {
                    val names = result.sweeteners.joinToString(", ") { catalogTr(it.catalogName()) + " (${it.optString("code")})" }
                    CatalogMessage(catalogTr("Open Food Facts reporta edulcorantes:") + " $names. " +
                        catalogTr("La cantidad casi nunca se declara; captúrala en su micro si la conoces."))
                }
            }
        }
        val fdc = lookupResult?.fdc.orEmpty()
        if (fdc.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            fdc.forEach { row ->
                CatalogButton("USDA: " + row.optString("description"), { useUSDA(row) },
                    enabled = editable && !lookupBusy, pill = true)
            }
        }
        CatalogField(draft.name, { update(draft.copy(name = it)) },
            label = catalogTr("Nombre"), keyboardType = KeyboardType.Text, required = true, enabled = editable, tag = "foods.name")
        CatalogField(draft.brand, { update(draft.copy(brand = it)) },
            label = catalogTr("Marca"), keyboardType = KeyboardType.Text, enabled = editable)
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(catalogTr("Valores por"), Modifier.weight(1f), color = scheme.onSurfaceVariant)
                CatalogField(draft.basis, { update(draft.copy(basis = it)) }, Modifier.width(74.dp),
                    label = catalogTr("Base de los valores capturados"), placeholder = "100", header = false, enabled = editable)
                CatalogUnits(listOf("g", "ml"), draft.unit, editable) { update(draft.copy(unit = it)) }
            }
            val basis = catalogAmount(draft.basis)
            val grams = draft.grams
            val convert = catalogTr("se convertirá a 100 g al guardar")
            if (draft.unit == "ml" && draft.densityValue == null) {
                FoodWarning(catalogTr("Elige el tipo de líquido para convertir ml a gramos"))
            } else if (grams == null) FoodWarning(catalogTr("Indica una cantidad base mayor que cero."))
            else if (draft.unit == "ml") {
                Text("${draft.basis} ml × ${draft.density} = ${catalogNumber(grams, 1)} g → $convert", color = scheme.primary)
            } else if (grams != 100.0) Text(convert, color = scheme.primary)
            if (useUS && basis != null && basis > 0) {
                val unit = if (draft.unit == "ml") "fl oz" else "oz"
                val factor = if (unit == "fl oz") 29.5735295625 else 28.349523125
                CatalogMessage("≈ ${catalogNumber(basis / factor)} $unit")
            }
        }

        val promoted = diaryMicros.drop(8).filter { it.key in favorites }
        FoodNutrientGrid(diaryMacros + diaryMicros.take(8) + promoted, draft, favorites, editable,
            if (hasMacros) estimate else "", promoted.map { it.key }.toSet(), ::update, ::toggleFavorite)

        if (draft.macros["kcal"].isNullOrBlank() && hasMacros) {
            CatalogMessage(catalogTr("Si dejas Kcal vacío, se guardará el cálculo por macros (≈ %n).").replace("%n", estimate))
        }
        if (warnings.present) {
            if (draft.reviewed) CatalogMessage(catalogTr("Valores atípicos, ya revisados por ti. El aviso vuelve si cambias los valores."))
            else {
                if (warnings.kcal) FoodWarning("⚠ " + catalogTr("%n kcal no cuadran con los macros (≈ %m kcal por Atwater). El alimento quedará marcado para revisión.")
                    .replace("%n", draft.macros["kcal"].orEmpty()).replace("%m", estimate))
                if (warnings.composition) FoodWarning("⚠ " + catalogTr("Valores inusualmente altos para 100 g. Revisa antes de guardar."))
                warnings.component?.let { FoodWarning("⚠ " + catalogTr("Componente inconsistente") + " · " + catalogTr(it) + ". " + catalogTr("Revisa antes de guardar.")) }
                if (own && pending == null) CatalogButton("Marcar revisado", { save(true, false) }, enabled = canSave)
            }
        }
        Surface(shape = MaterialTheme.shapes.medium, color = scheme.surfaceVariant,
            border = BorderStroke(1.dp, scheme.outlineVariant)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable { more = !more },
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(catalogTr("Más micros (opcional)"), Modifier.weight(1f), color = scheme.onSurfaceVariant)
                    Icon(Icons.Default.ExpandMore, null, Modifier.size(18.dp), tint = scheme.onSurfaceVariant)
                }
                if (more) {
                    CatalogMessage(catalogTr("★ = favorito: aparece arriba junto a los principales."))
                    val all = diaryMicros.drop(8).filterNot { it.key in favorites }
                    for ((category, keys) in foodMicroGroups()) {
                        val members = all.filter { it.key in keys }
                        if (members.isEmpty()) continue
                        Text(catalogTr(category).uppercase(), style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                        FoodNutrientGrid(members, draft, favorites, editable, "", keys, ::update, ::toggleFavorite)
                    }
                }
            }
        }
        val densityOptions = listOf("" to catalogTr("No es líquido")) + catalogDensities.map { (density, label) ->
            density.displayValue() to catalogTr(label) + " (${density.displayValue()} g/ml)"
        } + listOf("other" to catalogTr("Otro…"))
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            CatalogSelect("Líquido", draft.densitySelection, densityOptions, { choice ->
                update(draft.copy(densitySelection = choice, density = if (choice == "other") draft.density else choice,
                    portions = draft.portions.map { it.copy(unit = null, input = null) }))
            }, enabled = editable)
            if (draft.densitySelection == "other") CatalogField(draft.density, { next ->
                update(draft.copy(density = next, portions = draft.portions.map { it.copy(unit = null, input = null) }))
            }, label = catalogTr("Densidad en g/ml"), placeholder = catalogTr("densidad en g/ml"), header = false, enabled = editable)
            CatalogMessage(catalogTr("Si es líquido, al registrar podrás capturar en ml y se convierte a gramos."))
        }
        CatalogPortions(draft.portions, draft.densityValue, useUS, editable) { update(draft.copy(portions = it)) }
        val options = listOf("manual" to "Manual", "etiqueta" to "Etiqueta", "gemini" to "IA (Gemini)",
            "off" to "Open Food Facts", "usda" to "USDA").map { it.first to catalogTr(it.second) }
        CatalogSelect("Fuente", draft.source, options, { update(draft.copy(source = it)) }, enabled = editable)

        error?.let { CatalogMessage(it, true) }
        if (pending != null) {
            CatalogButton(if (saving) "Guardando…" else "Reintentar",
                { save(pending.review, pending.log) }, Modifier.fillMaxWidth(), !saving, primary = true)
        } else {
            if (!draft.editing) CatalogButton("Guardar y registrar", { save(false, true) },
                Modifier.fillMaxWidth(), canSave, primary = true)
            CatalogButton(if (draft.base) "Guardar copia" else "Guardar", { save(false, false) },
                Modifier.fillMaxWidth(), canSave, primary = draft.editing)
            if (own) CatalogButton("Borrar", onDelete, Modifier.fillMaxWidth(), editable && !lookupBusy, danger = true)
        }
    }
}

@Composable
private fun FoodNutrientGrid(
    fields: List<DiaryNutrient>, draft: FoodDraft, favorites: Set<String>, enabled: Boolean, estimate: String,
    stars: Set<String>, update: (FoodDraft) -> Unit, favorite: (String) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        for (line in fields.chunked(2)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Bottom) {
                for ((key, label, unit) in line) {
                    key(key) {
                        val macro = key in catalogMacroKeys
                        val display = (if (macro) foodNutrientLabel(key) else catalogTr(label)) + if (key == "kcal") "" else " ($unit)"
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(Modifier.heightIn(min = 24.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(display, Modifier.weight(1f), color = colors.onSurfaceVariant)
                                if (key in stars) {
                                    val active = key in favorites
                                    IconButton({ favorite(key) }, Modifier.size(44.dp).testTag("foods.favorite.$key"), enabled) {
                                        Icon(if (active) Icons.Default.Star else Icons.Default.StarBorder,
                                            catalogTr(if (active) "Quitar de favoritos" else "Marcar como favorito") + " · " + catalogTr(label),
                                            Modifier.size(18.dp), tint = if (active) colors.primary else colors.onSurfaceVariant)
                                    }
                                }
                            }
                            val value = if (macro) draft.macros[key].orEmpty() else draft.micros[key].orEmpty()
                            CatalogField(value, { text ->
                                if (macro) update(draft.copy(macros = draft.macros + (key to text)))
                                else update(draft.copy(micros = draft.micros + (key to text)))
                            }, label = display, placeholder = if (key == "kcal" && estimate.isNotBlank()) "≈ $estimate" else "",
                                header = false, enabled = enabled, tag = "foods.nutrient.$key")
                        }
                    }
                }
                if (line.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun FoodWarning(text: String) {
    Text(text, color = catalogWarn(), style = MaterialTheme.typography.bodySmall)
}

private fun foodMicroGroups(): List<Pair<String, Set<String>>> {
    val byGroup = contractRows("micros").groupBy { it.optString("cat") }
    return listOf("Lípidos", "Carbohidratos", "Edulcorantes", "Vitaminas", "Minerales",
        "Antioxidantes", "Aminoácidos", "Otros").map { category ->
        category to byGroup[category].orEmpty().map { it.optString("key") }.toSet()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FoodImportSheet(store: Store, offline: Boolean, close: () -> Unit, imported: (List<JSONObject>) -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    var text by rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var attempt by remember { mutableStateOf<JSONObject?>(null) }
    val rows = remember(text) { runCatching { prepareFoodImport(text) } }
    val valid = rows.getOrDefault(emptyList()).mapNotNull(FoodImportRow::payload)
    val canEdit = !busy && attempt == null
    val select = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            try {
                text = withContext(Dispatchers.IO) {
                    val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    val stream = checkNotNull(context.contentResolver.openInputStream(uri))
                    InputStreamReader(stream, decoder).buffered().use { it.readText() }
                }
                error = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = catalogTr("El archivo debe estar en UTF-8.")
            }
        }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri != null) scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    checkNotNull(context.contentResolver.openOutputStream(uri)).bufferedWriter(Charsets.UTF_8).use {
                        it.write(foodCsvHeaders.joinToString(",") + "\n")
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) { error = catalogTr("No se pudo descargar la plantilla.") }
        }
    }

    fun commit() {
        if (busy || valid.isEmpty()) return
        focus.clearFocus()
        val request = attempt ?: catalogMutation("insert", "foods", JSONArray(valid.map {
            it.copyCatalog().put("id", UUID.randomUUID().toString()).put("owner", store.owner)
                .put("created_at", Instant.now().toString())
        }))
        attempt = request
        busy = true
        error = null
        scope.launch {
            try {
                val receipt = store.submitMutation(request, awaitReceipt = !offline)
                val result = (receipt?.optJSONArray("value") ?: request.getJSONArray("p_body")).catalogObjects()
                check(result.size == valid.size) { catalogTr("El servidor no confirmó todos los alimentos.") }
                imported(result)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure is HttpError && failure.rejectsMutation) attempt = null
                error = catalogError(failure, "Error al importar.")
            } finally {
                busy = false
            }
        }
    }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true, confirmValueChange = { !busy })
    ModalBottomSheet(onDismissRequest = { if (!busy) close() }, sheetState = sheetState) {
        Column(Modifier.fillMaxWidth().heightIn(max = 680.dp).imePadding().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(catalogTr("Importar alimentos"), style = MaterialTheme.typography.headlineSmall)
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                CatalogMessage(catalogTr("Pega o sube un CSV: una fila por alimento, valores por 100 g. Columnas: name, kcal, protein_g, carbs_g, fat_g y una por cada micro (p. ej. sodio_mg)."))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CatalogButton("Subir archivo", { select.launch(arrayOf("text/*", "application/csv")) },
                        Modifier.weight(1f), enabled = canEdit)
                    CatalogButton("Descargar plantilla", { export.launch("nutri_alimentos_plantilla.csv") },
                        Modifier.weight(1f), enabled = canEdit)
                }
                CatalogField(text, { text = it; error = null }, label = catalogTr("Pega o sube un CSV"),
                    placeholder = "name,kcal,protein_g,carbs_g,fat_g,sodio_mg\nAvena,389,17,66,7,2",
                    tag = "catalog.csv.text", keyboardType = KeyboardType.Text, header = false, multiline = true, enabled = canEdit)
                val preview = rows.getOrDefault(emptyList())
                if (preview.isNotEmpty()) {
                    val warned = preview.count { it.warnings.isNotEmpty() }
                    CatalogMessage(catalogTr("%n filas · %v se importarán").replace("%n", preview.size.toString())
                        .replace("%v", valid.size.toString()) + if (warned > 0) " · " + catalogTr("%w con ⚠").replace("%w", warned.toString()) else "")
                }
                preview.forEach { row ->
                    Column(Modifier.fillMaxWidth().padding(6.dp)) {
                        Text(row.label)
                        if (row.warnings.isNotEmpty()) FoodWarning("⚠ " + row.warnings.joinToString(", ", transform = ::catalogTr))
                    }
                    HorizontalDivider()
                }
                rows.exceptionOrNull()?.message?.let { CatalogMessage(catalogTr(it), true) }
                error?.let { CatalogMessage(it, true) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CatalogButton("Cancelar", close, Modifier.weight(1f), enabled = !busy)
                val button = if (busy) "Importando…" else if (attempt != null) "Reintentar"
                    else catalogTr("Importar %n").replace("%n", valid.size.toString())
                CatalogButton(button, ::commit, Modifier.weight(1f).testTag("catalog.csv.commit"),
                    enabled = !busy && valid.isNotEmpty(), primary = true)
            }
        }
    }
}
