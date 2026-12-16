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

    val anonymous get() = session?.anonymous == true
    val email get() = session?.email.orEmpty()

    suspend fun demo(lang: String) = withContext(Dispatchers.IO) {
        val active = Session.from(parseObject(request("POST", "auth/v1/signup", body = JSONObject())))
        if (!active.anonymous) throw StoreError("No se pudo iniciar la demo.")
        try {
            request("POST", "rest/v1/rpc/seed_demo", body = json("lang" to lang, "demo_day" to LocalDate.now().toString()),
                token = active.access, schema = true)
            auth.withLock { persistSession(active) }
        } catch (e: Exception) {
            runCatching { request("POST", "auth/v1/logout", "scope=local", token = active.access) }
            throw e
        }
    }

    suspend fun changePassword(password: String) = withContext(Dispatchers.IO) {
        val active = requireSession()
        if (active.anonymous || password.length < 6) throw StoreError("Contraseña inválida.")
        request("PUT", "auth/v1/user", body = json("password" to password), token = token(active))
        Unit
    }

    suspend fun ai(body: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val active = requireSession()
        if (active.anonymous) throw StoreError("La IA requiere una cuenta permanente.")
        val answer = request("POST", "api/ai", body = body, token = token(active))
        requireSession(active.scope)
        parseObject(answer)
    }

    suspend fun storage(method: String, bucket: String, path: String, bytes: ByteArray? = null): ByteArray =
        withContext(Dispatchers.IO) {
            accessStorage(requireSession(), method, bucket, path, bytes)
        }

    private suspend fun accessStorage(active: Session, method: String, bucket: String, path: String, bytes: ByteArray?): ByteArray {
        require(bucket == "body-photos" && path.startsWith(active.owner + "/") &&
            path.split('/').all { it.matches(Regex("[A-Za-z0-9._-]+")) && it != ".." && it != "." })
        require(method in setOf("GET", "POST", "DELETE"))
        val endpoint = when (method) {
            "DELETE" -> "object/$bucket"
            "GET" -> "object/authenticated/$bucket/$path"
            else -> "object/$bucket/$path"
        }
        val payload = if (method == "DELETE") json("prefixes" to JSONArray().put(path)) else null
        val result = exchange(method, "storage/v1/$endpoint", "", payload, token(active), false, bytes)
        requireSession(active.scope)
        return result
    }

    private fun cacheKey(value: String) = "query-" + UUID.nameUUIDFromBytes(value.toByteArray())
    suspend fun get(table: String, query: String, allowCached: Boolean = true): List<JSONObject> = withContext(Dispatchers.IO) {
        val active = requireSession()
        val file = accountFile(active.owner, cacheKey("$table?$query"))
        val rows = try {
            val result = if (query.split('&').any { it.startsWith("limit=") || it.startsWith("offset=") }) {
                parseArray(rest(active, "GET", table, query)).nutriObjects()
            } else pages(active, table, query, if ("order=" in query) "" else when (table) {
                "daily_totals" -> "day"
                "recipe_items" -> "recipe_id,food_id"
                "prefs" -> "owner"
                "recipe_per_100g" -> "recipe_id"
                else -> "id"
            })
            disk.withLock {
                requireSession(active.scope)
                if (allowCached) writeFile(file, json("rows" to JSONArray(result)))
            }
            result
        } catch (e: NetworkError) {
            if (!allowCached) throw e
            disk.withLock {
                requireSession(active.scope)
                readObject(file)?.optJSONArray("rows")?.nutriObjects() ?: run {
                    if (table != "body_metrics" || !query.startsWith("day=eq.") || '&' in query) throw e
                    val requests = queue(active.owner).getJSONArray("operations").nutriObjects().unblocked().map { it.getJSONObject("request") }
                    val captures = requests.filter { it.optString("p_resource") == "offline_body_capture" }
                    if (overlayMeasures(emptyList(), captures, query).isEmpty()) throw e
                    listOf(JSONObject().put("day",query.removePrefix("day=eq.")).put("_uncached_capture",true))
                }
            }
        }
        requireSession(active.scope)
        if (allowCached && table == "body_metrics") disk.withLock {
            val pending = queue(active.owner).getJSONArray("operations").nutriObjects().unblocked().map { it.getJSONObject("request") }
            overlayMeasures(rows, pending, query)
        } else if (allowCached && table in setOf("daily_totals","entry_nutrients")) disk.withLock {
            val queue = queue(requireSession(active.scope).owner)
            val days = queue.getJSONArray("operations").nutriObjects().unblocked().filter {
                it.getJSONObject("request").string("p_resource") in setOf("entries","edit_entry","reorder_entries")
            }.mapNotNull { it.string("day") }.filter { date -> date.isNotBlank() && query.split('&').all { part ->
                when {
                    part.startsWith("day=gte.") -> date >= part.substringAfter('.')
                    part.startsWith("day=lte.") -> date <= part.substringAfter('.')
                    part.startsWith("day=eq.") -> date == part.substringAfter('.')
                    part.startsWith("day=lt.") -> date < part.substringAfter('.')
                    part.startsWith("day=gt.") -> date > part.substringAfter('.')
                    else -> true
                }
            } }.distinct()
            if (days.isEmpty()) return@withLock rows
            val result = rows.filterNot { it.string("day") in days }.toMutableList()
            for (day in days) {
                val periodRows = if (table == "entry_nutrients") rows.filter { it.string("day") == day } else null
                val projected = makeSnapshot(active,day,true,queue = queue, baseRows = periodRows)
                if (periodRows != null) result.addAll(projected.entries)
                else if (readObject(accountFile(active.owner,"day-$day")) != null) {
                    journalTotal(day, projected.entries)?.let { result.add(it) }
                } else result.addAll(rows.filter { it.string("day") == day })
            }
            if ("order=day.desc" in query) result.sortedByDescending { it.optString("day") }
            else result.sortedBy { it.optString("day") }
        } else rows
    }

    suspend fun rpc(name: String, body: JSONObject): String = withContext(Dispatchers.IO) {
        val active = requireSession()
        val recipe = body.string("p_recipe_id")?.takeIf { name == "recipe_edit_snapshot" }
        val snapshot = if (name == "recipe_edit_snapshot" || name == "target_edit_rows" || name == "targets_wizard_snapshot")
            accountFile(active.owner, cacheKey(name + body.toString())) else null
        val raw = try {
            val response = rest(active, "POST", "rpc/$name", body = body)
            requireSession(active.scope)
            if (snapshot != null) disk.withLock {
                requireSession(active.scope)
                writeFile(snapshot, json("raw" to response))
            }
            response
        } catch (e: NetworkError) {
            if (snapshot == null) throw e
            disk.withLock {
                requireSession(active.scope)
                readObject(snapshot)?.string("raw")
            } ?: if (recipe != null) "null" else throw e
        }
        if (recipe == null) return@withContext raw
        disk.withLock {
            requireSession(active.scope)
            val base = raw.takeUnless { it.isBlank() || it == "null" }?.let(::parseObject)
            val catalog = readObject(accountFile(active.owner, "catalog")) ?: JSONObject()
            val pending = queue(active.owner).getJSONArray("operations").nutriObjects().unblocked()
                .filter { it.optBoolean("record") }.map { it.getJSONObject("request") }
            for (request in pending) projectCatalog(catalog, request, active.owner, null)
            projectRecipeSnapshot(base, pending, recipe, active.owner, catalog.optJSONArray("foods").nutriObjects())
                ?.toString() ?: "null"
        }
    }

    suspend fun journalHistory(start: String, end: String): List<JSONObject> =
        get("entry_nutrients", "day=gte.$start&day=lte.$end&order=day.desc,id")

    suspend fun writeEntries(rows: List<JSONObject>, operationId: String = UUID.randomUUID().toString()) = withContext(Dispatchers.IO) {
        val active = requireSession()
        if (rows.isNotEmpty()) {
            val batch = rows.map { JSONObject(it.toString()).put("owner", active.owner) }
            val payload = checkedMutation(operationId, "entries", "insert", JSONObject()).put("p_body", JSONArray(batch))
            val result = parseObject(rest(active, "POST", "rpc/offline_mutation", body = payload))
            if (result.optJSONArray("value")?.length() != batch.size) throw StoreError("El servidor no confirmó el lote.")
            requireSession(active.scope)
        }
        Unit
    }

    suspend fun queueMutations(requests: List<JSONObject>) = withContext(Dispatchers.IO) {
        val active = requireSession()
        disk.withLock {
            val queue = queue(requireSession(active.scope).owner)
            for (request in requests) {
                val id = uuid(request.getString("p_id"))
                require(request.getString("p_resource") == "meal_labels")
                append(queue, active, "", id, request, null)
                val ops = queue.getJSONArray("operations")
                ops.getJSONObject(ops.length() - 1).put("record", true)
            }
            writeFile(accountFile(active.owner, "queue"), queue)
        }
    }

    suspend fun savePrefs(patch: JSONObject, reviewed: JSONObject? = null) {
        val request = checkedMutation(UUID.randomUUID().toString(),"merge_prefs","rpc",json("patch" to patch))
        if (reviewed != null) request.put("p_expected",reviewed.pick(*patch.keys().asSequence().toList().toTypedArray()))
        queueMutation(request)
    }

    suspend fun saveProfile(profile: JSONObject, jpeg: ByteArray?, oldPath: String?, reviewed: JSONObject) {
        val active = requireSession()
        val id = UUID.randomUUID().toString()
        if (jpeg != null) profile.put("avatar_path", "${active.owner}/avatar/$id.jpg")
        val request = checkedMutation(id, "merge_prefs", "rpc", json("patch" to json("profile" to profile)))
        request.put("p_expected",reviewed.pick("profile"))
        enqueue(active, request, jpeg, oldPath?.takeIf { it.startsWith("${active.owner}/avatar/") && it != profile.string("avatar_path") })
    }

    suspend fun queueMutation(request: JSONObject) = enqueue(requireSession(), request, null, null)

    internal suspend fun submitMutation(request: JSONObject, awaitReceipt: Boolean): JSONObject? = withContext(Dispatchers.IO) {
        val active = requireSession()
        val canDrain = awaitReceipt && refreshData.tryLock()
        try {
            enqueue(active, request, null, null)
            if (!canDrain) return@withContext null
            val id = request.getString("p_id")
            val first = disk.withLock {
                requireSession(active.scope)
                queue(active.owner).getJSONArray("operations").optJSONObject(0)?.getJSONObject("request")?.string("p_id")
            }
            if (first != id) return@withContext null
            try {
                drain(active, id)
            } catch (error: IOException) {
                if ((error is HttpError && error.rejectsMutation) || error.message == SESSION_REQUIRED) throw error
                // The durable request retains its ID for the next receipt attempt.
                null
            }
        } finally {
            if (canDrain) refreshData.unlock()
        }
    }

    private suspend fun enqueue(active: Session, request: JSONObject, avatar: ByteArray?, previous: String?) =
        withContext(Dispatchers.IO) {
            val id = uuid(request.getString("p_id"))
            val body = request.optJSONObject("p_body")
            val date = body?.string("p_day") ?: body?.string("day")
                ?: request.optJSONObject("p_filter")?.string("day")?.removePrefix("eq.") ?: ""
            if (date.isNotBlank()) LocalDate.parse(date)
            disk.withLock {
                requireSession(active.scope)
                val queue = queue(active.owner)
                val ops = queue.getJSONArray("operations")
                val existing = ops.nutriObjects().firstOrNull { it.optJSONObject("request")?.string("p_id") == id }
                if (existing != null) {
                    if (existing.getJSONObject("request").toString() != request.toString()) throw StoreError("El cambio ya está en la cola.")
                    return@withLock
                }
                if (request.string("p_resource") == "merge_prefs" && !request.has("p_expected")) {
                    val settings = readObject(accountFile(active.owner, "settings")) ?: JSONObject()
                    ops.nutriObjects().unblocked().map { it.getJSONObject("request") }
                        .filter { it.string("p_resource") == "merge_prefs" }.forEach { projectSettings(settings, it, null) }
                    val prefs = settings.optJSONObject("prefs") ?: JSONObject()
                    val keys = requireNotNull(body).getJSONObject("patch").keys().asSequence().toList()
                    request.put("p_expected", prefs.pick(*keys.toTypedArray()))
                }
                val record = request.optJSONObject("p_filter")?.string("id")?.removePrefix("eq.")
                    ?: body?.string("id") ?: body?.string("p_recipe_id") ?: body?.string("p_creation_id")
                    ?: body?.string("p_snapshot")?.let { snapshot ->
                        runCatching { JSONObject(snapshot).optJSONObject("recipe")?.string("id") }.getOrNull()
                    }
                append(queue, active, date, record ?: id, request, null)
                val operation = ops.getJSONObject(ops.length() - 1)
                operation.put("record", true)
                if (avatar != null) operation.put("avatar", encode(avatar))
                if (previous != null) operation.put("previous", previous)
                writeFile(accountFile(active.owner, "queue"), queue)
            }
        }

    suspend fun problems(): List<JSONObject> = withContext(Dispatchers.IO) {
        disk.withLock {
            val ops = queue(requireSession().owner).optJSONArray("operations").nutriObjects()
            ops.filter { it.has("failed") }.map { op ->
                val chain = conflictChain(ops, op.getJSONObject("request").getString("p_id"))
                op.mergedWith(null).put("affectedIds", JSONArray(chain.map { it.getJSONObject("request").getString("p_id") }))
                    .put("affectedLabels", JSONArray(chain.map { it.getJSONObject("request").getString("p_resource") + " " + it.optString("day") }))
            }
        }
    }

    suspend fun resolveProblem(id: String, discard: Boolean, reviewed: List<String> = listOf(id)) = withContext(Dispatchers.IO) {
        val active = requireSession()
        disk.withLock {
            val queue = queue(requireSession(active.scope).owner)
            val ops = queue.getJSONArray("operations").nutriObjects()
            val chain = conflictChain(ops,id)
            if (chain.isEmpty()) throw StoreError("El cambio ya no está pendiente.")
            if (discard) {
                if (chain.map { it.getJSONObject("request").getString("p_id") } != reviewed)
                    throw StoreError("La cola cambió. Vuelve a abrir Sincronización para revisar los cambios.")
                queue.put("operations", JSONArray(ops.filterNot { it in chain }))
            } else chain.first().remove("failed")
            if (queue.getJSONArray("operations").nutriObjects().none { it.has("failed") }) queue.remove("error")
            writeFile(accountFile(active.owner, "queue"), queue)
        }
    }

    suspend fun write(table: String, method: String, query: String, body: JSONObject): Unit = withContext(Dispatchers.IO) {
        require(method in setOf("POST", "PUT", "PATCH", "DELETE"))
        val active = requireSession()
        rest(active, method, table, query, if (method == "DELETE") null else body)
        requireSession(active.scope)
    }

    private suspend fun drain(active: Session, awaitedId: String? = null): JSONObject? {
        while (true) {
            val operation = disk.withLock {
                requireSession(active.scope)
                val ops = queue(active.owner).getJSONArray("operations").nutriObjects()
                val blocked = blockedChanges(ops)
                ops.firstOrNull { it !in blocked }
            } ?: return null
            check(operation.getString("owner") == active.owner)
            val payload = operation.getJSONObject("request")
            val operationId = payload.getString("p_id")
            val body = payload.optJSONObject("p_body")
            var rejected: HttpError? = null
            val receipt = try {
                operation.string("avatar")?.let { encoded ->
                    val path = requireNotNull(body).getJSONObject("patch").getJSONObject("profile").getString("avatar_path")
                    val bytes = decode(encoded)
                    try { accessStorage(active, "POST", "body-photos", path, bytes) }
                    catch (e: HttpError) {
                        if (e.status !in listOf(400, 409) || !accessStorage(active, "GET", "body-photos", path, null).contentEquals(bytes)) throw e
                    }
                }
                val capture = payload.string("p_resource") == "offline_body_capture"
                val result = if (capture) rest(active, "POST", "rpc/offline_body_capture",
                    body = JSONObject(requireNotNull(body).toString()).put("p_id", payload.getString("p_id")))
                else rest(active, "POST", "rpc/offline_mutation", body = payload)
                parseObject(result).also {
                    if (!it.has("value")) throw StoreError("El servidor no confirmó el cambio.")
                    operation.string("previous")?.let { path ->
                        try { accessStorage(active, "DELETE", "body-photos", path, null) }
                        catch (e: HttpError) { if (e.status != 404) throw e }
                    }
                }
            } catch (error: HttpError) {
                if (!error.rejectsMutation) throw error
                rejected = error
                null
            }
            disk.withLock {
                requireSession(active.scope)
                val queue = queue(active.owner)
                val operations = queue.getJSONArray("operations")
                val index = operations.nutriObjects().indexOfFirst { it.getJSONObject("request").getString("p_id") == operationId }
                check(index >= 0)
                if (receipt != null) {
                    applyReceipt(active, operation, receipt)
                    operations.remove(index)
                    applyRecipeReceipt(active, payload, receipt, operations)
                    reconcileMeasures(payload, receipt, operations)
                    reconcileTargets(payload, receipt, operations)
                } else {
                    val reason = if (rejected?.code == "PT409") "El registro cambió en otra sesión."
                        else "El servidor rechazó un cambio pendiente."
                    operations.getJSONObject(index).put("failed", reason)
                    queue.put("error", "$reason Revisa los cambios guardados en el dispositivo.")
                }
                writeFile(accountFile(active.owner, "queue"), queue)
            }
            if (operationId == awaitedId) {
                rejected?.let { throw it }
                return receipt
            }
        }
    }

    private fun applyRecipeReceipt(active: Session, request: JSONObject, receipt: JSONObject, remaining: JSONArray) {
        val resource = request.string("p_resource")
        if (resource !in setOf("save_recipe_checked", "restore_recipe", "delete_recipe_with_snapshot")) return
        val snapshot = receipt.optJSONObject("snapshots")?.optJSONObject("recipe")
        val deleted = receipt.optJSONObject("value")?.takeIf { resource == "delete_recipe_with_snapshot" }
        val id = (snapshot ?: deleted)?.optJSONObject("recipe")?.string("id") ?: return
        val key = cacheKey("recipe_edit_snapshot" + json("p_recipe_id" to id).toString())
        writeFile(accountFile(active.owner, key), json("raw" to (snapshot?.toString() ?: "null")))
        val localRevision = localRecipeRevision(request)
        val revision = snapshot?.string("revision")
        var undo = deleted?.string("undo")
        for (item in remaining.nutriObjects()) {
            val queued = item.getJSONObject("request")
            val kind = queued.string("p_resource")
            val body = queued.optJSONObject("p_body") ?: continue
            if (revision != null && body.string("p_recipe_id") == id) {
                if (kind == "save_recipe_checked" && body.string("p_expected") == localRevision) body.put("p_expected", revision)
                val expected = queued.optJSONObject("p_expected")
                if (kind == "delete_recipe_with_snapshot" && expected?.string("revision") == localRevision) expected.put("revision", revision)
            }
            if (undo != null && kind == "delete_recipe_with_snapshot" && body.string("p_recipe_id") == id) undo = null
            if (undo != null && kind == "restore_recipe") {
                val original = body.string("p_snapshot")?.let { runCatching { JSONObject(it) }.getOrNull() }
                if (original?.optJSONObject("recipe")?.string("id") == id) {
                    body.put("p_snapshot", undo)
                    undo = null
                }
            }
        }
    }

    private fun recordReceipt(active: Session, operation: JSONObject, request: JSONObject, receipt: JSONObject) {
        val resource = request.getString("p_resource")
        val day = operation.getString("day")
        when (resource) {
            "merge_prefs", "meal_labels", "targets", "save_target_phase_checked", "save_target_override_checked",
            "save_targets_wizard", "delete_target_override", "restore_target_override" -> {
                val file = accountFile(active.owner, "settings")
                val settings = readObject(file) ?: JSONObject()
                projectSettings(settings, request, receipt)
                writeFile(file, settings)
            }
            "foods", "recipes", "save_recipe_checked", "restore_recipe", "delete_recipe_with_snapshot" -> {
                val file = accountFile(active.owner, "catalog")
                val catalog = readObject(file) ?: JSONObject()
                projectCatalog(catalog, request, active.owner, receipt)
                writeFile(file, catalog)
            }
            "body_metrics", "offline_body_capture" -> {
                val rows = receipt.optJSONArray("value").nutriObjects()
                val date = rows.firstOrNull()?.diaryText("day") ?: day
                if (date.isNotBlank()) {
                    val file = accountFile(active.owner, cacheKey("body_metrics?day=eq.$date"))
                    val remaining = if (request.optString("p_kind") == "delete") emptyList() else rows
                    writeFile(file, json("rows" to JSONArray(remaining)))
                }
            }
            "reorder_entries", "entries" -> {
                val file = accountFile(active.owner, "day-$day")
                val source = readObject(file) ?: return
                val updated = applyJournalChanges(source.optJSONArray("entries").nutriObjects(), request, false)
                writeFile(file, source.put("entries", JSONArray(updated)))
            }
        }
    }

    private fun applyReceipt(active: Session, operation: JSONObject, receipt: JSONObject) {
        val payload = operation.getJSONObject("request")
        if (operation.optBoolean("record")) return recordReceipt(active, operation, payload, receipt)
        val id = operation.getString("id")
        if (payload.string("p_resource") == "foods") {
            val food = receipt.getJSONArray("value").getJSONObject(0)
            val file = accountFile(active.owner, "catalog")
            val catalog = readObject(file) ?: JSONObject()
            val foods = catalog.optJSONArray("foods").nutriObjects().associateBy { it.getString("id") }.toMutableMap()
            foods[id] = food
            writeFile(file, catalog.put("foods", JSONArray(foods.values)))
            return
        }
        val day = operation.getString("day")
        val file = accountFile(active.owner, "day-$day")
        val stored = readObject(file) ?: JSONObject()
        val rows = stored.optJSONArray("entries").nutriObjects().associateBy { it.getString("id") }.toMutableMap()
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
        val foods = async { pages(active, "foods", "select=id,owner,name,brand,kcal,protein_g,carbs_g,fat_g,micros,portions,density_g_ml,source,reviewed_at,created_at", "id") }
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
        val labels = async { pages(active, "meal_labels", "", "sort_order,id") }
        val targets = async { parseArray(rest(active, "POST", "rpc/target_edit_rows", body = JSONObject())).nutriObjects() }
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
            val pageQuery = listOf(query, if (order.isBlank()) "" else "order=$order", "limit=$PAGE_SIZE", "offset=${all.size}").filter { it.isNotEmpty() }.joinToString("&")
            val page = parseArray(rest(active, "GET", table, pageQuery)).nutriObjects()
            all.addAll(page)
            if (page.size < PAGE_SIZE) return all
        }
    }

    private fun makeSnapshot(active: Session, day: String, offline: Boolean, error: String? = null,
        queue: JSONObject = queue(active.owner), baseRows: List<JSONObject>? = null): Snapshot {
        val catalog = readObject(accountFile(active.owner, "catalog")) ?: JSONObject()
        val settings = readObject(accountFile(active.owner, "settings")) ?: JSONObject()
        val all = queue.getJSONArray("operations").nutriObjects().filter { it.string("owner") == active.owner }
        val operations = all.unblocked()
        for (operation in operations.filter { it.optBoolean("record") }) {
            val request = operation.getJSONObject("request")
            projectCatalog(catalog, request, active.owner, null)
            projectSettings(settings, request, null)
        }
        val foods = catalog.optJSONArray("foods").nutriObjects().associateBy { it.getString("id") }.toMutableMap()
        for (operation in operations) {
            if (!operation.optBoolean("record") && operation.getJSONObject("request").string("p_resource") == "foods") {
                foods[operation.getString("id")] = operation.getJSONObject("row")
            }
        }
        val snapshot = Snapshot(day, emptyList(), foods.values.toList(), catalog?.optJSONArray("recipes").nutriObjects(),
            settings?.optJSONArray("labels").nutriObjects().filter { it.isNull("archived_at") }, settings?.optJSONArray("targets").nutriObjects(),
            settings?.optJSONObject("prefs") ?: JSONObject(), all.size, offline, error ?: queue.string("error"))
        val rows = (baseRows ?: readObject(accountFile(active.owner, "day-$day"))?.optJSONArray("entries").nutriObjects())
            .associateBy { it.getString("id") }.toMutableMap()
        for (operation in operations.filter { it.string("day") == day }) {
            val id = operation.getString("id")
            if (operation.optBoolean("record")) {
                val request = operation.getJSONObject("request")
                if (request.string("p_resource") in setOf("entries", "reorder_entries")) {
                    val next = applyJournalChanges(rows.values.toList(), request, true)
                    rows.clear()
                    next.associateByTo(rows) { it.getString("id") }
                }
            } else if (operation.optJSONObject("row") == null) rows.remove(id)
            else rows[id] = project(operation.getJSONObject("row"), snapshot).put("pending", true)
        }
        return snapshot.copy(entries = rows.values.sortedWith(compareBy({ it.optInt("sort_order", Int.MAX_VALUE) },
            { it.optString("created_at") }, { it.getString("id") })))
    }

    private fun waterFood(active: Session, snapshot: Snapshot, queue: JSONObject): String {
        val preferred = snapshot.prefs.string("water_food_id")
        val owned = snapshot.foods.filter { it.string("owner") == active.owner && isDiaryWaterSentinel(it) }
        fun rememberFood(id: String): String {
            if (preferred != id) {
                val op = UUID.randomUUID().toString()
                val req = mutation(op, "rpc", "merge_prefs", json("patch" to json("water_food_id" to id)))
                    .put("p_expected", json("water_food_id" to preferred))
                append(queue, active, "", op, req, null)
                val ops = queue.getJSONArray("operations")
                ops.getJSONObject(ops.length() - 1).put("record", true)
            }
            return id
        }
        val existing = owned.firstOrNull { it.string("id") == preferred } ?: owned.firstOrNull()
        if (existing != null) return rememberFood(existing.getString("id"))
        if (readObject(accountFile(active.owner, "catalog")) == null) {
            throw StoreError("Conéctate para descargar el catálogo antes de registrar agua por primera vez.")
        }
        val id = UUID.randomUUID().toString()
        val food = json("id" to id, "name" to "Agua", "kcal" to 0, "protein_g" to 0, "carbs_g" to 0,
            "fat_g" to 0, "micros" to json("agua_ml" to 100), "source" to "manual")
        val request = mutation(UUID.randomUUID().toString(), "insert", "foods", food)
        append(queue, active, "", id, request, JSONObject(food.toString()).put("owner", active.owner))
        return rememberFood(id)
    }

    private fun append(queue: JSONObject, active: Session, day: String, id: String, request: JSONObject, row: JSONObject?) {
        if (queue.getJSONArray("operations").nutriObjects().none { it.has("failed") }) queue.remove("error")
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

    private fun request(method: String, path: String, query: String = "", body: Any? = null,
        token: String? = null, schema: Boolean = false): String {
        transport?.let { return it(path, query, body as? JSONObject) }
        return exchange(method, path, query, body, token, schema, null).toString(Charsets.UTF_8)
    }

    private fun exchange(method: String, path: String, query: String, body: Any?, token: String?,
                         schema: Boolean, binary: ByteArray?): ByteArray {
        val proxy = path == "api/ai"
        val base = if (proxy) "https://nutri.vryahn.com" else BuildConfig.SUPABASE_URL.trimEnd('/')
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
                connection.readTimeout = if (proxy) 65_000 else 20_000
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                if (!proxy) connection.setRequestProperty("apikey", BuildConfig.SUPABASE_ANON_KEY)
                if (token != null) connection.setRequestProperty("Authorization", "Bearer $token")
                connection.setRequestProperty("Accept", "application/json")
                if (schema) {
                    connection.setRequestProperty("Accept-Profile", "nutri")
                    connection.setRequestProperty("Content-Profile", "nutri")
                }
                if (body != null || binary != null) {
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", if (binary == null) "application/json" else "image/jpeg")
                    val bytes = binary ?: body.toString().toByteArray(Charsets.UTF_8)
                    connection.setFixedLengthStreamingMode(bytes.size)
                    connection.outputStream.use { it.write(bytes) }
                }
                val status = connection.responseCode
                if (status in 200..299) return connection.inputStream.use { it.readBytes() }
                val detail = connection.errorStream?.bufferedReader()?.use { it.readText() }
                    ?.let { runCatching { JSONObject(it) }.getOrNull() }
                val missing = path.startsWith("storage/") && detail?.optInt("statusCode") == 404
                throw HttpError(if (missing) 404 else status, detail?.string("code") ?: detail?.string("error_code"))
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
                "expires_at" to value.expiry, "user" to json("id" to value.owner, "email" to value.email, "is_anonymous" to value.anonymous)).toString().toByteArray(Charsets.UTF_8))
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

    private data class Session(val owner: String, val access: String, val refresh: String, val expiry: Long, val scope: String, val email: String, val anonymous: Boolean) {
        companion object {
            fun from(data: JSONObject, scope: String = UUID.randomUUID().toString()) = Session(
                uuid(data.getJSONObject("user").getString("id")), data.getString("access_token"), data.getString("refresh_token"),
                data.optLong("expires_at", now() + data.optLong("expires_in")), scope, data.getJSONObject("user").optString("email"), data.getJSONObject("user").optBoolean("is_anonymous"),
            )
        }
    }
}

private const val SESSION_REQUIRED = "Vuelve a iniciar sesión para sincronizar."
private const val PAGE_SIZE = 250
private class StoreError(message: String) : IOException(message)
private class NetworkError : IOException("Sin conexión con Nutri. Tus cambios siguen en el dispositivo.")
class HttpError(val status: Int, val code: String?) : IOException(when (status) {
    401, 403 -> SESSION_REQUIRED
    409 -> "Los datos cambiaron en otro dispositivo. Vuelve a cargar e inténtalo de nuevo."
    429 -> "Demasiadas solicitudes. Inténtalo de nuevo en un momento."
    else -> "Nutri no pudo completar la solicitud (HTTP $status)."
}) {
    val rejectsMutation: Boolean get() = status in 400..499 && code != null &&
        (code == "PT409" || code == "PT422" || code.startsWith("22") || code.startsWith("23"))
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
internal fun JSONArray?.nutriObjects(): List<JSONObject> = if (this == null) emptyList() else List(length()) { getJSONObject(it) }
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
