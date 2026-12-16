package app.nutrimetry.android

import java.time.LocalDate
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProgressDataTest {
    @Test fun phaseUnionKeepsCalendarOffsetsAndDisablesPreviousComparison() {
        val start = LocalDate.parse("2026-12-01")
        val keys = listOf(0L, 3L, 4L, 5L, 6L).map(start::plusDays)
        val windows = listOf(keys[0]..keys[0], keys[1]..keys[4])
        val values = listOf(1800, 2100, 2200, 2300, 2400)
        val targets = keys.map { JSONObject().put("day", "$it").put("kcal", 2000) }
        val totals = keys.zip(values).map { (day, kcal) -> JSONObject().put("day", "$day").put("kcal", kcal) }
        val period = DashPeriod(windows, phaseMode = true)
        val data = DashData(period, emptyList(), totals, totals, emptyList(), emptyList(),
            targets, windows.map { DashPhase(it, "", "mantenimiento", false) }, JSONObject())
        val kcal = dashNutrition.first()
        assertEquals(5, data.days.size)
        assertFalse(data.trimmed)
        assertNull(period.prior())
        assertNull(data.summary(kcal, DashMode.MEAN).delta)
        assertEquals(100.0, data.summary(kcal, DashMode.TREND).value!!, 0.0001)
        assertEquals(2200.0, data.summary(kcal, DashMode.MEDIAN).value!!, 0.0)
        assertEquals(10_800.0, data.summary(kcal, DashMode.SUM).value!!, 0.0)
        assertEquals("P25–P75  2100–2300", data.summary(kcal, DashMode.MEDIAN).detail)
    }

    @Test fun coverageProtectsMicronutrientAdherenceAndExportLeavesMissingBlank() {
        val start = LocalDate.parse("2026-12-01")
        val keys = (0L..2L).map(start::plusDays)
        val totals = listOf(
            JSONObject("""{"kcal":1900,"micros":{"sodio_mg":0},"micros_complete":{"sodio_mg":true}}"""),
            JSONObject("""{"kcal":1900,"micros":{"sodio_mg":5000},"micros_complete":{}}"""),
            JSONObject("""{"kcal":1900}"""),
        ).mapIndexed { index, row -> row.put("day", keys[index].toString()) }
        val targets = keys.map { JSONObject().put("day", "$it").put("kcal", 1900)
            .put("micros", JSONObject().put("sodio_mg", 2000)) }
        val data = DashData(DashPeriod(listOf(keys.first()..keys.last())), emptyList(), totals, emptyList(), emptyList(),
            emptyList(), targets, emptyList(), JSONObject())
        val sodium = dashNutrition.single { it.key == "sodio_mg" }
        val average = data.summary(sodium, DashMode.MEAN)
        assertEquals("partial", average.coverage)
        assertEquals(5000.0 / 3, average.value!!, 0.0001)
        assertNull(average.ratio)
        assertNull(data.summary(sodium, DashMode.BAYES).value)
        assertEquals("complete", dashCoverage(totals[0], "sodio_mg"))
        assertEquals("unknown", dashCoverage(totals[2], "sodio_mg"))
        val raw = String(rawDashboardCsv(listOf(totals[2].progressCopy().put("item", "Arroz, \"cocido\""))))
        val csv = parseCsv(raw)
        val sodiumIndex = csv[0].indexOf("sodio_mg")
        assertEquals("", csv[1][sodiumIndex])
        assertEquals("Arroz, \"cocido\"", csv[1][3])
        assertEquals("{}", csv[1].last())
    }

    @Test fun unboundedMicronutrientsAndEnergyUseTheirOwnAdherenceBands() {
        val day = LocalDate.parse("2026-12-01")
        val target = JSONObject("""{"kcal":2000,"micros":{"fibra_g":25,"grasa_sat_g":20}}""").put("day", "$day")
        val total = JSONObject("""{"kcal":1800,"micros":{"fibra_g":10,"grasa_sat_g":25},"micros_complete":{"fibra_g":true,"grasa_sat_g":true}}""")
            .put("day", "$day")
        val data = DashData(DashPeriod(listOf(day..day)), emptyList(), listOf(total), emptyList(), emptyList(),
            emptyList(), listOf(target), emptyList(), JSONObject())
        val results = dashNutrition.associate { it.key to data.summary(it, DashMode.MEAN) }
        assertEquals(1, results.getValue("fibra_g").status)
        assertEquals(40.0, results.getValue("fibra_g").ratio!!, 0.0)
        assertEquals(2, results.getValue("grasa_sat_g").status)
        assertEquals(125.0, results.getValue("grasa_sat_g").ratio!!, 0.0)
        assertEquals(1, results.getValue("kcal").status)
        assertEquals(90.0, results.getValue("kcal").ratio!!, 0.0)
    }

    @Test fun dayTotalsIncludePlainWaterAndRetainUnknownsAtSqlPrecision() {
        val date = "2026-12-01"
        val rows = listOf(
            JSONObject("""{"owner":"fixture","day":"2026-12-01","food_id":"water","grams":250,"kcal":0,"micros":{"agua_ml":250,"potasio_mg":0},"micros_complete":{"agua_ml":true,"potasio_mg":true}}"""),
            JSONObject("""{"owner":"fixture","day":"2026-12-01","recipe_id":"recipes","kcal":12.3,"protein_g":1.04,"micros":{"agua_ml":2.015,"sodio_mg":12.555,"potasio_mg":0},"micros_complete":{"agua_ml":true,"potasio_mg":true}}"""),
            JSONObject("""{"owner":"fixture","day":"2026-12-01","kcal":12.4,"protein_g":1.01,"carbs_g":0,"micros":{"sodio_mg":4.566,"potasio_mg":0,"magnesio_mg":null},"micros_complete":{"potasio_mg":true,"sodio_mg":true}}"""),
            JSONObject("""{"owner":"fixture","day":"2026-12-02","kcal":1000,"micros":{"agua_ml":999}}"""),
        )
        val total = journalTotal(date, rows)!!
        assertEquals(date, total.getString("day"))
        assertEquals("fixture", total.getString("owner"))
        assertEquals(24.7, total.getDouble("kcal"), 0.0)
        assertEquals(2.1, total.getDouble("protein_g"), 0.0)
        assertEquals(0.0, total.getDouble("carbs_g"), 0.0)
        assertTrue(total.isNull("fat_g"))
        assertEquals(252.015, dashValue(total, "agua_ml")!!, 0.0)
        assertEquals(17.121, dashValue(total, "sodio_mg")!!, 0.0)
        assertEquals("partial", dashCoverage(total, "sodio_mg"))
        assertEquals(0.0, dashValue(total, "potasio_mg")!!, 0.0)
        assertEquals("complete", dashCoverage(total, "potasio_mg"))
        assertEquals("unknown", dashCoverage(total, "magnesio_mg"))
        assertNull(journalTotal("2026-12-03", rows))
    }

    @Test fun advancedStatisticsIncludeObservedPartialValuesWithoutClaimingAdherence() {
        val first = LocalDate.parse("2026-12-01")
        val days = (0L..2L).map(first::plusDays)
        val totals = listOf(5, 10, 30).mapIndexed { index, value ->
            JSONObject().put("day", days[index].toString()).put("kcal", 1900)
                .put("micros", JSONObject().put("fibra_g", value))
                .put("micros_complete", JSONObject().put("fibra_g", index > 0))
        }
        val targets = days.map { JSONObject().put("day", "$it").put("kcal", 1900)
            .put("micros", JSONObject().put("fibra_g", 25)) }
        val data = DashData(DashPeriod(listOf(days.first()..days.last())), emptyList(), totals, emptyList(), emptyList(),
            emptyList(), targets, emptyList(), JSONObject())
        val fiber = dashNutrition.single { it.key == "fibra_g" }
        val expected = mapOf(DashMode.MEDIAN to 10.0, DashMode.DEVIATION to kotlin.math.sqrt(175.0), DashMode.TREND to 12.5)
        for ((mode, value) in expected) {
            val row = data.summary(fiber, mode)
            assertEquals(value, row.value!!, 1e-8)
            assertEquals("partial", row.coverage)
            assertNull(row.ratio)
            assertNull(row.status)
        }
    }

    @Test fun plotMarksIsolatedValuesAndReferenceWithoutConnectingGaps() {
        val isolated = List<Double?>(90) { if (it in setOf(0, 40, 89)) it.toDouble() else null }
        assertEquals(listOf(0, 40, 89), isolated.indices.filter { plotMarksPoint(isolated, it, dashed = false) })
        val goal = List<Double?>(90) { if (it == 40) 2200.0 else null }
        assertEquals(listOf(40), goal.indices.filter { plotMarksPoint(goal, it, dashed = true) })
        val consecutive = isolated.toMutableList().apply { this[41] = 42.0 }
        assertEquals(listOf(0, 89), consecutive.indices.filter { plotMarksPoint(consecutive, it, dashed = false) })
        assertTrue(plotMarksPoint(listOf(2200.0), 0, dashed = true))
    }

    @Test fun bayesianIntervalMatchesBetaTwoTwo() {
        val (mean, low, high) = dashPosterior(1, 2)
        assertEquals(0.5, mean, 1e-8)
        assertEquals(0.09429932, low, 1e-7)
        assertEquals(0.90570068, high, 1e-7)
    }

    @Test fun stockReducersDoNotSumAndDailyNutrientPlotsKeepUnknownGap() {
        val day = LocalDate.parse("2026-12-01")
        val next = day.plusDays(1)
        val period = DashPeriod(listOf(day..next))
        val totals = listOf(
            JSONObject("""{"kcal":1800,"micros":{"sodio_mg":500},"micros_complete":{}}""").put("day", "$day"),
            JSONObject("""{"kcal":1800,"micros":{"sodio_mg":550},"micros_complete":{"sodio_mg":true}}""").put("day", "$next"),
        )
        val body = listOf(JSONObject("""{"metrics":{"peso_kg":70}}""").put("day", "$day"),
            JSONObject("""{"metrics":{"peso_kg":72}}""").put("day", "$next"))
        val data = DashData(period, emptyList(), totals, emptyList(), body, emptyList(), emptyList(), emptyList(), JSONObject())
        val chart = DashChart(keys = listOf("peso_kg"), aggregation = "semana", reducer = "suma")
        assertEquals("promedio", chart.record().getString("reducer"))
        assertEquals(listOf(listOf(71.0)), data.chartValues(chart).second)
        val daily = data.chartValues(DashChart(keys = listOf("sodio_mg"), aggregation = "dia")).second.first()
        assertEquals(listOf(null, 550.0), daily)
    }

    @Test fun askPlansClampDatesCapDetailsAndKeepCoverage() {
        val today = LocalDate.parse("2026-12-16")
        val plan = dashAskPlan(JSONObject("""{"date_from":"2024-01-01","date_to":"2026-12-20","nutrients":["kcal","sodio_mg","inventado","kcal"],"need_detail":true}"""), today)
        assertEquals(today, plan.to)
        assertEquals(today.minusDays(91), plan.from)
        assertEquals(listOf("kcal", "sodio_mg"), plan.nutrients)
        assertTrue(plan.clamped)
        val entry = JSONObject("""{"day":"2026-12-16","kcal":201,"item":"guiso","grams":150,"micros":{"sodio_mg":42}}""")
        val context = dashboardAskContext(plan, listOf(entry), emptyList(), List(401) { entry })
        assertTrue(context.contains("sodio_mg_coverage"))
        assertTrue(context.contains("2026-12-16,201,42,partial"))
        assertTrue(context.contains("(recortado a 400 alimentos de 401)"))
    }

    @Test fun draftPreservesUntouchedMetricsAndAcknowledgesOnlySubmittedValues() {
        val row = JSONObject("""{"id":"a","day":"2026-12-01","metrics":{"peso_kg":72,"cintura_cm":88},"note":"original","photo_paths":["photo"]}""")
        val first = JSONObject("""{"metrics":{"peso_kg":"72,5"},"note":""}""")
        val patch = bodyPatch(row, first)
        assertEquals(72.5, patch.metrics.getDouble("peso_kg"), 0.0)
        assertEquals(88.0, patch.metrics.getDouble("cintura_cm"), 0.0)
        assertEquals(JSONObject.NULL, patch.note)
        val sent = bodyMutation(row, row.getString("day"), patch, capture = false, removing = false)!!
        assertEquals("eq.a", sent.getJSONObject("p_filter").getString("id"))
        assertEquals(72.0, sent.getJSONObject("p_expected").getJSONObject("metrics").getDouble("peso_kg"), 0.0)
        assertFalse(sent.getJSONObject("p_body").has("photo_paths"))
        val updated = JSONObject("""{"metrics":{"peso_kg":"73","cintura_cm":"89"},"note":""}""")
        val remaining = bodyAcknowledge(updated, first)
        assertFalse(remaining.has("note"))
        assertEquals("73", remaining.getJSONObject("metrics").getString("peso_kg"))
        assertEquals("89", remaining.getJSONObject("metrics").getString("cintura_cm"))
        assertThrows(IllegalArgumentException::class.java) {
            bodyPatch(row, JSONObject("""{"metrics":{"peso_kg":"-5"}}"""))
        }
    }

    @Test fun bodyCsvAliasesCollisionRulesAndDerivedValuesMatchApple() {
        val input = "day,weight,peso_kg,body_fat,note\n2026-12-01,72,72,20,first\n2026-12-01,71,71,20,duplicate\n2026-12-02,70,71,82,conflict\n2026-02-30,73,73,20,badDate"
        val result = bodyImportRows(parseCsv(input))
        assertEquals(listOf(true, false, false, false), result.map(BodyImportRow::valid))
        assertTrue(result[1].warnings.contains("Fecha repetida"))
        assertTrue(result[2].warnings.contains("fuera de rango"))
        assertEquals("first", result[0].note)
        val derived = bodyDerivedValues(result[0].metrics, 175.0)
        assertEquals(57.6, derived.getDouble("ffm_kg"), 0.001)
        assertEquals(23.5, derived.getDouble("imc"), 0.001)
        assertEquals(18.8, derived.getDouble("ffmi"), 0.001)
    }

    @Test fun photoReferencePatchProtectsConcurrentPhotosAndLastPhotoDeleteChecksRecord() {
        val row = JSONObject("""{"id":"fixture","day":"2026-12-01","metrics":{},"note":null,"photo_paths":["a","b"]}""")
        val next = photoReferenceMutation(row, "2026-12-01", listOf("b"))
        assertEquals("update", next.getString("p_kind"))
        assertEquals(2, next.getJSONObject("p_expected").getJSONArray("photo_paths").length())
        assertFalse(next.getJSONObject("p_expected").has("metrics"))
        val final = photoReferenceMutation(row.progressCopy().put("photo_paths", JSONArray(listOf("b"))), "2026-12-01", emptyList())
        assertEquals("delete", final.getString("p_kind"))
        assertTrue(final.getJSONObject("p_expected").has("metrics"))
        assertTrue(final.getJSONObject("p_expected").has("note"))
    }
}
