package app.nutrimetry.android

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONArray
import org.json.JSONObject

class SyncConflictsTest {
    private val day = "2026-12-15"
    private fun id() = UUID.randomUUID().toString()
    private fun op(request: JSONObject) = JSONObject().put("request",request).put("id",request.getString("p_id"))
    @Test fun onlyDependentWritesAreBlockedAndDiscardRequiresReview() {
        val entry = id()
        fun edit(target: String) = op(checkedMutation(id(),"edit_entry","rpc",JSONObject().put("p_id",target)))
        val first = edit(entry).put("failed","PT409")
        val second = edit(entry)
        val third = edit(id())
        val fourth = edit(id()).put("failed","PT409")
        val list = listOf(first,second,third,fourth)
        assertEquals(listOf(third),list.unblocked())
        assertEquals(listOf(first,second),conflictChain(list,first.getJSONObject("request").getString("p_id")))
        first.remove("failed")
        assertEquals(listOf(first,second,third),list.unblocked())
    }

    @Test fun coldCaptureUsesServerIdentityAndKeepsOtherMeasurements() {
        val capture = bodyMutation(null,day,BodyPatch(JSONObject("""{"peso_kg":70}"""),JSONObject.NULL),true,false)!!
        val local = overlayMeasures(emptyList(),listOf(capture),"day=eq.$day").single()
        val edit = bodyMutation(local,day,BodyPatch(JSONObject("""{"peso_kg":71}"""),JSONObject.NULL),false,false)!!
        val server = JSONObject("""{"id":"real","day":"$day","metrics":{"peso_kg":70,"cintura_cm":83},"note":"A","photo_paths":["p"]}""")
        val receipt = JSONObject().put("value",JSONArray().put(server))
        reconcileMeasures(capture,receipt,JSONArray().put(op(edit)))
        assertEquals("eq.real",edit.getJSONObject("p_filter").getString("id"))
        val result = overlayMeasures(listOf(server),listOf(edit),"day=eq.$day").single()
        assertEquals(71,result.getJSONObject("metrics").getInt("peso_kg"))
        assertEquals(83,result.getJSONObject("metrics").getInt("cintura_cm"))
        assertEquals("A",result.getString("note"))
        assertEquals("p",result.getJSONArray("photo_paths").getString(0))
        assertEquals(70,edit.getJSONObject("p_expected").getJSONObject("metrics").getInt("peso_kg"))
    }

    @Test fun dateRevisionFollowsOriginalReceiptAndSurvivesJsonRoundTrip() {
        val first = GoalDraft("override",emptyList(),emptyList(),day)
        first.values[0].fields["kcal"] = "2000"
        val insert = first.request("demo")
        val data = JSONObject()
        projectSettings(data,insert,null)
        val local = JSONObject(data.toString()).getJSONArray("targets").getJSONObject(0)
        val draft = GoalDraft("override",listOf(local),listOf(local),day)
        draft.values[0].fields["kcal"] = "2100"
        val update = draft.request("demo")
        val server = JSONObject("""{"id":"real","day":"$day","kcal":2000,"_revision":"v1"}""")
        val receipt = JSONObject().put("snapshots",JSONObject().put("targets",JSONArray().put(server)))
        reconcileTargets(insert,receipt,JSONArray().put(op(update)))
        val expected = update.getJSONObject("p_body").getJSONObject("p_expected")
        assertEquals("real",expected.getString("id"))
        assertEquals("v1",expected.getString("_revision"))
        assertEquals(2100,update.getJSONObject("p_body").getJSONObject("p_row").getInt("kcal"))
    }
    @Test fun groupAndSeparate() {
        val draft = GoalDraft("new", emptyList(), emptyList(),day)
        draft.linkDays()
        draft.values[1].fields["kcal"] = "2100"
        draft.split(2)
        draft.values[2].fields["kcal"] = "2150"
        val rows = draft.request("demo").getJSONObject("p_body").getJSONArray("p_rows").nutriObjects()
        assertEquals(listOf(2100,2100,2150,2100,2100,2100,2100),rows.map { it.getInt("kcal") })
    }
}
