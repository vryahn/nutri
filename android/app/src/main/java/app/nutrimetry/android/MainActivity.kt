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
import androidx.compose.foundation.Image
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
            NutriTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    if (!model.active) Login(model.busy, model.error, model::login)
                    else Home(model)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(connection)
        model.refresh()
    }

    override fun onStop() {
        getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(connection)
        super.onStop()
    }
}

class NutriModel(app: Application) : AndroidViewModel(app) {
    val store = Store(app)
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
                    if (snapshot == null) {
                        val cached = store.cached(date)
                        ensureActive()
                        if (cached.foods.isNotEmpty() || cached.entries.isNotEmpty()) snapshot = cached
                    }
                    val latest = store.load(date)
                    ensureActive()
                    snapshot = latest
                    generation++
                }
            } catch (e: Exception) { failure(e) }
            finally { if (isActive) refreshing = false }
        }
    }

    fun mutate(date: String, entry: JSONObject?, deleteId: String? = null) {
        viewModelScope.launch {
            try {
                writes.withLock {
                    if (entry != null) store.saveEntry(date, entry)
                    else store.deleteEntry(date, requireNotNull(deleteId))
                    val local = store.cached(date)
                    if (day == date && active) snapshot = local
                    refresh()
                }
            } catch (e: Exception) { failure(e) }
        }
    }
}

@Composable
fun NutriTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val ink = Color(0xff071010)
    val white = Color(0xffe9f7f6)
    val muted = if (dark) Color(0xff9cb2b1) else Color(0xff415454)
    val panel = if (dark) Color(0xff182525) else Color(0xffebf3f3)
    val accent = if (dark) Color(0xff3cb8ae) else Color(0xff076f69)
    val foreground = if (dark) white else ink
    val background = if (dark) ink else Color(0xfff3f9f9)
    val surface = if (dark) Color(0xff101a1a) else Color(0xfffcffff)
    val scheme = (if (dark) darkColorScheme() else lightColorScheme()).copy(
        primary = accent, onPrimary = if (dark) ink else Color.White,
        background = background, onBackground = foreground,
        surface = surface, onSurface = foreground, surfaceTint = surface,
        surfaceVariant = panel, onSurfaceVariant = muted, outline = muted,
        surfaceContainer = surface, surfaceContainerLow = surface,
        surfaceContainerHigh = panel, surfaceContainerHighest = panel,
        primaryContainer = panel, onPrimaryContainer = accent,
        secondary = accent, secondaryContainer = panel, onSecondaryContainer = accent,
        error = if (dark) Color(0xffff8888) else Color(0xffa23138)
    )
    MaterialTheme(colorScheme = scheme, content = content)
}

@Composable
private fun Login(busy: Boolean, error: String?, login: (String, String) -> Unit) {
    var email by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    Box(Modifier.safeDrawingPadding().imePadding().fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 440.dp).verticalScroll(rememberScrollState()).padding(28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Surface(shape = MaterialTheme.shapes.large, color = Color(0xff071010)) { Image(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.size(76.dp)) }
            Text("nutri.", style = MaterialTheme.typography.displayMedium, fontWeight = FontWeight.Bold)
            Text("Entra con tu cuenta de Nutrimetry.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(email, { email = it }, Modifier.fillMaxWidth().testTag("email"),
                label = { Text("Correo electrónico") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email))
            OutlinedTextField(password, { password = it }, Modifier.fillMaxWidth().testTag("password"),
                label = { Text("Contraseña") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                visualTransformation = PasswordVisualTransformation())
            if (error != null) Text(error, color = MaterialTheme.colorScheme.error)
            Button({ login(email, password) }, Modifier.fillMaxWidth().heightIn(min = 52.dp),
                enabled = !busy && email.isNotBlank() && password.isNotEmpty()) {
                Text(if (busy) "Conectando…" else "Iniciar sesión")
            }
        }
    }
}

@Composable
private fun Home(model: NutriModel) {
    var page by rememberSaveable { mutableIntStateOf(0) }
    var menu by remember { mutableStateOf(false) }
    val data = model.snapshot
    val tabs = listOf("Hoy", "Catálogo", "Objetivos", "Resumen", "Medidas")
    val icons = listOf(Icons.Outlined.Today, Icons.Outlined.RestaurantMenu, Icons.Outlined.Flag,
        Icons.Outlined.BarChart, Icons.Outlined.MonitorWeight)
    BackHandler(page != 0) { page = 0 }
    Scaffold(topBar = {
        Column(Modifier.statusBarsPadding().padding(horizontal = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("nutri.", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary, modifier = Modifier.weight(1f))
                IconButton({ model.error = null; model.refresh() }) { Icon(Icons.Outlined.Refresh, "Actualizar") }
                Box {
                    IconButton({ menu = true }) { Icon(Icons.Outlined.AccountCircle, "Cuenta") }
                    DropdownMenu(menu, { menu = false }) {
                        DropdownMenuItem(text = { Text("Cerrar sesión") }, enabled = !model.busy,
                            onClick = { menu = false; model.logout() })
                    }
                }
            }
            val notice = listOfNotNull(model.error, data?.syncError,
                if (data?.offline == true && !model.refreshing) "No se pudo actualizar todo · datos locales" else null,
                if ((data?.pending ?: 0) > 0) "Por sincronizar · ${data?.pending}" else null)
            if (model.refreshing) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (notice.isNotEmpty()) Text(notice.distinct().joinToString("\n"),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
    }, bottomBar = {
        NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
            tabs.forEachIndexed { i, title ->
                NavigationBarItem(page == i, { page = i }, { Icon(icons[i], null) },
                    modifier = Modifier.testTag("tab_$i"), label = { Text(title, maxLines = 1) },
                    alwaysShowLabel = false)
            }
        }
    }) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).imePadding(), contentAlignment = Alignment.TopCenter) {
            if (data == null) {
                if (model.error == null) CircularProgressIndicator()
                else Button({ model.error = null; model.refresh() }) { Text("Reintentar") }
            } else key(data.day) {
                Box(Modifier.widthIn(max = 760.dp).fillMaxSize()) {
                    when (page) {
                        0 -> Today(data, model::selectDay, { model.mutate(it.optString("day", data.day), it) },
                            { model.mutate(data.day, null, it) })
                        1 -> Catalog(data, model.store, model::refresh)
                        2 -> Targets(data, model::selectDay)
                        3 -> History(data, model.store, model.generation, model::selectDay)
                        4 -> Measurements(data, model.store, model::selectDay)
                    }
                }
            }
        }
    }
}
