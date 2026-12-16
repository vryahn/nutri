package app.nutrimetry.android

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class ConflictRecoveryTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val folder = File(app.cacheDir, UUID.randomUUID().toString())
    private val context = object : ContextWrapper(app) { override fun getNoBackupFilesDir() = folder }
    private val owner = UUID.randomUUID().toString()
    private val food = UUID.randomUUID().toString()
    private val entry = UUID.randomUUID().toString()
    private val day = "2026-12-14"
    private val received = mutableListOf<JSONObject>()
    private val prefs = JSONObject().put("water_food_id",food).put("meal_templates",JSONArray("""[{"name":"A"}]"""))
    private val baseline = JSONObject("""{"id":"$entry","food_id":"$food","grams":100,"day":"$day","kcal":0,"micros":{"agua_ml":100,"sodio_mg":20}}""")
    private fun open() = Store(context) { path,_, body ->
        when (path.substringAfterLast('/')) {
            "token" -> """{"user":{"id":"$owner"},"access_token":"fixture","refresh_token":"fixture","expires_in":3600}"""
            "foods" -> """[{"id":"$food","owner":"$owner","name":"Agua","kcal":0,"carbs_g":0,"protein_g":0,"fat_g":0,"micros":{"agua_ml":100,"sodio_mg":20}}]"""
            "entry_nutrients" -> "[$baseline]"
            "prefs" -> """[{"data":$prefs}]"""
            "offline_mutation" -> {
                val request = requireNotNull(body)
                received.add(request)
                if (request.getString("p_resource") == "edit_entry") throw HttpError(409,"PT409")
                val expected = request.getJSONObject("p_expected")
                val key = expected.keys().next()
                if (expected.opt(key).toString() != (prefs.opt(key) ?: JSONObject.NULL).toString()) throw HttpError(409,"PT409")
                prefs.put(key,request.getJSONObject("p_body").getJSONObject("patch").get(key))
                """{"value":$prefs}"""
            }
            else -> "[]"
        }
    }
    private suspend fun start() = open().also { it.login("fixture@example.invalid","fixture"); it.load(day) }
    @After fun cleanup() { folder.deleteRecursively() }

    @Test fun staleWaterPreferenceCannotAddMinerals() = runBlocking {
        val store = start()
        store.saveEntry(day,JSONObject().put("water_ml",250))
        val data = open().cached(day)
        val added = data.entries.single { it.getString("id") != entry }
        assertNotEquals(food, added.getString("food_id"))
        assertEquals(data.prefs.getString("water_food_id"),added.getString("food_id"))
        assertEquals(250,added.getJSONObject("micros").getInt("agua_ml"))
        assertTrue(added.getJSONObject("micros").isNull("sodio_mg"))
        assertFalse(isDiaryWaterSentinel(data.foods.first { it.optString("id") == food }))
    }

    @Test fun rejectDependentEditsKeepConfirmedGramsAndSendUnrelatedChange() = runBlocking {
        val store = start()
        for (grams in listOf(150,200)) store.saveEntry(day,JSONObject().put("id",entry).put("grams",grams))
        store.savePrefs(JSONObject().put("units","us"))
        val restarted = open()
        val data = restarted.load(day)
        assertEquals(100,data.entries.single().getInt("grams"))
        assertEquals("us",data.prefs.getString("units"))
        assertEquals(2,data.pending)
        assertEquals(listOf("edit_entry","merge_prefs"),received.map { it.getString("p_resource") })
        val issue = restarted.problems().single()
        val ids = issue.getJSONArray("affectedIds")
        assertEquals(2,ids.length())
        restarted.resolveProblem(ids.getString(0),true,listOf(ids.getString(0),ids.getString(1)))
        assertEquals(0,open().cached(day).pending)
    }

    @Test fun anotherClientsTemplateIsPreservedOnConflict() = runBlocking {
        val store = start()
        store.savePrefs(JSONObject().put("meal_templates",JSONArray("""[{"name":"A"},{"name":"C"}]""")))
        prefs.getJSONArray("meal_templates").put(JSONObject().put("name","B"))
        val data = open().load(day)
        assertEquals("B",data.prefs.getJSONArray("meal_templates").getJSONObject(1).getString("name"))
        assertEquals(1,data.pending)
        assertEquals(1,received.single().getJSONObject("p_expected").getJSONArray("meal_templates").length())
    }
}
