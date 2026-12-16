package app.nutrimetry.android

import org.json.JSONObject

// Only skip a rejected operation when the next write has no dependency on it.
// UUIDs in filters, snapshots or ingredient arrays can refer to records created offline.
private val recordID = Regex("[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}")
private fun JSONObject.writes(): Set<String> = buildSet {
    val request = getJSONObject("request")
    val resource = request.optString("p_resource")
    val body = request.optJSONObject("p_body")
    val row = this@writes
    row.diaryText("id")?.let { add(it) }
    request.diaryText("p_id")?.let { add(it) }
    fun addRow(item: JSONObject) { item.diaryText("id")?.let { add(it) } }
    body?.let(::addRow)
    request.optJSONArray("p_body").nutriObjects().forEach(::addRow)
    request.optJSONObject("p_filter")?.diaryText("id")?.let { filter -> recordID.findAll(filter).forEach { add(it.value) } }
    when (resource) {
        "reorder_entries" -> body?.optJSONArray("p_changes").nutriObjects().forEach(::addRow)
        "edit_entry" -> body?.diaryText("p_id")?.let { add(it) }
        "merge_prefs" -> add("prefs")
        "body_metrics", "offline_body_capture" -> add("body:" + row.optString("day"))
        "targets", "save_target_phase_checked", "save_targets_wizard", "save_target_override_checked",
        "delete_target_override", "restore_target_override" -> add("targets")
        "meal_labels" -> add("labels")
        "save_recipe_checked" -> body?.optJSONArray("p_new_foods").nutriObjects().forEach(::addRow)
    }
}

internal fun blockedChanges(operations: List<JSONObject>): Set<JSONObject> {
    if (operations.none { it.has("failed") }) return emptySet()
    val blocked = linkedSetOf<JSONObject>()
    val dependencies = mutableSetOf<String>()
    for (operation in operations) {
        val writes = operation.writes()
        if (operation.has("failed") || writes.any(dependencies::contains) ||
            recordID.findAll(operation.getJSONObject("request").toString()).any { it.value in dependencies }) {
            blocked.add(operation)
            dependencies.addAll(writes)
        }
    }
    return blocked
}

internal fun conflictChain(operations: List<JSONObject>, id: String): List<JSONObject> {
    val start = operations.indexOfFirst { it.has("failed") && it.getJSONObject("request").optString("p_id") == id }
    if (start < 0) return emptyList()
    val tail = operations.drop(start)
    val copies = tail.mapIndexed { i, op -> if (i == 0 || !op.has("failed")) op else op.mergedWith(null).apply { remove("failed") } }
    val blocked = blockedChanges(copies)
    return tail.filterIndexed { i, _ -> copies[i] in blocked }
}

internal fun List<JSONObject>.unblocked(): List<JSONObject> {
    val blocked = blockedChanges(this)
    return if (blocked.isEmpty()) this else filterNot { it in blocked }
}

// A cold capture can merge into an older day. Apply only edits to the locally
// observed fields. Never replace unrelated server metrics, notes or photos.
internal fun reconcileMeasures(request: JSONObject, receipt: JSONObject, remaining: org.json.JSONArray) {
    if (request.optString("p_resource") != "offline_body_capture") return
    val real = receipt.optJSONArray("value").nutriObjects().singleOrNull() ?: return
    val seed = request.getJSONObject("p_body")
    val provisional = request.getString("p_id")
    var metrics = real.getJSONObject("metrics")
    var note = real.opt("note") ?: JSONObject.NULL
    val owned = seed.getJSONObject("p_metrics").keys().asSequence().toMutableSet()
    for (op in remaining.nutriObjects()) {
        val next = op.getJSONObject("request")
        if (next.optString("p_resource") != "body_metrics") continue
        val filter = next.optJSONObject("p_filter") ?: continue
        if (filter.optString("id") != "eq.$provisional") continue
        val body = next.optJSONObject("p_body") ?: JSONObject()
        val expected = next.getJSONObject("p_expected")
        val desired = body.optJSONObject("metrics") ?: JSONObject()
        val deleting = next.optString("p_kind") == "delete"
        val result = metrics.mergedWith(null)
        for (key in owned) result.remove(key)
        for (key in desired.keys()) {
            if (key !in owned && !metrics.isNull(key) && metrics.diaryNumber(key) != desired.diaryNumber(key)) {
                op.put("failed","El registro cambió en otra sesión.")
            }
            result.put(key,desired.get(key))
        }
        filter.put("id","eq." + real.getString("id"))
        op.put("id",real.getString("id"))
        if (body.has("metrics") || deleting) {
            expected.put("metrics",metrics)
            body.put("metrics",result)
            metrics = result
            owned.addAll(desired.keys().asSequence().toList())
        }
        if (body.has("note") || deleting) {
            if (expected.isNull("note") && note != JSONObject.NULL && !deleting && body.opt("note") != note)
                op.put("failed","El registro cambió en otra sesión.")
            if (deleting && !expected.isNull("note")) body.put("note",JSONObject.NULL)
            expected.put("note",note)
            note = body.opt("note") ?: note
        }
        if (deleting && (metrics.length() > 0 || note != JSONObject.NULL || (real.optJSONArray("photo_paths")?.length() ?: 0) > 0)) {
            next.put("p_kind","update").put("p_body",body)
            expected.remove("photo_paths")
        }
    }
}

internal fun localTarget(request: JSONObject, row: JSONObject): JSONObject {
    val suffix = row.diaryText("day") ?: row.getInt("dow").toString()
    val revision = "local:" + request.getString("p_id") + ":" + suffix
    val id = java.util.UUID.nameUUIDFromBytes(revision.toByteArray()).toString()
    return row.mergedWith(null).put("_revision",revision).put("id",id)
}

internal fun reconcileTargets(request: JSONObject, receipt: JSONObject, remaining: org.json.JSONArray) {
    val resource = request.optString("p_resource")
    if (resource == "delete_target_override") {
        val original = receipt.diaryText("value") ?: return
        val id = request.getJSONObject("p_body").getString("p_id")
        for (op in remaining.nutriObjects()) {
            val next = op.getJSONObject("request")
            if (next.optString("p_resource") != "restore_target_override") continue
            val body = next.getJSONObject("p_body")
            if (JSONObject(body.getString("p_snapshot")).optString("id") == id) {
                body.put("p_snapshot",original)
                break
            }
        }
        return
    }
    if (resource !in setOf("save_targets_wizard","save_target_phase_checked","save_target_override_checked","restore_target_override")) return
    val rows = receipt.optJSONObject("snapshots")?.optJSONArray("targets").nutriObjects()
    if (rows.isEmpty()) return
    val revisions = rows.associateBy { localTarget(request,it).getString("_revision") }
    val ids = rows.associateBy { localTarget(request,it).getString("id") }
    fun exact(row: JSONObject) = row.mergedWith(null).apply { remove("_revision") }
    for (op in remaining.nutriObjects()) {
        val next = op.getJSONObject("request")
        val body = next.optJSONObject("p_body") ?: continue
        when (next.optString("p_resource")) {
            "save_target_phase_checked","save_targets_wizard" -> body.getJSONArray("p_expected").let { expected ->
                for (i in 0 until expected.length()) revisions[expected.optString(i)]?.let { expected.put(i,it.getString("_revision")) }
            }
            "save_target_override_checked" -> body.optJSONObject("p_expected")?.let { old ->
                revisions[old.optString("_revision")]?.let { old.put("id",it.getString("id")).put("_revision",it.getString("_revision")) }
            }
            "delete_target_override" -> ids[body.optString("p_id")]?.let {
                body.put("p_id",it.getString("id"))
                next.put("p_expected",exact(it))
            }
            "restore_target_override" -> ids[JSONObject(body.getString("p_snapshot")).optString("id")]?.let {
                body.put("p_snapshot",exact(it).toString())
            }
            "targets" -> next.optJSONArray("p_expected")?.let { expected ->
                for (i in 0 until expected.length()) ids[expected.getJSONObject(i).optString("id")]?.let { expected.put(i,exact(it)) }
            }
        }
    }
}
