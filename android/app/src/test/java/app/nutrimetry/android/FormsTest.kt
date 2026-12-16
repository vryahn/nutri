package app.nutrimetry.android

import org.junit.Assert.*
import org.junit.Test

class FormsTest {
    @Test fun explicitZeroAndDecimalComma() {
        assertEquals(0.0, "0".quantity()!!, 0.0)
        assertEquals(1.25, "1,25".quantity()!!, 0.0)
        listOf("", "-1", "NaN", "1,000.8", "Infinity", "1e9").forEach { assertNull(it.quantity()) }
    }

    @Test fun suspiciousLabelsRequireReview() {
        val item = mapOf("kcal" to 200.0, "protein_g" to 10.0, "carbs_g" to 22.0, "fat_g" to 8.0)
        assertNull(foodIssue(item))
        assertNotNull(foodIssue(item + ("kcal" to 20.0)))
        assertNotNull(foodIssue(item + ("fibra_g" to 40.0)))
        assertNotNull(foodIssue(item + ("sodio_mg" to 40001.0)))
    }
}
