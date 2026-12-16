package app.nutrimetry.android

import org.json.JSONArray
import org.json.JSONObject

internal fun JSONObject.mergedWith(other: JSONObject?) = JSONObject(toString()).apply {
    other?.keys()?.forEach { put(it, other.get(it)) }
}

private fun JSONObject.records(key: String) = optJSONArray(key).nutriObjects()
private fun JSONObject.mutationRows() = optJSONObject("p_body")?.let(::listOf) ?: records("p_body")
private fun JSONObject.appliesTo(row: JSONObject): Boolean {
    val filter = optJSONObject("p_filter") ?: return false
    return filter.length() > 0 && filter.keys().asSequence().all { key ->
        val value = filter.optString(key)
        when {
            value.startsWith("eq.") -> row.optString(key) == value.drop(3)
            value.startsWith("in.(") -> row.optString(key) in value.drop(4).dropLast(1).split(',')
            value == "is.null" -> row.isNull(key)
            value == "not.is.null" -> !row.isNull(key)
            else -> false
        }
    }
}

private fun projectedRows(rows: List<JSONObject>, req: JSONObject, receipt: JSONObject?): List<JSONObject> {
    val kind = req.optString("p_kind")
    if (kind == "delete") return rows.filterNot(req::appliesTo)
    if (kind == "update" && receipt == null) return rows.map {
        if (req.appliesTo(it)) it.mergedWith(req.optJSONObject("p_body")) else it
    }
    val changed = receipt?.records("value") ?: req.mutationRows()
    val ids = changed.map { it.diaryText("id") }.filterNotNull().toSet()
    return rows.filterNot { it.diaryText("id") in ids } + changed
}

internal fun overlayMeasures(base: List<JSONObject>, pending: List<JSONObject>, query: String): List<JSONObject> {
    val ranges = query.split('&').filter { it.startsWith("day=") }.map { it.substringAfter('=') }
    fun included(date: String) = ranges.all {
        when (it.substringBefore('.')) {
            "eq" -> date == it.drop(3)
            "gte" -> date >= it.drop(4)
            "lte" -> date <= it.drop(4)
            "lt" -> date < it.drop(3)
            "gt" -> date > it.drop(3)
            else -> false
        }
    }
    var rows = base
    for (request in pending) {
        val body = request.optJSONObject("p_body") ?: continue
        when (request.optString("p_resource")) {
            "offline_body_capture" -> {
                val day = body.getString("p_day")
                if (!included(day)) continue
                val original = rows.find { it.diaryText("day") == day } ?: JSONObject().put("day", day).put("id", request.optString("p_id"))
                val merged = original.mergedWith(null)
                if (merged.isNull("id")) merged.put("id", request.getString("p_id"))
                merged.put("metrics", (original.optJSONObject("metrics") ?: JSONObject()).mergedWith(body.optJSONObject("p_metrics")))
                if (!body.isNull("p_note")) merged.put("note", body.get("p_note"))
                rows = rows.filterNot { it.diaryText("day") == day } + merged
            }
            "body_metrics" -> rows = projectedRows(rows, request, null).filter { included(it.optString("day")) }
        }
    }
    return rows
}

internal fun projectSettings(settings: JSONObject, req: JSONObject, receipt: JSONObject?) {
    val body = req.optJSONObject("p_body") ?: JSONObject()
    val targets = settings.records("targets")
    val confirmed = receipt?.optJSONObject("snapshots")?.records("targets")
    when (req.optString("p_resource")) {
        "merge_prefs" -> settings.put("prefs", receipt?.optJSONObject("value")
            ?: (settings.optJSONObject("prefs") ?: JSONObject()).mergedWith(body.optJSONObject("patch")))
        "meal_labels" -> settings.put("labels", JSONArray(projectedRows(settings.records("labels"), req, receipt)
            .sortedBy { it.optInt("sort_order") }))
        "targets" -> settings.put("targets", JSONArray(projectedRows(targets, req, receipt)))
        "save_target_phase_checked", "save_targets_wizard" -> {
            val old = body.diaryText("p_old_valid_from") ?: body.diaryText("p_valid_from")
            val days = body.records("p_exceptions").map { it.getString("day") }
            val additions = confirmed ?: (body.records("p_rows") + body.records("p_phase") + body.records("p_exceptions")).map { localTarget(req,it) }
            settings.put("targets", JSONArray(targets.filterNot {
                (!it.isNull("dow") && it.diaryText("valid_from") == old) || it.diaryText("day") in days
            } + additions))
        }
        "save_target_override_checked", "delete_target_override", "restore_target_override" -> {
            val before = body.optJSONObject("p_expected")?.diaryText("id") ?: body.diaryText("p_id")
            val additions = confirmed ?: listOfNotNull(body.optJSONObject("p_row") ?: body.diaryText("p_snapshot")?.let(::JSONObject)).map { localTarget(req,it) }
            settings.put("targets", JSONArray(targets.filterNot { before != null && it.diaryText("id") == before } + additions))
        }
    }
}

internal fun projectCatalog(data: JSONObject, req: JSONObject, owner: String, receipt: JSONObject?) {
    val resource = req.optString("p_resource")
    val body = req.optJSONObject("p_body") ?: JSONObject()
    when (resource) {
        "foods", "recipes" -> {
            val inserts = if (receipt == null && req.optString("p_kind") == "insert")
                req.mutationRows().mapNotNull { it.diaryText("id") }.toSet() else emptySet()
            data.put(resource, JSONArray(projectedRows(data.records(resource), req, receipt).map {
                if (it.diaryText("id") in inserts) it.mergedWith(null).put("owner", owner) else it
            }))
        }
        "save_recipe_checked", "restore_recipe", "delete_recipe_with_snapshot" -> {
            val saved = receipt?.optJSONObject("snapshots")?.optJSONObject("recipe")
                ?: body.diaryText("p_snapshot")?.let(::JSONObject)
            val id = saved?.optJSONObject("recipe")?.diaryText("id") ?: body.diaryText("p_recipe_id")
                ?: body.diaryText("p_creation_id") ?: return
            val rest = data.records("recipes").filterNot { it.diaryText("id") == id }
            if (resource == "delete_recipe_with_snapshot") {
                data.put("recipes", JSONArray(rest))
                return
            }
            val recipe = saved?.optJSONObject("recipe") ?: JSONObject().put("id", id).put("owner", owner)
                .put("name", body.opt("p_name")).put("source", body.opt("p_source"))
                .put("portions", body.opt("p_portions")).put("cooked_weight_g", body.opt("p_cooked_weight_g"))
            val foods = (data.records("foods") + body.records("p_new_foods").map { it.mergedWith(null).put("owner", owner) }).associateBy { it.optString("id") }
            if (body.has("p_new_foods")) data.put("foods", JSONArray(foods.values))
            val items = saved?.records("items") ?: body.records("p_items")
            val nutrients = localRecipe(items, foods, recipe.diaryNumber("cooked_weight_g"))
            data.put("recipes", JSONArray(rest + recipe.mergedWith(nutrients).put("recipe_id", id)))
        }
    }
}

internal fun localRecipe(items: List<JSONObject>, foods: Map<String, JSONObject>, cooked: Double?): JSONObject? {
    if (items.isEmpty()) return null
    val parts = items.map {
        val food = foods[it.optString("food_id")] ?: return null
        val grams = it.diaryNumber("grams")?.takeIf { n -> n > 0 } ?: return null
        RecipeIngredient(food, canonical = grams)
    }
    return recipePreview(parts, cooked)
}
