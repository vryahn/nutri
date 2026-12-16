package app.nutrimetry.android

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private const val BODY_BUCKET = "body-photos"
private var photoWake by mutableIntStateOf(0)
private var photoVersion by mutableIntStateOf(0)
private var photoSyncOwner by mutableStateOf<String?>(null)
private var photoErrorOwner by mutableStateOf<String?>(null)

private fun photoQueue(context: Context, owner: String) = progressFile(context, owner, "photos.json")

private fun readPhotoQueue(context: Context, owner: String) =
    photoQueue(context, owner).progressRead().optJSONArray("operations").progressObjects()

private fun writePhotoQueue(context: Context, owner: String, queue: List<JSONObject>) {
    photoQueue(context, owner).progressWrite(JSONObject().put("operations", JSONArray(queue)))
    photoVersion++
}

private fun validBodyPhoto(owner: String, path: String) =
    path.startsWith("$owner/") && path.substringAfter('/').matches(Regex("[A-Za-z0-9_.-]+")) && !path.contains("..")

private fun addPhotoOperation(context: Context, owner: String, day: String, path: String?, bytes: ByteArray?) {
    val operationId = progressId()
    val objectPath = path ?: "$owner/$operationId.jpg"
    require(validBodyPhoto(owner, objectPath) && progressDate(day) != null)
    val queue = readPhotoQueue(context, owner)
    if (queue.any { it.optString("path") == objectPath }) return
    val operation = JSONObject().put("id", operationId).put("day", day).put("path", objectPath)
    if (bytes != null) operation.put("jpeg", Base64.encodeToString(bytes, Base64.NO_WRAP))
    writePhotoQueue(context, owner, queue + operation)
    photoWake++
}

@Composable
internal fun BodyPhotosSync(model: NutriModel) {
    val context = LocalContext.current.applicationContext
    val owner = model.store.owner ?: return
    if (model.anonymous) return
    LaunchedEffect(model, owner, photoVersion) {
        model.pendingPhotos = runCatching { readPhotoQueue(context, owner).size }.getOrDefault(1)
    }
    LaunchedEffect(model, owner, photoWake, model.generation) {
        var backoff = 12_000L
        while (model.store.owner == owner) {
            var changed = false
            try {
                val operations = readPhotoQueue(context, owner)
                if (operations.isEmpty()) return@LaunchedEffect
                photoSyncOwner = owner
                for (operation in operations) {
                    if (model.store.owner != owner) return@LaunchedEffect
                    reconcileBodyPhoto(context, model, owner, operation)
                    writePhotoQueue(context, owner, readPhotoQueue(context, owner).filter {
                        it.optString("id") != operation.getString("id")
                    })
                    changed = true
                }
                photoErrorOwner = null
                return@LaunchedEffect
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                photoErrorOwner = owner
            } finally {
                if (photoSyncOwner == owner) photoSyncOwner = null
                if (changed) model.refresh()
            }
            delay(backoff)
            backoff = min(300_000L, backoff * 2)
        }
    }
}

private suspend fun reconcileBodyPhoto(context: Context, model: NutriModel, owner: String, op: JSONObject) {
    val path = op.getString("path")
    val day = op.getString("day")
    require(validBodyPhoto(owner, path) && progressDate(day) != null)
    val jpeg = op.diaryText("jpeg")?.let { Base64.decode(it, Base64.NO_WRAP) }
    fun requireAccount() = check(model.store.owner == owner)
    if (!op.optBoolean("stored")) {
        requireAccount()
        if (jpeg == null) {
            try {
                model.store.storage("DELETE", BODY_BUCKET, path)
            } catch (error: HttpError) {
                if (error.status != 404) throw error
            }
            requireAccount()
            try {
                model.store.storage("GET", BODY_BUCKET, path)
                error("El almacenamiento todavía contiene la foto.")
            } catch (error: HttpError) {
                if (error.status != 404) throw error
            }
        } else {
            try {
                model.store.storage("POST", BODY_BUCKET, path, jpeg)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                requireAccount()
                check(model.store.storage("GET", BODY_BUCKET, path).contentEquals(jpeg))
            }
        }
        requireAccount()
        op.put("stored", true)
        writePhotoQueue(context, owner, readPhotoQueue(context, owner).map {
            if (it.optString("id") == op.getString("id")) op else it
        })
    }

    repeat(3) {
        requireAccount()
        val row = model.store.get("body_metrics", "day=eq.$day", allowCached = false).firstOrNull()
        val paths = row?.optJSONArray("photo_paths").progressStrings()
        if ((path in paths) == (jpeg != null)) return
        if (jpeg != null) {
            // A previously confirmed upload may have been deleted on another client.
            val exists = try {
                check(model.store.storage("GET", BODY_BUCKET, path).contentEquals(jpeg))
                true
            } catch (error: HttpError) {
                if (error.status == 404) false else throw error
            }
            if (!exists) return
        }
        requireAccount()
        val next = if (jpeg != null) paths + path else paths - path
        val payload = photoReferenceMutation(row, day, next)
        try {
            model.store.rpc("offline_mutation", payload)
            return
        } catch (error: HttpError) {
            if (error.status !in setOf(409, 422)) throw error
        }
    }
    error("No se pudo actualizar la referencia de la foto.")
}

internal fun photoReferenceMutation(row: JSONObject?, day: String, paths: List<String>): JSONObject {
    val body = JSONObject().put("photo_paths", JSONArray(paths))
    if (row == null) {
        return checkedMutation(progressId(), "body_metrics", "insert", body.put("day", day))
    }
    val delete = paths.isEmpty() && row.optJSONObject("metrics")?.length() == 0 && row.diaryText("note") == null
    val expected = if (delete) bodyExpected(row, "metrics", "note", "photo_paths") else bodyExpected(row, "photo_paths")
    return checkedMutation(progressId(), "body_metrics", if (delete) "delete" else "update", body)
        .put("p_filter", JSONObject().put("id", "eq." + row.getString("id")))
        .put("p_expected", expected)
}

@Composable
internal fun BodyPhotoPanel(model: NutriModel, day: String, paths: List<String>, readFailed: Boolean, reload: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val owner = model.store.owner ?: return
    val activityContext = LocalContext.current
    val scope = rememberCoroutineScope()
    var photoDay by rememberSaveable { mutableStateOf(day) }
    var preparing by remember { mutableStateOf(false) }
    var picker by remember { mutableStateOf(false) }
    var selected by remember(day) { mutableStateOf<String?>(null) }
    var remove by remember(day) { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf(false) }
    val queue = remember(owner, photoVersion) { runCatching { readPhotoQueue(context, owner) } }
    val operations = queue.getOrDefault(emptyList())
    val pending = operations.filter { it.optString("day") == day }.map { it.optString("path") }.toSet()
    val confirmed = paths.filter { it !in pending && validBodyPhoto(owner, it) }
    val pick = rememberImagePicker { bytes ->
        if (model.store.owner == owner && !model.anonymous) {
            error = runCatching { addPhotoOperation(context, owner, photoDay, null, bytes) }.isFailure
        }
    }
    fun preparePhotos(uris: List<Uri>) {
        if (uris.isEmpty() || preparing || model.anonymous) return
        val selectedDay = photoDay
        preparing = true
        error = false
        scope.launch {
            try {
                for (uri in uris) {
                    if (model.store.owner != owner || model.anonymous) return@launch
                    try {
                        val bytes = withContext(Dispatchers.IO) { activityContext.photo(uri) }
                        if (model.store.owner != owner) return@launch
                        addPhotoOperation(context, owner, selectedDay, null, bytes)
                    } catch (failure: CancellationException) { throw failure }
                    catch (_: Exception) { error = true }
                }
            } finally { preparing = false }
        }
    }
    val library = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(12), ::preparePhotos)
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), ::preparePhotos)
    ProgressCard {
        ProgressCaption("Fotos de progreso")
        if (queue.isFailure) ProgressCaption("No se pudieron abrir las fotos pendientes.", MaterialTheme.colorScheme.error)
        if (error) ProgressCaption("Alguna foto no se pudo preparar.", MaterialTheme.colorScheme.error)
        if (preparing) ProgressCaption("Preparando fotos…")
        if (operations.isNotEmpty()) {
            val uploads = operations.count { it.has("jpeg") }
            if (uploads > 0) Text(progressTr("Subidas de fotos pendientes (%n)").replace("%n", "$uploads"))
            if (uploads < operations.size) Text(progressTr("Borrados de fotos pendientes (%n)").replace("%n", "${operations.size - uploads}"))
            if (photoSyncOwner == owner) Text(progressTr("Sincronizando fotos…"))
            else {
                ProgressCaption("Las fotos se sincronizarán al recuperar la conexión.")
                if (photoErrorOwner == owner) TextButton({ photoWake++ }) { Text(progressTr("Reintentar")) }
            }
        }
        if (readFailed) TextButton(reload) { Text(progressTr("No se pudieron cargar las fotos. Reintentar")) }
        for (group in confirmed.chunked(3)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                group.forEach { path ->
                    Box(Modifier.weight(1f).aspectRatio(1f).clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)) {
                        BodyPhoto(model, path, Modifier.fillMaxSize().clickable(onClickLabel = progressTr("Abrir foto")) { selected = path }, true)
                        IconButton({ remove = path }, Modifier.align(Alignment.TopEnd).padding(4.dp).size(44.dp)
                            .clip(CircleShape).background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.65f))
                            .semantics { contentDescription = progressTr("Eliminar foto") }.testTag("body.photo.delete")) {
                            Text("×", color = androidx.compose.ui.graphics.Color.White)
                        }
                    }
                }
                repeat(3 - group.size) { Spacer(Modifier.weight(1f)) }
            }
        }
        if (model.anonymous) ProgressCaption("En la demo no se pueden subir fotos de progreso.")
        else Box {
            TextButton({ photoDay = day; picker = true }, Modifier.testTag("body.photo.add"), enabled = !preparing) { Text(progressTr("Añadir fotos")) }
            DropdownMenu(picker, { picker = false }) {
                DropdownMenuItem({ Text(progressTr("Cámara")) }, { picker = false; pick(true) })
                DropdownMenuItem({ Text(progressTr("Biblioteca de fotos")) }, {
                    picker = false
                    runCatching { library.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
                        .onFailure { error = true }
                })
                DropdownMenuItem({ Text(progressTr("Archivos")) }, {
                    picker = false
                    runCatching { files.launch(arrayOf("image/*")) }.onFailure { error = true }
                })
            }
        }
    }
    remove?.let { path ->
        AlertDialog(onDismissRequest = { remove = null }, title = { Text(progressTr("¿Eliminar la foto?")) },
            text = { Text(progressTr("Se borra del almacenamiento y no se puede deshacer.")) },
            confirmButton = { TextButton({
                error = runCatching { addPhotoOperation(context, owner, day, path, null) }.isFailure
                remove = null
            }) { Text(progressTr("Eliminar foto"), color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton({ remove = null }) { Text(progressTr("Cancelar")) } })
    }
    selected?.let { path ->
        AlertDialog(onDismissRequest = { selected = null }, title = { Text(progressTr("Foto de progreso")) },
            text = { BodyPhoto(model, path, Modifier.fillMaxWidth().heightIn(min = 140.dp, max = 460.dp), false) },
            confirmButton = { TextButton({ selected = null }) { Text(progressTr("Cerrar")) } })
    }
}

@Composable
private fun BodyPhoto(model: NutriModel, path: String, modifier: Modifier, crop: Boolean) {
    val owner = model.store.owner ?: return
    var image by remember(owner, path) { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember(owner, path) { mutableStateOf(false) }
    LaunchedEffect(owner, path, model.generation) {
        failed = false
        try {
            check(validBodyPhoto(owner, path))
            val bytes = model.store.storage("GET", BODY_BUCKET, path)
            image = withContext(Dispatchers.IO) { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }
            failed = image == null
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            failed = true
        }
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        val bitmap = image
        when {
            bitmap != null -> Image(bitmap, progressTr("Foto de progreso"), Modifier.fillMaxWidth(),
                contentScale = if (crop) ContentScale.Crop else ContentScale.Fit)
            failed -> Text(progressTr("Foto no disponible"), style = MaterialTheme.typography.bodySmall)
            else -> CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
        }
    }
}
