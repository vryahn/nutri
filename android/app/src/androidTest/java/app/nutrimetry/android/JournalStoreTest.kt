package app.nutrimetry.android

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class JournalStoreTest {
    @Test fun rearrangementAndClearSurviveRestartAndKeepWater() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(app.cacheDir, UUID.randomUUID().toString())
        val context = object : ContextWrapper(app) { override fun getNoBackupFilesDir() = directory }
        val user = UUID.randomUUID().toString()
        val date = "2026-12-15"
        fun uuid() = UUID.randomUUID().toString()
        val food = uuid()
        val waterFood = uuid()
        val source = journalObject("id" to uuid(), "name" to "Desayuno", "sort_order" to 0)
        val target = journalObject("id" to uuid(), "name" to "Cena", "sort_order" to 1)
        val eaten = journalObject("id" to uuid(), "day" to date, "food_id" to food,
            "meal_label_id" to source.getString("id"), "sort_order" to 0, "grams" to 100)
        val water = journalObject("id" to uuid(), "day" to date, "food_id" to waterFood,
            "kcal" to 0, "grams" to 250, "micros" to journalObject("agua_ml" to 250))
        var server = listOf(eaten, water)
        var offline = false
        val receipts = mutableListOf<String>()
        fun store() = Store(context) { path, _, body ->
            if (offline) throw IOException("Offline fixture")
            when (path) {
                "auth/v1/token" -> """{"user":{"id":"$user"},"access_token":"synthetic","refresh_token":"synthetic","expires_in":3600}"""
                "rest/v1/entry_nutrients" -> JSONArray(server).toString()
                "rest/v1/meal_labels" -> JSONArray(listOf(source, target)).toString()
                "rest/v1/rpc/offline_mutation" -> {
                    val request = requireNotNull(body)
                    receipts.add(request.getString("p_id"))
                    server = applyJournalChanges(server, request, false)
                    """{"value":null}"""
                }
                else -> "[]"
            }
        }
        try {
            val first = store()
            first.login("journal@example.invalid", "synthetic")
            first.load(date)
            offline = true
            val move = journalReorder(listOf(eaten), listOf(source, target), eaten.getString("id"), target.getString("id"), null, date)!!
            first.queueMutation(move)
            val pending = store().cached(date).entries.single { !isDiaryWater(it, null) }
            assertTrue(pending.optBoolean("pending"))
            assertEquals(target.getString("id"), pending.getString("meal_label_id"))
            val clear = journalClear(listOf(pending), date)
            store().queueMutation(clear)
            assertEquals(water.getString("id"), store().cached(date).entries.single().getString("id"))
            offline = false
            val confirmed = store().load(date)
            assertEquals(listOf(move.getString("p_id"), clear.getString("p_id")), receipts)
            assertEquals(0, confirmed.pending)
            assertEquals(water.getString("id"), confirmed.entries.single().getString("id"))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun lostBatchReceiptReusesOperationAndOriginalPayloadAfterStoreReopen() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(app.cacheDir, UUID.randomUUID().toString())
        val context = object : ContextWrapper(app) { override fun getNoBackupFilesDir() = directory }
        val user = UUID.randomUUID().toString()
        val sent = mutableListOf<JSONObject>()
        fun store() = Store(context) { path, _, body ->
            when (path) {
                "auth/v1/token" -> """{"user":{"id":"$user"},"access_token":"synthetic","refresh_token":"synthetic","expires_in":3600}"""
                "rest/v1/rpc/offline_mutation" -> {
                    sent.add(requireNotNull(body))
                    if (sent.size == 1) throw IOException("Receipt lost")
                    """{"value":[{}]}"""
                }
                else -> "[]"
            }
        }
        try {
            val first = store()
            first.login("journal@example.invalid", "synthetic")
            val rows = listOf(journalObject("food_id" to UUID.randomUUID().toString(), "grams" to 150.0, "day" to "2026-12-15"))
            try { journalSubmitBatch(context, first, "restore-one-copy") { rows }; fail("Expected lost receipt") }
            catch (_: IOException) { }
            val count = journalSubmitBatch(context, store(), "restore-one-copy") { error("Retry must use original payload") }
            assertEquals(1, count)
            assertEquals(sent.first().toString(), sent.last().toString())
        } finally {
            directory.deleteRecursively()
        }
    }
}
