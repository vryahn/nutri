package app.nutrimetry.android

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.UUID

class SessionTest {
    @Test fun lostReceiptSurvivesRestartAndAccountChange() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(app.cacheDir, UUID.randomUUID().toString())
        val context = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = dir
        }
        val food = UUID.randomUUID().toString()
        val day = "2026-12-15"
        val a = UUID.randomUUID().toString()
        val b = UUID.randomUUID().toString()
        var user = a
        val requests = mutableListOf<String>()
        var stored: JSONObject? = null
        fun open() = Store(context) { path, query, body ->
            when {
                path == "auth/v1/token" -> """{"user":{"id":"$user"},"access_token":"fixture","refresh_token":"fixture","expires_in":3600}"""
                path == "auth/v1/logout" -> ""
                path == "rest/v1/rpc/offline_mutation" -> {
                    assertEquals(a, user)
                    val mutation = requireNotNull(body)
                    requests.add(mutation.getString("p_id"))
                    if (stored == null) {
                        stored = mutation.getJSONObject("p_body")
                        throw IOException("Simulated lost receipt")
                    }
                    """{"value":[$stored]}"""
                }
                query.contains("offset=") && !query.contains("offset=0") -> "[]"
                user == b -> "[]"
                path == "rest/v1/foods" -> """[{"id":"$food","name":"Ejemplo","kcal":200,"micros":{"sodio_mg":10}}]"""
                path == "rest/v1/entry_nutrients" && stored != null -> "[$stored]"
                else -> "[]"
            }
        }
        try {
            val first = open()
            first.login("a@example.invalid", "fixture")
            assertEquals(1, first.load(day).foods.size)
            first.saveEntry(day, JSONObject().put("food_id", food).put("grams", 150))
            val pending = first.load(day)
            assertEquals(1, pending.pending)
            assertEquals(300.0, pending.entries.single().getDouble("kcal"), 0.0)
            val second = open()
            assertEquals(a, second.owner)
            assertEquals(1, second.cached(day).pending)
            second.logout()
            user = b
            second.login("b@example.invalid", "fixture")
            val other = second.load(day)
            assertTrue(other.entries.isEmpty() && other.foods.isEmpty() && other.pending == 0)
            assertEquals(1, requests.size)
            second.logout()
            user = a
            second.login("a@example.invalid", "fixture")
            val confirmed = second.load(day)
            assertEquals(0, confirmed.pending)
            assertEquals(2, requests.size)
            assertEquals(requests.first(), requests.last())
            assertEquals(pending.entries.single().getString("id"), confirmed.entries.single().getString("id"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
