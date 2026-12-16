package app.nutrimetry.android

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class Store(context: Context, private val transport: ((String, String, JSONObject?) -> String)? = null) {
    private val root = File(context.noBackupFilesDir, "nutri")
    private val sessionFile = File(root, "session")
    private val auth = Mutex()
    private val disk = Mutex()
    private val refreshData = Mutex()
    @Volatile private var session: Session? = readSession()
    val signedIn: Boolean get() = session != null
    val owner: String? get() = session?.owner

    suspend fun login(email: String, password: String) = withContext(Dispatchers.IO) {
        auth.withLock {
            val response = try {
                request("POST", "auth/v1/token", "grant_type=password", json("email" to email, "password" to password))
            } catch (error: HttpError) {
                if (error.status in setOf(400, 401, 422)) throw StoreError("Correo o contraseña incorrectos.")
                throw error
            }
            persistSession(Session.from(parseObject(response)))
        }
    }

    suspend fun logout() = withContext(Dispatchers.IO) {
        val signingOut = session ?: return@withContext
        try {
            token(signingOut)
        } catch (_: IOException) {
            // Local sign-out remains available if the token cannot be refreshed.
        }
        val previous = auth.withLock {
            val active = session ?: return@withLock null
            if (active.scope != signingOut.scope) return@withLock null
            AtomicFile(sessionFile).delete()
            if (sessionFile.exists()) throw StoreError("No se pudo cerrar la sesión en el dispositivo.")
            session = null
            active
        } ?: return@withContext
        // Revoke this device's session when reachable. Local sign-out works offline.
        try {
            request("POST", "auth/v1/logout", "scope=local", token = previous.access)
        } catch (_: IOException) {
            // A revoked or unreachable session is already removed from this device.
        }
    }

    suspend fun cached(day: String): Snapshot = withContext(Dispatchers.IO) {
        val date = LocalDate.parse(day).toString()
        val active = requireSession()
        disk.withLock { makeSnapshot(requireSession(active.scope), date, offline = true) }
    }

    suspend fun load(day: String): Snapshot = withContext(Dispatchers.IO) {
        val date = LocalDate.parse(day).toString()
        val active = requireSession()
        refreshData.withLock {
            requireSession(active.scope)
            val drainError = fetchError { drain(active) }
            if (drainError is StoreError && drainError.message == SESSION_REQUIRED) {
                return@withLock disk.withLock { makeSnapshot(requireSession(active.scope), date, true, drainError.message) }
            }
            val errors = supervisorScope {
                val diary = async { fetchError { refreshDay(active, date) } }
                val catalog = async { fetchError { refreshCatalog(active) } }
                val settings = async { fetchError { refreshSettings(active) } }
                listOfNotNull(drainError, diary.await(), catalog.await(), settings.await())
            }
            val error = errors.firstOrNull { it !is NetworkError }
            disk.withLock {
                makeSnapshot(requireSession(active.scope), date, errors.isNotEmpty(), error?.message)
            }
        }
    }

    suspend fun saveEntry(day: String, entry: JSONObject) = withContext(Dispatchers.IO) {
        val date = LocalDate.parse(day).toString()
        val active = requireSession()
        disk.withLock {
            requireSession(active.scope)
            val queue = queue(active.owner)
            val snapshot = makeSnapshot(active, date, true, queue = queue)
            val id = uuid(entry.string("id") ?: UUID.randomUUID().toString())
            val existing = snapshot.entries.firstOrNull { it.string("id") == id }
            val grams = entry.optDouble("water_ml", entry.optDouble("grams"))
            if (!grams.isFinite() || grams <= 0) throw StoreError("Ingresa una cantidad mayor a cero.")
            val label = nullableUuid(if (entry.has("meal_label_id")) entry.string("meal_label_id") else existing?.string("meal_label_id"))
            val operationId = UUID.randomUUID().toString()
            if (existing != null) {
                if ((entry.has("edit_revision") && entry.string("edit_revision") != existing.string("edit_revision")) ||
                    (entry.has("original_grams") && entry.optDouble("original_grams") != existing.optDouble("grams")) ||
                    (entry.has("original_meal_label_id") && entry.string("original_meal_label_id") != existing.string("meal_label_id"))) {
                    throw StoreError("El registro cambió. Vuelve a abrirlo para editar.")
                }
                val changes = JSONObject()
                if (grams != existing.optDouble("grams")) changes.put("grams", grams)
                if (label != existing.string("meal_label_id")) changes.put("meal_label_id", label ?: JSONObject.NULL)
                if (changes.length() == 0) return@withLock
                val expected = existing.pick("edit_revision", "grams", "meal_label_id")
                val body = json("p_id" to id, "p_edit_id" to operationId, "p_expected" to expected, "p_changes" to changes)
                val row = existing.copyFrom(changes).put("edit_revision", operationId)
                append(queue, active, date, id, mutation(operationId, "rpc", "edit_entry", body), row)
            } else {
                // A stale edit must never be replayed as an insert.
                val restore = entry.optBoolean("restore_deleted")
                if ((entry.has("edit_revision") || entry.has("original_grams")) && !restore) throw StoreError("El registro ya no está disponible.")
                val foodId = if (entry.has("water_ml")) waterFood(active, snapshot, queue) else nullableUuid(entry.string("food_id"))
                val recipeId = nullableUuid(entry.string("recipe_id"))
                if ((foodId == null) == (recipeId == null)) throw StoreError("Selecciona un alimento o una receta.")
                val body = json(
                    "id" to id, "day" to date, "food_id" to foodId, "recipe_id" to recipeId,
                    "meal_label_id" to label, "grams" to grams, "created_at" to Instant.now().toString(),
                )
                if (restore) for (key in listOf("sort_order", "created_at", "edit_revision")) {
                    if (entry.has(key)) body.put(key, entry.get(key))
                }
                val row = JSONObject(body.toString()).put("owner", active.owner)
                append(queue, active, date, id, mutation(operationId, "insert", "entries", body), row)
            }
            writeFile(accountFile(active.owner, "queue"), queue)
        }
    }

    suspend fun deleteEntry(day: String, id: String) = withContext(Dispatchers.IO) {
        val date = LocalDate.parse(day).toString()
        val entryId = uuid(id)
        val active = requireSession()
        disk.withLock {
            requireSession(active.scope)
            val queue = queue(active.owner)
            val row = makeSnapshot(active, date, true, queue = queue).entries.firstOrNull { it.string("id") == entryId }
                ?: return@withLock
            val request = mutation(UUID.randomUUID().toString(), "delete", "entries", null,
                json("id" to "eq.$entryId", "day" to "eq.$date"), row.pick("edit_revision", "grams", "meal_label_id"))
            append(queue, active, date, entryId, request, null)
            writeFile(accountFile(active.owner, "queue"), queue)
        }
    }

    suspend fun get(table: String, query: String): List<JSONObject> = withContext(Dispatchers.IO) {
        val active = requireSession()
        val result = parseArray(rest(active, "GET", table, query)).objects()
        requireSession(active.scope)
        result
    }

    suspend fun write(table: String, method: String, query: String, body: JSONObject): Unit = withContext(Dispatchers.IO) {
        require(method in setOf("POST", "PUT", "PATCH", "DELETE"))
        val active = requireSession()
        rest(active, method, table, query, if (method == "DELETE") null else body)
        requireSession(active.scope)
    }

    private suspend fun drain(active: Session) {
        while (true) {
            val operation = disk.withLock {
                requireSession(active.scope)
                queue(active.owner).getJSONArray("operations").optJSONObject(0)
            } ?: return
            check(operation.getString("owner") == active.owner)
            val payload = operation.getJSONObject("request")
            var rejection: HttpError? = null
            val receipt = try {
                parseObject(rest(active, "POST", "rpc/offline_mutation", body = payload)).also {
                    if (!it.has("value")) throw StoreError("El servidor no confirmó el cambio.")
                }
            } catch (error: HttpError) {
                if (!error.rejectsMutation) throw error
                rejection = error
                null
            }
            disk.withLock {
                requireSession(active.scope)
                val queue = queue(active.owner)
                val operations = queue.getJSONArray("operations")
                check(operations.getJSONObject(0).getJSONObject("request").getString("p_id") == payload.getString("p_id"))
                if (receipt != null) applyReceipt(active, operation, receipt)
                val remaining = operations.objects().drop(1).filterNot {
                    // A rejected sentinel cannot support any of the waiting water entries.
                    rejection != null && payload.string("p_resource") == "foods" &&
                        it.optJSONObject("row")?.string("food_id") == operation.string("id")
                }
                queue.put("operations", JSONArray(remaining))
                rejection?.let {
                    queue.put("error", if (it.code == "PT409")
                        "Un registro cambió en otro dispositivo. Revisa la bitácora antes de repetir el cambio."
                    else "El servidor rechazó un cambio pendiente. Revisa el registro y sus datos.")
                }
                writeFile(accountFile(active.owner, "queue"), queue)
            }
        }
    }

    private fun applyReceipt(active: Session, operation: JSONObject, receipt: JSONObject) {
        val payload = operation.getJSONObject("request")
        val id = operation.getString("id")
        if (payload.string("p_resource") == "foods") {
            val food = receipt.getJSONArray("value").getJSONObject(0)
            val file = accountFile(active.owner, "catalog")
            val catalog = readObject(file) ?: JSONObject()
            val foods = catalog.optJSONArray("foods").objects().associateBy { it.getString("id") }.toMutableMap()
            foods[id] = food
            writeFile(file, catalog.put("foods", JSONArray(foods.values)))
            return
        }
        val day = operation.getString("day")
        val file = accountFile(active.owner, "day-$day")
        val stored = readObject(file) ?: JSONObject()
        val rows = stored.optJSONArray("entries").objects().associateBy { it.getString("id") }.toMutableMap()
        when (payload.getString("p_kind")) {
            "delete" -> rows.remove(id)
            "rpc" -> rows[id] = receipt.getJSONObject("value")
            "insert" -> {
                val confirmed = receipt.getJSONArray("value").getJSONObject(0)
                check(confirmed.getString("id") == id)
                if (id !in rows) rows[id] = project(confirmed, makeSnapshot(active, day, true))
            }
        }
        writeFile(file, stored.put("entries", JSONArray(rows.values)))
    }

    private suspend fun refreshDay(active: Session, day: String) {
        val entries = pages(active, "entry_nutrients", "day=eq.$day", "id")
        disk.withLock {
            requireSession(active.scope)
            writeFile(accountFile(active.owner, "day-$day"), json("entries" to JSONArray(entries)))
        }
    }

    private suspend fun refreshCatalog(active: Session) = supervisorScope {
        val foods = async { pages(active, "foods", "select=id,owner,name,brand,kcal,protein_g,carbs_g,fat_g,micros,portions,density_g_ml,source,reviewed_at", "id") }
        val recipes = async { pages(active, "recipes", "", "id") }
        val nutrients = async { pages(active, "recipe_per_100g", "", "recipe_id") }
        val allFoods = foods.await()
        val perRecipe = nutrients.await().associateBy { it.getString("recipe_id") }
        val allRecipes = recipes.await().map { recipe -> perRecipe[recipe.getString("id")]?.let(recipe::copyFrom) ?: recipe }
        val update = json("foods" to JSONArray(allFoods), "recipes" to JSONArray(allRecipes))
        disk.withLock {
            requireSession(active.scope)
            writeFile(accountFile(active.owner, "catalog"), update)
        }
    }

    private suspend fun refreshSettings(active: Session) = supervisorScope {
        val labels = async { pages(active, "meal_labels", "archived_at=is.null", "sort_order,id") }
        val targets = async { pages(active, "targets", "", "id") }
        val prefs = async { pages(active, "prefs", "select=data", "owner").firstOrNull()?.optJSONObject("data") ?: JSONObject() }
        val update = json("labels" to JSONArray(labels.await()), "targets" to JSONArray(targets.await()), "prefs" to prefs.await())
        disk.withLock {
            requireSession(active.scope)
            writeFile(accountFile(active.owner, "settings"), update)
        }
    }

    private suspend fun pages(active: Session, table: String, query: String, order: String): List<JSONObject> {
        val all = mutableListOf<JSONObject>()
        while (true) {
            val pageQuery = listOf(query, "order=$order", "limit=$PAGE_SIZE", "offset=${all.size}").filter { it.isNotEmpty() }.joinToString("&")
            val page = parseArray(rest(active, "GET", table, pageQuery)).objects()
            all.addAll(page)
            if (page.size < PAGE_SIZE) return all
        }
    }

    private fun makeSnapshot(active: Session, day: String, offline: Boolean, error: String? = null,
        queue: JSONObject = queue(active.owner)): Snapshot {
        val catalog = readObject(accountFile(active.owner, "catalog"))
        val settings = readObject(accountFile(active.owner, "settings"))
        val operations = queue.getJSONArray("operations").objects().filter { it.string("owner") == active.owner }
        val foods = catalog?.optJSONArray("foods").objects().associateBy { it.getString("id") }.toMutableMap()
        for (operation in operations) {
            if (operation.getJSONObject("request").string("p_resource") == "foods") {
                foods[operation.getString("id")] = operation.getJSONObject("row")
            }
        }
        val snapshot = Snapshot(day, emptyList(), foods.values.toList(), catalog?.optJSONArray("recipes").objects(),
            settings?.optJSONArray("labels").objects(), settings?.optJSONArray("targets").objects(),
            settings?.optJSONObject("prefs") ?: JSONObject(), operations.size, offline, error ?: queue.string("error"))
        val rows = readObject(accountFile(active.owner, "day-$day"))?.optJSONArray("entries").objects()
            .associateBy { it.getString("id") }.toMutableMap()
        for (operation in operations.filter { it.string("day") == day }) {
            val id = operation.getString("id")
            if (operation.optJSONObject("row") == null) rows.remove(id)
            else rows[id] = project(operation.getJSONObject("row"), snapshot).put("pending", true)
        }
        return snapshot.copy(entries = rows.values.sortedWith(compareBy({ it.optInt("sort_order", Int.MAX_VALUE) },
            { it.optString("created_at") }, { it.getString("id") })))
    }

    private fun waterFood(active: Session, snapshot: Snapshot, queue: JSONObject): String {
        val preferred = snapshot.prefs.string("water_food_id")
        val owned = snapshot.foods.filter { it.string("owner") == active.owner }
        val existing = owned.firstOrNull { it.string("id") == preferred } ?: owned.firstOrNull { food ->
            food.string("name").equals("Agua", ignoreCase = true) && food.optJSONObject("micros")?.optDouble("agua_ml") == 100.0 &&
                macroFields.all { food.optDouble(it) == 0.0 }
        }
        if (existing != null) return existing.getString("id")
        if (readObject(accountFile(active.owner, "catalog")) == null) {
            throw StoreError("Conéctate para descargar el catálogo antes de registrar agua por primera vez.")
        }
        val id = UUID.nameUUIDFromBytes("nutri-water:${active.owner}".toByteArray()).toString()
        val food = json("id" to id, "name" to "Agua", "kcal" to 0, "protein_g" to 0, "carbs_g" to 0,
            "fat_g" to 0, "micros" to json("agua_ml" to 100), "source" to "manual")
        val request = mutation(UUID.randomUUID().toString(), "insert", "foods", food)
        append(queue, active, "", id, request, JSONObject(food.toString()).put("owner", active.owner))
        return id
    }

    private fun append(queue: JSONObject, active: Session, day: String, id: String, request: JSONObject, row: JSONObject?) {
        queue.remove("error")
        queue.getJSONArray("operations").put(json("owner" to active.owner, "day" to day, "id" to id, "request" to request, "row" to row))
    }

    private fun queue(owner: String): JSONObject = readObject(accountFile(owner, "queue")) ?: json("operations" to JSONArray())
    private fun accountFile(owner: String, name: String) = File(File(root, owner), name)

    private suspend fun rest(active: Session, method: String, table: String, query: String = "", body: JSONObject? = null): String {
        require(table.matches(Regex("(?:rpc/)?[a-z][a-z0-9_]*")))
        val original = token(active)
        val path = "rest/v1/$table"
        try {
            return request(method, path, query, body, original, schema = true)
        } catch (error: HttpError) {
            if (error.status != 401) throw error
            return request(method, path, query, body, token(active, original), schema = true)
        }
    }

    private suspend fun token(active: Session, rejected: String? = null): String = auth.withLock {
        val current = requireSession(active.scope)
        if (current.access != rejected && current.expiry > now() + 30) return@withLock current.access
        val raw = try {
            request("POST", "auth/v1/token", "grant_type=refresh_token", json("refresh_token" to current.refresh))
        } catch (error: HttpError) {
            if (error.status in setOf(400, 401, 403)) throw StoreError(SESSION_REQUIRED)
            throw error
        }
        val next = Session.from(parseObject(raw), current.scope)
        check(next.owner == current.owner)
        persistSession(next)
        next.access
    }

    private fun requireSession(scope: String? = null): Session {
        val current = session ?: throw StoreError(SESSION_REQUIRED)
        if (scope != null && scope != current.scope) throw CancellationException()
        return current
    }

    private fun request(method: String, path: String, query: String = "", body: JSONObject? = null,
        token: String? = null, schema: Boolean = false): String {
        transport?.let { return it(path, query, body) }
        val base = BuildConfig.SUPABASE_URL.trimEnd('/')
        if (!base.startsWith("https://") || BuildConfig.SUPABASE_ANON_KEY.isBlank()) {
            throw StoreError("Falta configurar la conexión de Nutri.")
        }
        // Only encode what URL does not already accept. Do not re-encode PostgREST query syntax or escaped values.
        val suffix = if (query.isEmpty()) "" else "?" + Uri.encode(query, "!$&'()*+,;=:/?@[]%")
        try {
            val connection = URL("$base/$path$suffix").openConnection() as HttpURLConnection
            try {
                connection.requestMethod = method
                connection.connectTimeout = 8_000
                connection.readTimeout = 10_000
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.setRequestProperty("apikey", BuildConfig.SUPABASE_ANON_KEY)
                if (token != null) connection.setRequestProperty("Authorization", "Bearer $token")
                connection.setRequestProperty("Accept", "application/json")
                if (schema) {
                    connection.setRequestProperty("Accept-Profile", "nutri")
                    connection.setRequestProperty("Content-Profile", "nutri")
                }
                if (body != null) {
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/json")
                    val bytes = body.toString().toByteArray(Charsets.UTF_8)
                    connection.setFixedLengthStreamingMode(bytes.size)
                    connection.outputStream.use { it.write(bytes) }
                }
                val status = connection.responseCode
                if (status in 200..299) return connection.inputStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                val code = connection.errorStream?.bufferedReader()?.use { it.readText() }
                    ?.let { runCatching { JSONObject(it).string("code") }.getOrNull() }
                throw HttpError(status, code)
            } finally {
                connection.disconnect()
            }
        } catch (error: HttpError) {
            throw error
        } catch (_: IOException) {
            throw NetworkError()
        }
    }

    private fun readSession(): Session? = try {
        val stored = readObject(sessionFile)
        stored?.let {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, sessionKey(), GCMParameterSpec(128, decode(it.getString("iv"))))
            Session.from(JSONObject(cipher.doFinal(decode(it.getString("ciphertext"))).toString(Charsets.UTF_8)))
        }
    } catch (_: Exception) {
        null
    }

    private fun persistSession(value: Session) {
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, sessionKey())
            val encrypted = cipher.doFinal(json("access_token" to value.access, "refresh_token" to value.refresh,
                "expires_at" to value.expiry, "user" to json("id" to value.owner)).toString().toByteArray(Charsets.UTF_8))
            writeFile(sessionFile, json("iv" to encode(cipher.iv), "ciphertext" to encode(encrypted)))
            session = value
        } catch (_: Exception) {
            throw StoreError("No se pudo guardar la sesión de forma segura.")
        }
    }

    private fun sessionKey(): SecretKey {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val alias = "nutri.supabase.session"
        val key = keys.getKey(alias, null) as? SecretKey
        if (key != null) return key
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    private data class Session(val owner: String, val access: String, val refresh: String, val expiry: Long, val scope: String) {
        companion object {
            fun from(data: JSONObject, scope: String = UUID.randomUUID().toString()) = Session(
                uuid(data.getJSONObject("user").getString("id")), data.getString("access_token"), data.getString("refresh_token"),
                data.optLong("expires_at", now() + data.optLong("expires_in")), scope,
            )
        }
    }
}

private const val SESSION_REQUIRED = "Vuelve a iniciar sesión para sincronizar."
private const val PAGE_SIZE = 250
private class StoreError(message: String) : IOException(message)
private class NetworkError : IOException("Sin conexión con Nutri. Tus cambios siguen en el dispositivo.")
private class HttpError(val status: Int, val code: String?) : IOException(when (status) {
    401, 403 -> SESSION_REQUIRED
    409 -> "Los datos cambiaron en otro dispositivo. Vuelve a cargar e inténtalo de nuevo."
    429 -> "Demasiadas solicitudes. Inténtalo de nuevo en un momento."
    else -> "Nutri no pudo completar la solicitud (HTTP $status)."
}) {
    val rejectsMutation: Boolean get() = status in 400..499 && code != null &&
        (code == "PT409" || code.startsWith("22") || code.startsWith("23"))
}

private suspend fun fetchError(fetch: suspend () -> Unit): IOException? = try {
    fetch()
    null
} catch (error: IOException) {
    error
}

private fun uuid(value: String): String = try {
    UUID.fromString(value).toString().also { if (!it.equals(value, ignoreCase = true)) throw IllegalArgumentException() }
} catch (_: IllegalArgumentException) {
    throw StoreError("Identificador de registro inválido.")
}
private fun nullableUuid(value: String?): String? = value?.let(::uuid)
private fun now(): Long = Instant.now().epochSecond
private fun encode(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)
private fun decode(value: String): ByteArray = Base64.decode(value, Base64.NO_WRAP)
private fun json(vararg fields: Pair<String, Any?>) = JSONObject().apply {
    fields.forEach { (key, value) -> put(key, value ?: JSONObject.NULL) }
}
private fun JSONObject.string(key: String): String? = if (isNull(key)) null else optString(key)
private fun JSONObject.copyFrom(source: JSONObject): JSONObject = JSONObject(toString()).apply {
    source.keys().forEach { put(it, source.get(it)) }
}
private fun JSONObject.pick(vararg keys: String): JSONObject = json(*keys.map { it to opt(it) }.toTypedArray())
private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else List(length()) { getJSONObject(it) }
private fun parseObject(raw: String): JSONObject = try {
    JSONObject(raw)
} catch (_: org.json.JSONException) {
    throw StoreError("Nutri recibió una respuesta inesperada.")
}
private fun parseArray(raw: String): JSONArray = try {
    JSONArray(raw)
} catch (_: org.json.JSONException) {
    throw StoreError("Nutri recibió una respuesta inesperada.")
}
private fun readObject(file: File): JSONObject? = try {
    JSONObject(AtomicFile(file).readFully().toString(Charsets.UTF_8))
} catch (_: FileNotFoundException) {
    null
}
private fun writeFile(file: File, value: JSONObject) {
    val atomic = AtomicFile(file)
    val stream = try {
        atomic.startWrite()
    } catch (_: IOException) {
        throw StoreError("No se pudo guardar en el dispositivo.")
    }
    try {
        stream.write(value.toString().toByteArray(Charsets.UTF_8))
        stream.fd.sync()
        atomic.finishWrite(stream)
    } catch (_: IOException) {
        atomic.failWrite(stream)
        throw StoreError("No se pudo guardar en el dispositivo.")
    }
}

private fun mutation(id: String, kind: String, resource: String, body: JSONObject?,
    filter: JSONObject = JSONObject(), expected: JSONObject? = null): JSONObject = json(
    "p_id" to id, "p_kind" to kind, "p_resource" to resource, "p_body" to body, "p_filter" to filter, "p_expected" to expected,
)

private val macroFields = listOf("kcal", "protein_g", "carbs_g", "fat_g")

/** Mirrors entry_nutrients for pending entries, leaving unknown values unknown. */
internal fun project(entry: JSONObject, data: Snapshot): JSONObject {
    val food = entry.string("food_id")?.let { id -> data.foods.firstOrNull { it.string("id") == id } }
    val recipe = entry.string("recipe_id")?.let { id -> data.recipes.firstOrNull { it.string("id") == id } }
    val meta = food ?: recipe
    val row = JSONObject(entry.toString())
    val fraction = BigDecimal.valueOf(entry.getDouble("grams")).movePointLeft(2)
    val micros = JSONObject()
    val complete = JSONObject()
    meta?.optJSONObject("micros")?.let { source ->
        source.keys().forEach { key ->
            val value = source.opt(key) as? Number ?: return@forEach
            micros.put(key, BigDecimal(value.toString()).multiply(fraction).setScale(3, RoundingMode.HALF_UP))
            if (food != null) complete.put(key, true)
        }
    }
    val meal = data.labels.firstOrNull { it.string("id") == row.string("meal_label_id") }?.string("name")
    row.put("meal", meal ?: JSONObject.NULL)
        .put("item", meta?.string("name") ?: row.string("item") ?: JSONObject.NULL)
        .put("brand", food?.string("brand") ?: JSONObject.NULL)
        .put("micros", micros)
        .put("micros_complete", if (food != null) complete else recipe?.optJSONObject("micros_complete") ?: JSONObject())
    for (key in macroFields) {
        val value = meta?.opt(key) as? Number
        row.put(key, value?.let { BigDecimal(it.toString()).multiply(fraction).setScale(if (key == "kcal") 1 else 2, RoundingMode.HALF_UP) }
            ?: JSONObject.NULL)
    }
    return row
}
