package app.nutrimetry.android

import java.math.BigDecimal
import java.math.RoundingMode
import org.json.JSONObject

/** Mirrors daily_totals from entry_nutrients rows for a single account and date. */
internal fun journalTotal(day: String, entries: List<JSONObject>): JSONObject? {
    val rows = entries.filter { it.diaryText("day") == day }
    if (rows.isEmpty()) return null

    fun decimal(raw: Any?) = (raw as? Number)?.toString()?.toBigDecimalOrNull()
    val macros = mutableMapOf<String, BigDecimal>()
    val micros = mutableMapOf<String, BigDecimal>()
    var complete: Set<String>? = null
    for (row in rows) {
        for (macro in diaryMacros) {
            val value = decimal(row.opt(macro.key)) ?: continue
            macros.merge(macro.key, value, BigDecimal::add)
        }
        row.optJSONObject("micros")?.let { nutrients ->
            for (key in nutrients.keys()) {
                val value = decimal(nutrients.opt(key)) ?: continue
                micros[key] = (micros.getOrDefault(key, BigDecimal.ZERO) + value).setScale(3, RoundingMode.HALF_UP)
            }
        }
        val known = row.optJSONObject("micros_complete")?.let { coverage ->
            coverage.keys().asSequence().filter { key ->
                val flag = coverage.opt(key)
                flag == true || decimal(flag) != null
            }.toSet()
        }.orEmpty()
        complete = complete?.intersect(known) ?: known
    }

    return JSONObject().put("day", day).apply {
        rows.first().diaryText("owner")?.let { put("owner", it) }
        for (macro in diaryMacros) {
            put(macro.key, macros[macro.key]?.setScale(1, RoundingMode.HALF_UP) ?: JSONObject.NULL)
        }
        put("micros", JSONObject().apply { micros.forEach { (key, value) -> put(key, value) } })
        put("micros_complete", JSONObject().apply { complete.orEmpty().forEach { put(it, true) } })
    }
}
