package app.nutrimetry.android

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.time.LocalDate

class MainActivity : ComponentActivity() {
    private val model by viewModels<NutriModel>()
    private val connection = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = runOnUiThread { model.reconnect() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val dark = when (model.mode) {
                "light" -> false
                "dark" -> true
                else -> isSystemInDarkTheme()
            }
            SideEffect {
                androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            NutriTheme(dark) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    if (!model.active) Login(model)
                    else Home(model)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(connection)
        model.refresh()
        periodic = model.viewModelScope.launch {
            while (isActive) {
                delay(30_000)
                if (!model.refreshing && (model.page == 1 || (model.snapshot?.pending ?: 0) > 0)) model.refresh()
            }
        }
    }

    private var periodic: Job? = null

    override fun onStop() {
        periodic?.cancel()
        getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(connection)
        super.onStop()
    }
}

class NutriModel @JvmOverloads constructor(app: Application, val store: Store = Store(app)) : AndroidViewModel(app) {
    var active by mutableStateOf(store.signedIn)
        private set
    var snapshot by mutableStateOf<Snapshot?>(null)
        private set
    var day by mutableStateOf(LocalDate.now().toString())
        private set
    var error by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)
        private set
    var refreshing by mutableStateOf(false)
        private set
    var generation by mutableIntStateOf(0)
        private set
    private val reads = Mutex()
    private val writes = Mutex()
    private var refreshJob: Job? = null

    var outdated by mutableStateOf(false)
        private set

    init {
        if (store.signedIn && BuildConfig.SUPABASE_URL != "https://nutri-test.invalid") checkVersion()
    }

    private fun checkVersion() {
        if (BuildConfig.SUPABASE_URL == "https://nutri-test.invalid") return
        viewModelScope.launch {
            val version = withContext(Dispatchers.IO) {
                runCatching {
                    val expected = getApplication<Application>().assets.open("native-contract.txt").bufferedReader().use { it.readText().trim() }
                    val link = java.net.URI("https://nutri.vryahn.com/native-contract.json").toURL().openConnection() as java.net.HttpURLConnection
                    try {
                        link.readTimeout = 10000
                        link.connectTimeout = 10000
                        link.useCaches = false
                        link.instanceFollowRedirects = false
                        val raw = link.inputStream.bufferedReader().use { it.readText() }
                        val current = JSONObject(raw).getString("contract")
                        current.matches(Regex("[a-f0-9]{16}")) && current != expected
                    } finally { link.disconnect() }
                }.getOrNull()
            }
            if (version != null) outdated = version
        }
    }

    private fun failure(e: Exception) {
        if (e is CancellationException) throw e
        error = e.message ?: "No se completó la operación. Vuelve a intentarlo."
    }

    fun login(email: String, password: String) {
        if (busy) return
        busy = true
        error = null
        viewModelScope.launch {
            try {
                store.login(email.trim(), password)
                active = true
                checkVersion()
                day = LocalDate.now().toString()
                refresh()
            } catch (e: Exception) { failure(e) }
            finally { busy = false }
        }
    }

    fun logout() {
        if (busy) return
        busy = true
        viewModelScope.launch {
            try {
                refreshJob?.cancelAndJoin()
                writes.withLock { store.logout() }
                active = false
                newFoodQuery = null
                logDate = null
                logSection = null
                logItem = null
                page = 0
                measures = false
                pendingPhotos = 0
                mode = local.getString("theme", "system") ?: "system"
                nutriLanguage = local.getString("language", null) ?: if (java.util.Locale.getDefault().language == "en") "en" else "es"
                snapshot = null
                error = null
            } catch (e: Exception) { failure(e) }
            finally { busy = false }
        }
    }

    fun selectDay(value: String) {
        if (day == value) return
        day = value
        snapshot = null
        refresh()
    }

    fun reconnect() {
        if (snapshot?.offline == true || (snapshot?.pending ?: 0) > 0) refresh()
    }

    fun refresh() {
        if (!active) return
        refreshJob?.cancel()
        val date = day
        refreshing = true
        refreshJob = viewModelScope.launch {
            try {
                reads.withLock {
                    if (active) {
                        val cached = store.cached(date)
                        ensureActive()
                        if (cached.foods.isNotEmpty() || cached.entries.isNotEmpty() || cached.pending > 0) snapshot = cached.copy(offline = snapshot?.offline ?: true)
                    }
                    val latest = store.load(date)
                    ensureActive()
                    snapshot = latest
                    latest.prefs.diaryText("lang")?.let { language(it) }
                    generation++
                }
            } catch (e: Exception) { failure(e) }
            finally { if (isActive) refreshing = false }
        }
    }

    suspend fun updateJournal(entry: JSONObject?, deleteId: String? = null, date: String = day) {
        writes.withLock {
            if (entry != null) store.saveEntry(date, entry)
            else store.deleteEntry(date, requireNotNull(deleteId))
            publishJournal(date)
        }
    }

    suspend fun publishJournal(date: String = day) {
        val local = store.cached(date)
        if (day == date && active) snapshot = local
        refresh()
    }

    fun mutate(date: String, entry: JSONObject?, deleteId: String? = null) {
        viewModelScope.launch {
            try { updateJournal(entry, deleteId, date) } catch (e: Exception) { failure(e) }
        }
    }

    var page by mutableIntStateOf(0)
    var pendingPhotos by mutableIntStateOf(0)
    var measures by mutableStateOf(false)
    var newFoodQuery by mutableStateOf<String?>(null)
    private var logSection: String? = null
    private var logDate: String? = null
    var logItem by mutableStateOf<JSONObject?>(null)
    val anonymous get() = store.anonymous
    private val local = app.getSharedPreferences("nutri", Application.MODE_PRIVATE)
    var mode by mutableStateOf(local.getString("theme", "system") ?: "system")
        private set

    fun setTheme(value: String) {
        mode = value
        if (!anonymous) local.edit().putString("theme", value).apply()
    }

    fun createFood(query: String, journalDay: String = day, journalLabel: String? = null) {
        logDate = journalDay
        logSection = journalLabel
        newFoodQuery = query
        page = 1
    }

    fun clearFoodOrigin() {
        newFoodQuery = null
        logSection = null
        logDate = null
    }

    fun logFood(food: JSONObject) {
        val date = logDate ?: day
        logItem = JSONObject(food.toString()).put("day", date).put("meal_label_id", logSection ?: JSONObject.NULL)
        logDate = null
        logSection = null
        selectDay(date)
        page = 0
    }

    fun openDemo() {
        if (busy) return
        busy = true
        error = null
        viewModelScope.launch {
            try {
                store.demo(nutriLanguage)
                active = true
                checkVersion()
                day = LocalDate.now().toString()
                refresh()
            } catch (e: Exception) { failure(e) }
            finally { busy = false }
        }
    }

    fun language(lang: String) {
        nutriLanguage = lang
        if (!anonymous) local.edit().putString("language", lang).apply()
    }
}

@Composable
private fun Login(model: NutriModel) {
    var email by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding(), contentAlignment = Alignment.Center) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 24.dp)
            .widthIn(max = 320.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Image(painterResource(R.drawable.ic_launcher_foreground), null,
                Modifier.size(72.dp).background(Color(0xff101a1a), RoundedCornerShape(14.dp)))
            Spacer(Modifier.height(12.dp))
            Text(buildAnnotatedString {
                append("nutri")
                withStyle(SpanStyle(color = colors.primary)) { append(".") }
            }, style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(32.dp))
            val inputColors = OutlinedTextFieldDefaults.colors(
                unfocusedContainerColor = colors.surfaceVariant, focusedContainerColor = colors.surfaceVariant,
                unfocusedBorderColor = colors.outlineVariant)
            Text("Email", Modifier.fillMaxWidth(), color = colors.onSurfaceVariant)
            OutlinedTextField(email, { email = it }, Modifier.fillMaxWidth().testTag("email").semantics { contentDescription = "Email" },
                singleLine = true, shape = shape, colors = inputColors,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email))
            Spacer(Modifier.height(16.dp))
            Text(tr("Contraseña"), Modifier.fillMaxWidth(), color = colors.onSurfaceVariant)
            OutlinedTextField(password, { password = it }, Modifier.fillMaxWidth().testTag("password")
                .semantics { contentDescription = tr("Contraseña") }, singleLine = true, shape = shape, colors = inputColors,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            model.error?.let { Text(tr(it), color = colors.error) }
            Spacer(Modifier.height(16.dp))
            Button({
                if (!email.contains('@') || password.isEmpty()) model.error = "Email o contraseña incorrectos."
                else model.login(email, password)
            }, Modifier.fillMaxWidth().heightIn(min = 46.dp).testTag("login.submit"), enabled = !model.busy, shape = shape,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xff027b74), contentColor = Color.White)) {
                Text(tr(if (model.busy) "Entrando…" else "Entrar"), fontSize = 16.sp)
            }
            Spacer(Modifier.height(16.dp))
            OutlinedButton(model::openDemo, Modifier.fillMaxWidth().heightIn(min = 46.dp).testTag("login.demo"),
                enabled = !model.busy, shape = shape, border = BorderStroke(1.dp, colors.outlineVariant),
                colors = ButtonDefaults.outlinedButtonColors(containerColor = colors.surfaceVariant, contentColor = colors.onSurfaceVariant)) {
                Text(tr("Explorar la demo"), fontSize = 16.sp)
            }
            Spacer(Modifier.height(32.dp))
            TextButton({ context.openNutri("/about/") }) { Text(tr("Conoce el proyecto") + " →", color = colors.onSurfaceVariant) }
        }
    }
}

private val tabs = listOf("Hoy", "Alimentos", "Recetas", "Objetivos", "Progreso")
private val tabIcons = listOf(R.drawable.tab_today, R.drawable.tab_foods, R.drawable.tab_recipes, R.drawable.tab_targets, R.drawable.tab_progress)
private val addLabels = listOf("Añadir registro", "Nuevo alimento", "Nueva receta", "Programar fase", "Nueva gráfica", "Registrar medida")

@Composable
private fun Dock(model: NutriModel, controls: ModuleControls) {
    if (WindowInsets.ime.getBottom(LocalDensity.current) > 0) return
    val colors = MaterialTheme.colorScheme
    Box(Modifier.navigationBarsPadding().fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center) {
        Row(Modifier.widthIn(max = 560.dp).fillMaxWidth().clip(CircleShape)
            .background(colors.surfaceVariant.copy(alpha = 0.97f)).border(1.dp, colors.outlineVariant, CircleShape)
            .padding(4.dp).testTag("context.dock"), verticalAlignment = Alignment.CenterVertically) {
            tabs.forEachIndexed { i, label ->
                val active = model.page == i
                val tint = if (active) colors.primary else colors.onSurface
                val highlight = if (active) Modifier.background(colors.background, CircleShape)
                    .border(1.dp, colors.primary.copy(alpha = 0.5f), CircleShape) else Modifier
                Column(Modifier.weight(1f).heightIn(min = 48.dp).then(highlight).clip(CircleShape)
                    .testTag("tab_$i").selectableTab(active) { model.page = i },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center) {
                    Icon(painterResource(tabIcons[i]), null, Modifier.size(21.dp), tint = tint)
                    Text(tr(label), color = tint, style = MaterialTheme.typography.labelSmall,
                        fontSize = 10.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        maxLines = if (LocalDensity.current.fontScale > 1.1f) 3 else 1, overflow = TextOverflow.Ellipsis)
                }
            }
            val action = if (model.page == 4 && model.measures) 5 else model.page
            FilledIconButton({ controls.add?.invoke() }, Modifier.size(48.dp).testTag("context.add"),
                enabled = controls.hasAction, colors = IconButtonDefaults.filledIconButtonColors(
                    containerColor = Color(0xff076a64), contentColor = Color.White)) {
                Icon(Icons.Outlined.Add, tr(addLabels[action]), Modifier.size(28.dp))
            }
        }
    }
}

private fun Modifier.selectableTab(active: Boolean, click: () -> Unit) =
    semantics { selected = active }.clickable(role = Role.Tab, onClick = click)

@Composable
internal fun Home(model: NutriModel) {
    val data = model.snapshot
    var account by remember { mutableStateOf<String?>(null) }
    var more by remember { mutableStateOf(false) }
    val controls = remember(model.page, model.measures) { ModuleControls() }
    val state = rememberSaveableStateHolder()
    val colors = MaterialTheme.colorScheme
    val profile = data?.prefs?.optJSONObject("profile")
    val path = profile?.diaryText("avatar_path")
    val avatar by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, path) {
        value = null
        if (path != null) try {
            val bytes = model.store.storage("GET", "body-photos", path)
            value = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
        } catch (e: java.io.IOException) { model.error = "Foto no disponible" }
    }
    BackHandler(model.page != 0 && account == null) { model.page = 0 }
    BodyPhotosSync(model)
    Scaffold(topBar = {
        Column(Modifier.statusBarsPadding().fillMaxWidth()) {
            Box(Modifier.heightIn(min = 46.dp).fillMaxWidth().padding(horizontal = 12.dp)) {
                if (model.page != 0) Text(tr(tabs[model.page]), Modifier.align(Alignment.Center),
                    style = MaterialTheme.typography.titleMedium)
                Row(Modifier.align(Alignment.CenterEnd), verticalAlignment = Alignment.CenterVertically) {
                    if (model.page == 0) Box(Modifier.weight(1f)) { controls.leading?.invoke() }
                    if (model.pendingPhotos > 0 || data?.offline == true || (data?.pending ?: 0) > 0 || data?.syncError != null) {
                        IconButton({ account = "sync" }, Modifier.testTag("sync")) {
                            Icon(Icons.Outlined.CloudSync, tr("Cambios pendientes de revisión"), tint = colors.primary)
                        }
                    }
                    if (controls.labels.isNotEmpty()) Box {
                        IconButton({ more = true }, Modifier.testTag("module.more")) { Icon(Icons.Outlined.MoreHoriz, tr("Más opciones")) }
                        DropdownMenu(more, { more = false }) {
                            controls.labels.forEach { label ->
                                DropdownMenuItem(text = { Text(tr(label)) }, onClick = { more = false; controls.actions[label]?.invoke() })
                            }
                        }
                    }
                    Box {
                        IconButton({ account = "menu" }, Modifier.testTag("account.menu")) {
                            Avatar(avatar, 28)
                        }
                        AccountMenu(account == "menu", profile, avatar, model) { account = it }
                    }
                }
            }
            if (model.anonymous) Row(Modifier.fillMaxWidth().background(colors.surfaceVariant).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(tr("Demo con datos de ejemplo — los cambios se borran solos."), Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                TextButton({ account = "logout" }) { Text(tr("Salir")) }
            }
            if (model.outdated) Text(tr("Actualiza Nutri para Android. La versión web ha cambiado."),
                Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            val notice = model.error ?: data?.syncError
            if (notice != null) Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(tr(notice), Modifier.weight(1f), color = colors.error, style = MaterialTheme.typography.bodySmall)
                TextButton({ model.error = null; if (data?.syncError != null) account = "sync" else model.refresh() }) {
                    Text(tr(if (data?.syncError != null) "Revisar" else "Reintentar"))
                }
            }
        }
    }, bottomBar = { Dock(model, controls) }) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).imePadding(), contentAlignment = Alignment.TopCenter) {
            if (data == null) {
                if (model.error == null) CircularProgressIndicator()
            } else CompositionLocalProvider(LocalModuleControls provides controls) {
                Column(Modifier.widthIn(max = 900.dp).fillMaxSize()) {
                    if (model.page == 4) Segment(listOf("Dashboard", "Medidas"), if (model.measures) 1 else 0,
                        Modifier.padding(horizontal = 16.dp).testTag("progress.sections")) { model.measures = it == 1 }
                    state.SaveableStateProvider(if (model.page == 4 && model.measures) 5 else model.page) {
                        when (model.page) {
                            0 -> Today(data, model::selectDay, { model.mutate(it.optString("day", data.day), it) },
                                { model.mutate(data.day, null, it) }, model)
                            1, 2 -> Catalog(data, model.store, model::refresh, model, model.page == 2)
                            3 -> Targets(data, model) { model.selectDay(it) }
                            4 -> if (model.measures) Body(data, model) else Dashboard(data, model)
                        }
                    }
                }
            }
        }
    }
    if (account != null && account != "menu") AccountSheet(account.orEmpty(), model, avatar) { account = it }
}

@Composable
internal fun Segment(labels: List<String>, selectedIndex: Int, modifier: Modifier = Modifier, choose: (Int) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(modifier.fillMaxWidth().heightIn(min = 44.dp).clip(RoundedCornerShape(10.dp)).background(scheme.surfaceVariant)
        .padding(3.dp), verticalAlignment = Alignment.CenterVertically) {
        labels.forEachIndexed { i, label ->
            Box(Modifier.weight(1f).heightIn(min = 40.dp).clip(RoundedCornerShape(8.dp))
                .background(if (i == selectedIndex) scheme.secondaryContainer else Color.Transparent)
                .selectableTab(i == selectedIndex) { choose(i) }.padding(3.dp), contentAlignment = Alignment.Center) {
                Text(tr(label), color = if (i == selectedIndex) scheme.onSecondaryContainer else scheme.onSurface, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}
