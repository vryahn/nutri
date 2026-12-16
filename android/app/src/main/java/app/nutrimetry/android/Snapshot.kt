package app.nutrimetry.android

import org.json.JSONObject

data class Snapshot(
    val day: String,
    val entries: List<JSONObject>,
    val foods: List<JSONObject>,
    val recipes: List<JSONObject>,
    val labels: List<JSONObject>,
    val targets: List<JSONObject>,
    val prefs: JSONObject,
    val pending: Int = 0,
    val offline: Boolean = false,
    val syncError: String? = null
)
