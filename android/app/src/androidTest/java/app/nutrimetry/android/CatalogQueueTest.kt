package app.nutrimetry.android

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.UUID

class CatalogQueueTest {
    @Test fun missingReceiptReopensWithSameFoodAndOperationIds() = runBlocking {
        val owner = UUID.randomUUID().toString()
        val foodId = UUID.randomUUID().toString()
        val operation = UUID.randomUUID().toString()
        val date = "2026-12-15"
        var persisted: JSONObject? = null
        val calls = mutableListOf<String>()
        withStoreDirectory { context ->
            fun open() = Store(context) { path, _, body ->
                when (path) {
                    "auth/v1/token" -> session(owner)
                    "rest/v1/rpc/offline_mutation" -> {
                        val request = requireNotNull(body)
                        calls.add(request.getString("p_id"))
                        val row = request.getJSONObject("p_body")
                        if (persisted == null) {
                            persisted = row
                            throw IOException("Receipt lost after commit")
                        }
                        assertEquals(persisted.toString(), row.toString())
                        catalogJson("value" to JSONArray(listOf(persisted))).toString()
                    }
                    "rest/v1/foods" -> JSONArray(listOfNotNull(persisted)).toString()
                    else -> "[]"
                }
            }
            val store = open()
            store.login("fixture@example.invalid", "fixture")
            val request = catalogFoodWrite(FoodDraft(name = "Avena", macros = mapOf(
                "kcal" to "100", "protein_g" to "5", "carbs_g" to "20", "fat_g" to "0"
            )), owner, null, foodId, operation)
            assertNull(store.submitMutation(request, awaitReceipt = true))
            val reopened = open()
            val local = reopened.cached(date)
            assertEquals(1, local.pending)
            assertEquals(foodId, local.foods.single().getString("id"))
            assertEquals(owner, local.foods.single().getString("owner"))
            val synced = reopened.load(date)
            assertEquals(0, synced.pending)
            assertEquals(foodId, synced.foods.single().getString("id"))
            assertEquals(listOf(operation, operation), calls)
        }
    }

    @Test fun queuedRecipeEditsAndUndoUseConfirmedServerRevisions() = runBlocking {
        val owner = UUID.randomUUID().toString()
        val foodId = UUID.randomUUID().toString()
        val food = catalogJson("id" to foodId, "name" to "Avena", "source" to "manual", "kcal" to 100)
        var onServer: JSONObject? = null
        var applyCount = 0
        var sentUndo: String? = null
        val requests = mutableListOf<String>()
        withStoreDirectory { context ->
            val store = Store(context) { path, _, payload ->
                when (path) {
                    "auth/v1/token" -> session(owner)
                    "rest/v1/foods" -> JSONArray(listOf(food)).toString()
                    "rest/v1/recipes" -> JSONArray(listOfNotNull(onServer?.optJSONObject("recipe"))).toString()
                    "rest/v1/rpc/recipe_edit_snapshot" -> onServer?.toString() ?: "null"
                    "rest/v1/rpc/offline_mutation" -> {
                        val request = requireNotNull(payload)
                        val body = request.getJSONObject("p_body")
                        val kind = request.getString("p_resource")
                        requests.add(kind)
                        when (kind) {
                            "save_recipe_checked" -> {
                                val id = body.diaryText("p_recipe_id") ?: body.getString("p_creation_id")
                                if (onServer == null) assertTrue(body.isNull("p_expected"))
                                else assertEquals(onServer?.getString("revision"), body.getString("p_expected"))
                                applyCount += 1
                                onServer = catalogJson("recipe" to catalogJson("id" to id, "owner" to owner,
                                    "name" to body.getString("p_name"), "created_at" to "2026-12-15T00:00:00Z"),
                                    "revision" to "server-$applyCount",
                                    "items" to JSONArray(body.getJSONArray("p_items").catalogObjects().map {
                                        it.copyCatalog().put("recipe_id", id).put("foods", food)
                                    }))
                                catalogJson("value" to id, "snapshots" to catalogJson("recipe" to onServer)).toString()
                            }
                            "delete_recipe_with_snapshot" -> {
                                val before = checkNotNull(onServer).copyCatalog()
                                assertEquals(before.getString("revision"), request.getJSONObject("p_expected").getString("revision"))
                                sentUndo = before.toString()
                                onServer = null
                                catalogJson("value" to before.put("undo", sentUndo)).toString()
                            }
                            "restore_recipe" -> {
                                assertEquals(sentUndo, body.getString("p_snapshot"))
                                val restored = JSONObject(body.getString("p_snapshot")).put("revision", "restored")
                                onServer = restored
                                catalogJson("value" to restored.getJSONObject("recipe").getString("id"),
                                    "snapshots" to catalogJson("recipe" to restored)).toString()
                            }
                            else -> error("Unexpected mutation $kind")
                        }
                    }
                    else -> "[]"
                }
            }
            store.login("fixture@example.invalid", "fixture")
            store.load("2026-12-15")
            val draft = RecipeDraft(name = "Original", ingredients = listOf(RecipeIngredient(food, "100")))
            assertNull(store.submitMutation(draft.request(UUID.randomUUID().toString()), awaitReceipt = false))
            val key = catalogJson("p_recipe_id" to draft.creationId)
            val pending = RecipeDraft.fromSnapshot(JSONObject(store.rpc("recipe_edit_snapshot", key)), false)
            assertEquals("Original", pending.name)
            assertTrue(pending.revision!!.startsWith("local:"))
            assertNull(store.submitMutation(pending.copy(name = "Editada").request(UUID.randomUUID().toString()), false))
            val edited = JSONObject(store.rpc("recipe_edit_snapshot", key))
            val delete = catalogMutation("rpc", "delete_recipe_with_snapshot", key,
                expected = catalogJson("revision" to edited.getString("revision")))
            assertNull(store.submitMutation(delete, false))
            assertEquals("null", store.rpc("recipe_edit_snapshot", key))
            assertNull(store.submitMutation(catalogMutation("rpc", "restore_recipe",
                catalogJson("p_snapshot" to edited.toString())), false))
            assertEquals("Editada", JSONObject(store.rpc("recipe_edit_snapshot", key)).getJSONObject("recipe").getString("name"))
            val synced = store.load("2026-12-15")
            assertEquals(0, synced.pending)
            assertEquals(draft.creationId, synced.recipes.single().getString("id"))
            assertEquals(listOf("save_recipe_checked", "save_recipe_checked", "delete_recipe_with_snapshot", "restore_recipe"), requests)
            assertEquals("restored", JSONObject(store.rpc("recipe_edit_snapshot", key)).getString("revision"))
        }
    }

    private suspend fun withStoreDirectory(use: suspend (ContextWrapper) -> Unit) {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(app.cacheDir, UUID.randomUUID().toString())
        val context = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = dir
        }
        try { use(context) }
        finally { dir.deleteRecursively() }
    }

    private fun session(owner: String) =
        """{"user":{"id":"$owner"},"access_token":"fixture","refresh_token":"fixture","expires_in":3600}"""
}
