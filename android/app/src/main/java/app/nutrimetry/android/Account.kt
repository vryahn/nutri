package app.nutrimetry.android

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import org.json.JSONObject
import org.json.JSONArray
import java.time.LocalDate
import java.util.UUID
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.roundToInt

internal fun Context.openNutri(path: String) {
    try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://nutri.vryahn.com$path"))) }
    catch (_: android.content.ActivityNotFoundException) {
        Toast.makeText(this, tr("No se pudo abrir el navegador."), Toast.LENGTH_LONG).show()
    }
}

private fun Bitmap.jpeg(): ByteArray = ByteArrayOutputStream().use {
    check(compress(Bitmap.CompressFormat.JPEG, 90, it))
    it.toByteArray()
}

internal fun Context.photo(uri: Uri): ByteArray {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    fun stream() = requireNotNull(contentResolver.openInputStream(uri))
    stream().use { BitmapFactory.decodeStream(it, null, options) }
    require(options.outWidth > 0 && options.outHeight > 0)
    val size = maxOf(options.outWidth, options.outHeight)
    while (size / options.inSampleSize.coerceAtLeast(1) > 2048) options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
    options.inJustDecodeBounds = false
    val bitmap = requireNotNull(stream().use { BitmapFactory.decodeStream(it, null, options) })
    val orientation = runCatching { stream().use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) } }.getOrDefault(1)
    val scale = (1024f / maxOf(bitmap.width, bitmap.height)).coerceAtMost(1f)
    val matrix = Matrix().apply {
        setScale(if (orientation in listOf(2, 4, 5, 7)) -scale else scale, scale)
        postRotate(when (orientation) { 3, 4 -> 180f; 5, 8 -> 270f; 6, 7 -> 90f; else -> 0f })
    }
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true).jpeg()
}

@Composable
internal fun rememberImagePicker(onImage: (ByteArray) -> Unit): (Boolean) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val done by rememberUpdatedState(onImage)
    var name by rememberSaveable { mutableStateOf("") }
    fun failed() = Toast.makeText(context, tr("No se pudo abrir la imagen."), Toast.LENGTH_LONG).show()
    fun load(uri: Uri, temporary: File? = null) {
        scope.launch {
            try { done(withContext(Dispatchers.IO) { context.photo(uri) }) }
            catch (e: Exception) { if (e is CancellationException) throw e else failed() }
            finally { temporary?.delete() }
        }
    }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let { uri -> load(uri) } }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { saved ->
        if (name.isNotEmpty()) {
            val file = File(context.cacheDir, "camera/$name")
            if (saved) load(Uri.fromFile(file), file) else file.delete()
            name = ""
        }
    }
    return { takePhoto ->
        try {
            if (takePhoto) {
                val file = File.createTempFile("nutri", ".jpg", File(context.cacheDir, "camera").apply { mkdirs() })
                name = file.name
                camera.launch(FileProvider.getUriForFile(context, "${context.packageName}.photos", file))
            } else files.launch(arrayOf("image/*"))
        } catch (_: android.content.ActivityNotFoundException) { failed() }
    }
}

@Composable
internal fun Avatar(avatar: ImageBitmap?, size: Int) {
    val modifier = Modifier.size(size.dp).clip(CircleShape).background(Color(0xff071010))
    if (avatar == null) Image(painterResource(R.drawable.ic_launcher_foreground), tr("Menú de usuario"), modifier)
    else Image(avatar, tr("Menú de usuario"), modifier)
}

@Composable
internal fun AccountMenu(expanded: Boolean, profile: JSONObject?, avatar: ImageBitmap?, model: NutriModel, open: (String?) -> Unit) {
    DropdownMenu(expanded, { open(null) }, Modifier.width(270.dp)) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Avatar(avatar, 42)
            Column {
                val name = listOfNotNull(profile?.diaryText("first_name"), profile?.diaryText("last_name")).joinToString(" ")
                Text(name.ifBlank { if (model.anonymous) "Demo" else model.store.email.substringBefore('@') }, style = MaterialTheme.typography.titleMedium)
                if (model.store.email.isNotEmpty()) Text(model.store.email, fontFamily = nutriMono, fontSize = 11.sp)
            }
        }
        val modes = listOf("system", "light", "dark")
        Segment(listOf("Auto", "Claro", "Oscuro"), modes.indexOf(model.mode), Modifier.padding(horizontal = 8.dp)) {
            model.setTheme(modes[it])
        }
        HorizontalDivider(Modifier.padding(vertical = 6.dp))
        for ((name, title, icon) in listOf(
            Triple("profile", "Perfil", Icons.Outlined.Person),
            Triple("region", "Idioma y unidades", Icons.Outlined.Language),
            Triple("config", "Configuración", Icons.Outlined.Tune),
            Triple("wizard", "Asistente de metas", Icons.Outlined.AutoFixHigh),
            Triple("sync", "Sincronización", Icons.Outlined.CloudSync),
            Triple("logout", "Cerrar sesión", Icons.AutoMirrored.Outlined.Logout)
        )) {
            if (name == "logout") HorizontalDivider()
            DropdownMenuItem(text = { Text(tr(title), color = if (name == "logout") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface) },
                leadingIcon = { Icon(icon, null) }, modifier = Modifier.testTag("account.$name"), onClick = { open(name) })
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NutriSheet(title: String, close: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    ModalBottomSheet(onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface, dragHandle = null) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(tr(title), Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
            IconButton(close) { Icon(Icons.Outlined.Close, tr("Cerrar")) }
        }
        HorizontalDivider()
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

@Composable
internal fun AccountSheet(sheet: String, model: NutriModel, avatar: ImageBitmap?, open: (String?) -> Unit) {
    val snapshot = model.snapshot
    val scope = rememberCoroutineScope()
    var error by remember(sheet) { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    fun close() { if (!busy) open(null) }
    fun run(exit: Boolean = true, task: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                task()
                model.refresh()
                if (exit) open(null)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                error = e.message ?: "No se pudo guardar."
            } finally { busy = false }
        }
    }
    when (sheet) {
        "labels" -> JournalLabels(model) { open("config") }
        "wizard" -> if (snapshot != null) GoalWizard(snapshot, model, ::close) else LaunchedEffect(Unit) { close() }
        "logout" -> {
            if (model.pendingPhotos > 0 || (snapshot?.pending ?: 0) > 0 || snapshot?.syncError != null) {
                AlertDialog(onDismissRequest = ::close, title = { Text(tr("Cerrar sesión")) },
                    text = { Text(tr(if (model.anonymous) "Si sales de la demo, no podrás recuperar los cambios pendientes."
                        else "Los cambios pendientes se sincronizarán al volver a esta cuenta.")) },
                    confirmButton = { TextButton({ model.logout(); close() }) { Text(tr("Salir")) } },
                    dismissButton = { TextButton(::close) { Text(tr("Cancelar")) } })
            } else LaunchedEffect(Unit) { model.logout(); close() }
        }
        "password" -> PasswordSheet(model, { open("profile") })
        "sync" -> SyncSheet(model, ::close)
        "profile", "config", "region" -> {
            val prefs = snapshot?.prefs ?: JSONObject()
            val reviewed = remember(sheet) { prefs.mergedWith(null) }
            val context = LocalContext.current
            NutriSheet(when (sheet) { "config" -> "Configuración"; "region" -> "Idioma y unidades"; else -> "Perfil" }, ::close) {
                when (sheet) {
                    "profile" -> ProfileForm(prefs.optJSONObject("profile") ?: JSONObject(), avatar, model.anonymous,
                        { open("password") }) { profile, image, previous -> run { model.store.saveProfile(profile, image, previous, reviewed) } }
                    "config" -> ConfigForm(prefs, { open("labels") }, { context.openNutri("/agentes") }) {
                        run { model.store.savePrefs(it,reviewed) }
                    }
                    "region" -> {
                        var units by remember { mutableStateOf(prefs.diaryText("units") ?: "metric") }
                        Segment(listOf("🇲🇽 Español", "🇺🇸 English"), if (nutriLanguage == "en") 1 else 0) {
                            val lang = if (it == 0) "es" else "en"
                            run(false) { model.store.savePrefs(JSONObject().put("lang", lang)); model.language(lang) }
                        }
                        Segment(listOf("Métrico · g · ml", "Imperial · oz · fl oz"), if (units == "us") 1 else 0) {
                            val value = if (it == 1) "us" else "metric"
                            run(false) { model.store.savePrefs(JSONObject().put("units", value)); units = value }
                        }
                        Text(if (units == "us") "5.3 oz · 8.5 fl oz" else "150 g · 250 ml", fontFamily = nutriMono)
                        Button(::close) { Text(tr("Listo")) }
                    }
                }
                if (busy) LinearProgressIndicator()
                error?.let { Text(tr(it), color = MaterialTheme.colorScheme.error) }
            }
        }
    }
}

@Composable
private fun ProfileForm(original: JSONObject, avatar: ImageBitmap?, demo: Boolean, password: () -> Unit,
                        save: (JSONObject, ByteArray?, String?) -> Unit) {
    val profile = remember { original.mergedWith(null) }
    val inputs = remember { mutableStateMapOf<String, String>() }
    var remove by remember { mutableStateOf(false) }
    var image by remember { mutableStateOf<ByteArray?>(null) }
    var crop by remember { mutableStateOf<Bitmap?>(null) }
    val picker = rememberImagePicker { crop = BitmapFactory.decodeByteArray(it, 0, it.size) }
    val preview = remember(image) { image?.let { BitmapFactory.decodeByteArray(it, 0, it.size).asImageBitmap() } }
    val context = LocalContext.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Avatar(if (remove) null else preview ?: avatar, 64)
        TextButton({ picker(true) }) { Text(tr("Tomar foto")) }
        TextButton({ picker(false) }) { Text(tr("Archivos")) }
    }
    if (!remove && (image != null || !profile.isNull("avatar_path"))) TextButton({ image = null; remove = true }) {
        Text(tr("Quitar foto"), color = MaterialTheme.colorScheme.error)
    }
    crop?.let { source ->
        var scale by remember { mutableFloatStateOf(1f) }
        var horizontal by remember { mutableFloatStateOf(0.5f) }
        var vertical by remember { mutableFloatStateOf(0.5f) }
        val result = remember(scale, horizontal, vertical) {
            val side = (minOf(source.width, source.height) / scale).roundToInt().coerceAtLeast(1)
            Bitmap.createBitmap(source, ((source.width - side) * horizontal).roundToInt(), ((source.height - side) * vertical).roundToInt(), side, side)
        }
        AlertDialog(onDismissRequest = { crop = null }, title = { Text(tr("Foto de perfil")) },
            text = { Column {
                Image(result.asImageBitmap(), null, Modifier.size(154.dp).clip(CircleShape))
                Text(tr("Zoom")); Slider(scale, { scale = it }, valueRange = 1f..4f)
                Text(tr("Horizontal")); Slider(horizontal, { horizontal = it })
                Text(tr("Vertical")); Slider(vertical, { vertical = it })
            } },
            confirmButton = { TextButton({ image = Bitmap.createScaledBitmap(result, 512, 512, true).jpeg(); remove = false; crop = null }) { Text(tr("Listo")) } },
            dismissButton = { TextButton({ crop = null }) { Text(tr("Cancelar")) } })
    }
    val names = mapOf("first_name" to "Nombre", "middle_name" to "Segundo nombre", "last_name" to "Apellidos",
        "dob" to "Nacimiento", "height_cm" to "Altura (cm)")
    fun value(key: String) = inputs[key] ?: if (profile.isNull(key)) "" else profile.optString(key)
    for ((key, label) in names) {
        OutlinedTextField(value(key), { inputs[key] = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text(tr(label)) },
            keyboardOptions = KeyboardOptions(keyboardType = if (key == "height_cm") KeyboardType.Decimal else KeyboardType.Text),
            placeholder = { if (key == "dob") Text(tr("AAAA-MM-DD")) },
            trailingIcon = if (key == "dob") {{ IconButton({
                val date = runCatching { LocalDate.parse(value(key)) }.getOrDefault(LocalDate.now())
                android.app.DatePickerDialog(context, { _, y, m, d -> inputs[key] = LocalDate.of(y,m+1,d).toString() },
                    date.year, date.monthValue-1, date.dayOfMonth).show()
            }) { Icon(Icons.Outlined.CalendarMonth, tr("Elegir fecha")) } }} else null)
    }
    val sexes = listOf("m","f","x")
    Segment(listOf("Masculino", "Femenino", "Prefiero no decir"), sexes.indexOf(value("sex"))) { inputs["sex"] = sexes[it] }
    if (!demo) TextButton(password) { Text(tr("Cambiar contraseña")) }
    val invalid = when {
        value("dob").isNotBlank() && runCatching { LocalDate.parse(value("dob")) }.isFailure -> "Fecha de nacimiento inválida."
        value("height_cm").isNotBlank() && (value("height_cm").quantity() ?: 0.0) <= 0 -> "Altura inválida."
        else -> null
    }
    if (invalid != null) Text(tr(invalid), color = MaterialTheme.colorScheme.error)
    Button({
        val next = profile.mergedWith(null)
        for ((key, raw) in inputs) {
            if (raw.isBlank()) next.remove(key)
            else if (key == "height_cm") next.put(key, raw.quantity())
            else next.put(key, raw.trim())
        }
        if (remove) next.remove("avatar_path")
        save(next, image, profile.diaryText("avatar_path"))
    }, enabled = invalid == null) { Text(tr("Guardar")) }
}

@Composable
private fun PasswordSheet(model: NutriModel, close: () -> Unit) {
    var password by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }
    var error by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    NutriSheet("Cambiar contraseña", close) {
        for (i in 0..1) {
            var show by remember { mutableStateOf(false) }
            OutlinedTextField(if (i == 0) password else confirmation, { if (i == 0) password = it else confirmation = it },
                label = { Text(tr(if (i == 0) "Nueva contraseña" else "Confirmar contraseña")) },
                singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = { IconButton({ show = !show }) {
                    Icon(if (show) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility, tr(if (show) "Ocultar" else "Mostrar"))
                } })
        }
        if (error) Text(tr("No se pudo actualizar la contraseña. Intenta de nuevo."), color = MaterialTheme.colorScheme.error)
        Button({
            saving = true
            scope.launch {
                try { model.store.changePassword(password); password = ""; confirmation = ""; close() }
                catch (_: java.io.IOException) { error = true }
                finally { saving = false }
            }
        }, enabled = !saving && password.length >= 6 && password == confirmation) { Text(tr("Guardar")) }
    }
}

@Composable
private fun ConfigForm(prefs: JSONObject, labels: () -> Unit, connect: () -> Unit, save: (JSONObject) -> Unit) {
    fun merge(base: JSONObject, patch: JSONObject?): JSONObject {
        val result = JSONObject(base.toString())
        patch?.keys()?.forEach { name ->
            val sub = result.optJSONObject(name)
            result.put(name, if (sub == null) patch.get(name) else merge(sub, patch.optJSONObject(name)))
        }
        return result
    }
    var bands by remember { mutableStateOf(merge(contract("bands"), prefs.optJSONObject("adherence_bands"))) }
    var sleep by remember { mutableDoubleStateOf(prefs.diaryNumber("sueno_umbral_h") ?: 6.0) }
    var mode by remember { mutableIntStateOf(0) }
    val goal = listOf("default","deficit","volumen","mantenimiento","recomposicion")[mode]
    Text(tr("Adherencia"), style = MaterialTheme.typography.titleLarge)
    Text(tr("Rango de gracia por arquetipo. Afecta los colores de Hoy y Dashboard."))
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf("Sin régimen", "Déficit", "Volumen", "Mant.", "Recomp.").forEachIndexed { i, text ->
            FilterChip(mode == i, { mode = i }, { Text(tr(text)) })
        }
    }
    val specs = listOf(Triple("diana","okUnder","En meta · defecto"),Triple("diana","okOver","En meta · exceso"),
        Triple("diana","warnUnder","Aviso · defecto"),Triple("diana","warnOver","Aviso · exceso"),
        Triple("rango","ok","Carbs · Grasa · En meta"),Triple("rango","warn","Carbs · Grasa · Aviso"),
        Triple("techo","warn","Holgura sobre el techo antes del aviso"))
    for ((group, field, label) in specs) {
        fun section(json: JSONObject) = if (group == "diana") json.getJSONObject(group).getJSONObject(goal) else json.getJSONObject(group)
        val amount = (section(bands).getDouble(field) * 100).roundToInt()
        val max = when (group) { "techo" -> 30; "rango" -> if (field == "warn") 60 else 50; else -> 50 }
        Text(tr(label) + " · $amount%")
        Slider(amount.toFloat().coerceIn(0f,max.toFloat()), { number ->
            val next = JSONObject(bands.toString())
            val values = section(next).put(field, number.roundToInt() / 100.0)
            for (suffix in listOf("","Under","Over")) {
                if (values.has("ok$suffix")) values.put("warn$suffix", maxOf(values.getDouble("ok$suffix"), values.getDouble("warn$suffix")))
            }
            bands = next
        }, valueRange = 0f..max.toFloat(), steps = max - 1)
    }
    Text(tr("Sodio") + " · 1500–2300 mg · " + tr("Piso operativo fijo de Nutri."))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(tr("Sueño"), Modifier.weight(1f))
        IconButton({ sleep = maxOf(1.0, sleep-0.5) }) { Icon(Icons.Outlined.Remove, tr("Menos")) }
        Text("$sleep h")
        IconButton({ sleep = minOf(12.0, sleep+0.5) }) { Icon(Icons.Outlined.Add, tr("Más")) }
    }
    TextButton(labels) { Text(tr("Secciones de comida")) }
    TextButton(connect) { Text(tr("Conectar agente de IA")) }
    Row {
        TextButton({ bands = merge(contract("bands"), null) }) { Text(tr("Restaurar")) }
        Button({ save(JSONObject().put("adherence_bands", bands).put("sueno_umbral_h", sleep)) }) { Text(tr("Guardar")) }
    }
}

@Composable
private fun SyncSheet(model: NutriModel, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var problems by remember { mutableStateOf(emptyList<JSONObject>()) }
    var discard by remember { mutableStateOf<JSONObject?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(model.generation) {
        try { problems = model.store.problems() }
        catch (_: Exception) { error = "No se pudo abrir la cola de cambios de esta cuenta." }
    }
    fun resolve(id: String, remove: Boolean, reviewed: List<String> = listOf(id)) {
        scope.launch {
            try { model.store.resolveProblem(id, remove, reviewed); model.refresh(); close() }
            catch (e: java.io.IOException) { error = e.message }
        }
    }
    NutriSheet("Sincronización", close) {
        Text(tr(if (model.snapshot?.offline == true) "Sin conexión" else "Cambios pendientes") + " · ${(model.snapshot?.pending ?: 0) + model.pendingPhotos}")
        for (operation in problems) {
            val request = operation.getJSONObject("request")
            val id = request.getString("p_id")
            Text(request.getString("p_resource") + " · " + operation.optString("day"))
            Text(tr(operation.optString("failed")), color = MaterialTheme.colorScheme.error)
            var detail by remember(id) { mutableStateOf(false) }
            TextButton({ detail = !detail }) { Text(tr("Ver cambio local")) }
            if (detail) Text(request.opt("p_body")?.toString().orEmpty(), fontFamily = nutriMono, fontSize = 12.sp)
            TextButton({ resolve(id, false) }) { Text(tr("Reintentar")) }
            TextButton({ discard = operation }) { Text(tr("Descartar cambio local")) }
        }
        error?.let { Text(tr(it), color = MaterialTheme.colorScheme.error) }
        Button({ model.refresh(); close() }) { Text(tr("Actualizar")) }
    }
    discard?.let { operation ->
        val id = operation.getJSONObject("request").getString("p_id")
        val ids = operation.getJSONArray("affectedIds")
        val labels = operation.getJSONArray("affectedLabels")
        val reviewed = List(ids.length()) { ids.getString(it) }
        AlertDialog(onDismissRequest = { discard = null }, title = { Text(tr("¿Descartar el cambio local?")) },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(tr("Se descartarán estos cambios locales y sus dependencias") + " · " + reviewed.size)
                for (i in reviewed.indices) Text(labels.getString(i))
            } },
            confirmButton = { TextButton({ discard = null; resolve(id, true, reviewed) }) { Text(tr("Descartar")) } },
            dismissButton = { TextButton({ discard = null }) { Text(tr("Cancelar")) } })
    }
}
