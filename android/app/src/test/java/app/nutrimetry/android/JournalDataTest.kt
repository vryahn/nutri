package app.nutrimetry.android

import java.time.LocalDate
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class JournalDataTest {
    private val day = "2026-12-15"
    private val breakfast = journalObject("id" to "breakfast", "name" to "Desayuno")
    private val dinner = journalObject("id" to "dinner", "name" to "Cena")
    private fun entry(id: String, label: String?, position: Int, item: String = "oat", grams: Double = 120.0,
        date: String = day, created: String = "2026-12-15T09:00:00Z") = journalObject(
        "id" to id, "meal_label_id" to label, "sort_order" to position, "food_id" to item, "grams" to grams,
        "created_at" to created, "day" to date,
    )

    @Test fun offlineMoveKeepsIdentityAndClearRemovesOnlyCapturedIntakes() {
        val first = entry("a", "breakfast", 0).put("pending", true)
        val other = entry("b", "breakfast", 1)
        val destination = entry("c", "dinner", 0)
        val water = entry("water", null, 0, "water", 350.0)
        val staleDay = entry("d", "breakfast", 0, date = "2026-12-14")
        val foods = listOf(first, other, destination)
        val rows = foods + listOf(water, staleDay)
        val request = journalReorder(foods, listOf(breakfast, dinner), "a", "dinner", "c", day)!!
        val local = applyJournalChanges(rows, request, pending = true)
        val moved = local.first { it.optString("id") == "a" }
        assertEquals("dinner", moved.optString("meal_label_id"))
        assertEquals(1, moved.optInt("sort_order"))
        assertEquals(120.0, moved.optDouble("grams"), 0.0)
        assertEquals(first.optString("created_at"), moved.optString("created_at"))
        assertTrue(moved.optBoolean("pending"))
        assertEquals(0, local.single { it.optString("id") == "b" }.optInt("sort_order"))
        val confirmed = applyJournalChanges(local, request, pending = false)
        assertFalse(confirmed.first { it.optString("id") == "a" }.optBoolean("pending"))
        val clear = journalClear(foods, day)
        assertEquals(listOf(water, staleDay), applyJournalChanges(confirmed, clear, pending = true))
        val untag = journalReorder(foods, listOf(breakfast, dinner), "a", null, null, day)!!
        assertTrue(applyJournalChanges(foods, untag, true).first { it.optString("id") == "a" }.isNull("meal_label_id"))
    }

    @Test fun samePortionWarnsThroughThirtyMinutesIncludingOffsetTimestamps() {
        val entries = listOf(
            entry("a", null, 0),
            entry("b", null, 1, created = "2026-12-15T04:30:00-05:00"),
            entry("c", "breakfast", 0, created = "2026-12-15T09:00:00.100Z"),
            entry("d", null, 2, created = "2026-12-15T10:00:00.100Z"),
            entry("bad", null, 3, created = "not available"),
        )
        assertEquals(setOf("a", "b"), journalDuplicateIds(entries))
    }

    @Test fun frequentUsesDatedSectionModeAndDeprioritizesAlreadyLogged() {
        val history = listOf(
            entry("a", "breakfast", 0, "oat", 120.0, "2026-12-14"),
            entry("b", "breakfast", 1, "oat", 160.0, "2026-12-13"),
            entry("c", "breakfast", 2, "oat", 160.0, "2026-12-10"),
            entry("d", "breakfast", 2, "fruit", 90.0, "2026-12-14"),
            entry("e", "dinner", 0, "soup", 400.0, "2026-12-14"),
            entry("f", "breakfast", 0, "old", 90.0, "2026-11-14"),
            entry("g", "breakfast", 0, "future", 90.0, "2026-12-16"),
            entry("h", "breakfast", 0, "water", 500.0, "2026-12-14"),
        )
        val ranked = journalFrequent(history, listOf(entry("i", "breakfast", 0, "oat", 110.0)), LocalDate.parse(day), "breakfast", "water")
        assertEquals(listOf("food:fruit", "food:oat"), ranked.map { it.key })
        assertEquals(160.0, ranked.last().grams, 0.0)
    }

    @Test fun csvUsesUniqueMatchingCsvQuotesAndRealDates() {
        val foods = listOf(journalObject("id" to "tuna", "name" to "Atún, en agua"),
            journalObject("id" to "oat", "name" to "Avena integral"), journalObject("id" to "other", "name" to "Avena tostada"))
        val rows = journalParseImport("""day,meal,food,grams
2026-12-15,desayuno,"Atun, en agua",150
2026-12-16,Cena,Avena,2
2026-02-30,,"Atún, en agua",10
2026-12-15,EXTRA,"Atún, en agua","5,5"""".trimIndent(), foods, listOf(breakfast, dinner))
        assertEquals(4, rows.size)
        assertEquals("tuna", rows[0].payload?.optString("food_id"))
        assertEquals("breakfast", rows[0].payload?.optString("meal_label_id"))
        assertEquals(listOf("sin alimento"), rows[1].issues)
        assertEquals(listOf("fecha"), rows[2].issues)
        assertTrue(rows[3].payload!!.isNull("meal_label_id"))
        assertEquals(5.5, rows[3].payload!!.optDouble("grams"), 0.0)
        assertEquals(listOf(listOf("name", "grams"), listOf("Avena, yogur", "12")), parseCsv("name\tgrams\r\n\"Avena, yogur\"\t12"))
        assertThrows(IllegalArgumentException::class.java) { parseCsv("name,grams\n\"Avena,55") }
    }

    @Test fun liveDifferenceUsesNearestBoundButPartialShowsOnlyObservedSodium() {
        val target = JSONObject("""{"kcal":2000,"protein_g":110,"bounds":{"kcal":{"min":1800,"max":2200},"sodio_mg":{"max":2500}}}""")
        assertEquals(-300.0, diaryLiveDelta("kcal", DiaryMeasure(1500.0, true), target, JSONObject())!!, 0.0)
        assertEquals(0.0, diaryLiveDelta("kcal", DiaryMeasure(1950.0, true), target, JSONObject())!!, 0.0)
        assertNull(diaryLiveDelta("sodio_mg", DiaryMeasure(89.0, false), target, JSONObject()))
        assertEquals(JournalStatus.DANGER, diaryStatus("sodio_mg", DiaryMeasure(89.0, false), target, JSONObject(), true))
        assertEquals(JournalStatus.DANGER, diaryStatus("sodio_mg", DiaryMeasure(0.0, true), target, JSONObject(), true))
        assertEquals(JournalStatus.WARN, diaryStatus("kcal", DiaryMeasure(1770.0, true), target, JSONObject(), true))
        assertEquals(JournalStatus.GOOD, diaryStatus("kcal", DiaryMeasure(1950.0, true), target, JSONObject(), true))
    }

    @Test fun coupledGuideAndQuantityPreserveMassAndUnits() {
        val target = JSONObject("""{"protein_g":100,"rules":{"transition":{"kind":"coupled_band"}},"bounds":{
            "kcal":{"min":1700,"max":1920},"carbs_g":{"min":190,"max":200},"fat_g":{"min":60,"max":80}}}""")
        assertEquals(listOf(100.0, 195.0, 70.0), diaryBandMacros(target, 1810.0))
        assertNull(diaryBandMacros(target, 2000.0))
        assertNull(diaryLiveDelta("fat_g", DiaryMeasure(50.0, true), target, JSONObject()))
        assertNull(journalEntryGrams(50.0, "ml", null))
        assertEquals(112.0, journalEntryGrams(100.0, "ml", 1.12)!!, 0.0)
        assertEquals(150.0, journalEntryGrams(150.0 / JOURNAL_OZ, "oz", null)!!, 0.0)
        assertNull(journalEntryGrams(.001, "fl oz", 1.0))
    }
}
