package app.nutrimetry.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class GoalsTest {
    private val day = LocalDate.of(2026, 12, 15)
    private val from = day.minusDays(28).toString()
    private fun phase() = List(7) { JSONObject().put("dow",it).put("valid_from",from).put("goal","deficit")
        .put("kcal",2000).put("carbs_g",200).put("_revision","rev$it").put("rules",JSONObject()) }
    private val body = List(21) { JSONObject().put("day",day.minusDays(it.toLong()).toString())
        .put("metrics",JSONObject().put("peso_kg",if (it < 7) 70 else 72)) }
    private val daily = List(14) { JSONObject().put("day",day.minusDays(it.toLong()).toString()).put("kcal",2000) }

    @Test fun phasePreservesReviewedRevisionsAndNulls() {
        val rows = phase()
        val draft = GoalDraft("current",rows,rows,from)
        draft.values[2].fields["min.sodio_mg"] = "400"
        draft.values[2].fields["azucar_g"] = "0"
        val payload = draft.request("demo").getJSONObject("p_body")
        assertEquals(7,payload.getJSONArray("p_rows").length())
        assertEquals("rev2",payload.getJSONArray("p_expected").getString(2))
        val row = payload.getJSONArray("p_rows").getJSONObject(2)
        assertEquals(1500,row.getJSONObject("bounds").getJSONObject("sodio_mg").getInt("min"))
        assertTrue(row.isNull("protein_g"))
        assertEquals(0,row.getJSONObject("micros").getInt("azucar_g"))
        assertFalse(row.has("_revision"))
    }
    @Test fun wizardConflictAndOverridesAreAtomic() {
        val draft = GoalDraft("wizard",emptyList(),phase(),from)
        draft.values[0].fields["kcal"] = "2010"
        draft.groups[4] = 1
        draft.values[1].fields["kcal"] = "2200"
        val extra = GoalDraft("override",emptyList(),emptyList(),day.toString())
        draft.extras.add(extra)
        assertThrows(IllegalArgumentException::class.java) { draft.request("demo",true) }
        extra.values[0].fields["kcal"] = "2080"
        assertThrows(IllegalArgumentException::class.java) { draft.request("demo") }
        val body = draft.request("demo",true).getJSONObject("p_body")
        assertEquals(7,body.getJSONArray("p_expected").length())
        assertEquals(2200,body.getJSONArray("p_phase").getJSONObject(4).getInt("kcal"))
        assertFalse(body.getJSONArray("p_exceptions").getJSONObject(0).has("micros"))
        draft.extras.add(extra)
        assertThrows(IllegalArgumentException::class.java) { draft.request("demo",true) }
    }
    @Test fun protectionPrecedesRulesAndNeverAppliesItself() {
        val rows = phase()
        val result = requireNotNull(evaluatePhase(rows,body,daily,day))
        assertEquals(2100,result.rows.first().getInt("kcal"))
        assertEquals(225,result.rows.first().getInt("carbs_g"))
        assertEquals(2000,rows.first().getInt("kcal"))
        assertNull(evaluatePhase(rows,body.drop(3),daily,day))
        assertNull(evaluatePhase(rows,body,daily.take(9),day))
        val rules = rows.first().getJSONObject("rules")
        rules.put("transition",JSONObject().put("kind","coupled_band"))
        assertTrue(requireNotNull(evaluatePhase(rows,body,daily,day)).rows.isEmpty())
        rules.put("paused_until",day.toString())
        assertNull(evaluatePhase(rows,body,daily,day))
    }
    @Test fun scopeClampAndExpiry() {
        val rows = phase().map { it.put("goal","volumen") }
        val rules = rows.first().getJSONObject("rules").put("kcal_max",2050).put("items",JSONArray(
            """[{"kind":"estancamiento","id":"flat","days":10,"delta_carbs_g":25,"scope":[1],"auto":true}]"""))
        val result = requireNotNull(evaluatePhase(rows,body,daily,day))
        assertEquals(2050,result.rows[1].getInt("kcal"))
        assertEquals(2000,result.rows[0].getInt("kcal"))
        rules.put("valid_until",day.toString())
        assertNull(evaluatePhase(rows,body,daily,day))
    }
}
