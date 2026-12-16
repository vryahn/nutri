package app.nutrimetry.android

import java.time.LocalDate
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TodayNutritionTest {
    @Test
    fun overrideTakesPrecedenceAndExpiredPhaseIsNeverReplacedByOlderPhase() {
        val day = LocalDate.parse("2026-12-15")
        val old = JSONObject("""{"dow":2,"valid_from":"2026-10-01","kcal":1900}""")
        val expired = JSONObject("""{"dow":2,"valid_from":"2026-12-01","kcal":2200,"rules":{"valid_until":"2026-12-14"}}""")
        val future = JSONObject("""{"dow":2,"valid_from":"2026-12-16","kcal":2500}""")
        val override = JSONObject("""{"day":"2026-12-15","protein_g":135}""")
        val invalid = JSONObject("""{"day":"2026-12-15","kcal":-1}""")

        assertEquals(DiaryReference(null, "2026-12-14"), diaryReference(listOf(invalid, expired, future, old), day))
        assertEquals(override, diaryReference(listOf(old, future, expired, override), day).target)
        assertEquals(old, diaryReference(listOf(future, old), day).target)
    }

    @Test
    fun explicitZeroIsKnownWithoutInventingUndeclaredMicros() {
        val knownZero = JSONObject("""{"kcal":20,"micros":{"sodio_mg":0},"micros_complete":{"sodio_mg":true}}""")
        val recipe = JSONObject("""{"kcal":120,"micros":{"sodio_mg":35},"micros_complete":{}}""")
        val water = JSONObject("""{"food_id":"water","kcal":0,"grams":250,"micros":{"agua_ml":250},"micros_complete":{"agua_ml":true}}""")
        assertTrue(isDiaryWater(water, null))
        assertEquals(DiaryMeasure(0.0, true), diaryNutrientTotal("sodio_mg", listOf(knownZero), emptyList()))
        assertEquals(DiaryMeasure(35.0, false), diaryNutrientTotal("sodio_mg", listOf(knownZero, recipe), listOf(water)))
        assertEquals(DiaryMeasure(140.0, true), diaryNutrientTotal("kcal", listOf(knownZero, recipe), listOf(water)))
        assertEquals(DiaryMeasure(250.0, false), diaryNutrientTotal("agua_ml", listOf(knownZero), listOf(water)))
        assertNull(diaryNutrientTotal("potasio_mg", listOf(knownZero, recipe), emptyList()).value)
    }

    @Test
    fun partialSodiumStillSignalsFixedFloorAndLeavesUnknownUnclassified() {
        val target = JSONObject("""{"bounds":{"sodio_mg":{"min":1,"max":3000},"protein_g":{"max":180}},"protein_g":150}""")
        val range = diaryRange(target, JSONObject(), "sodio_mg")
        assertEquals(DiaryRange(1500.0, 3000.0), range)
        assertEquals(DiaryRange(150.0, 180.0), diaryRange(target, JSONObject(), "protein_g"))
        assertTrue(diaryDanger("sodio_mg", DiaryMeasure(100.0, false), range, true))
        assertTrue(diaryDanger("sodio_mg", DiaryMeasure(3100.0, false), range, true))
        assertFalse(diaryDanger("sodio_mg", DiaryMeasure(null, false), range, true))
    }
}
