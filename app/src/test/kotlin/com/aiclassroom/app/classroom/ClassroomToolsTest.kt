package com.aiclassroom.app.classroom

import com.aiclassroom.classroom.domain.ProjectId
import com.aiclassroom.classroom.domain.UnitStatus
import com.aiclassroom.classroom.domain.WorkIntent
import com.aiclassroom.feature.exam.tool.ToolRegistry
import com.aiclassroom.feature.exam.tool.ToolResult
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 对话里的三个课堂工具。
 *
 * 重点验证：
 * 1. 模型能查到本对话的作品（只读）；
 * 2. classroom_propose 只出草案、**不落库**；
 * 3. 只有 classroom_create 才真的建项目。
 */
class ClassroomToolsTest {

    private class Recorder {
        val proposals = mutableListOf<ProposalCard>()
        val created = mutableListOf<CreateWorkRequest>()
        var works: List<WorkSnapshot> = emptyList()

        fun deps(conversationId: String? = "conv-1") = ClassroomToolDeps(
            conversationId = { conversationId },
            conversationName = { "同居一个月" },
            listWorks = { works },
            createWork = { request ->
                created += request
                WorkSnapshot(
                    id = "p-new", title = request.title, typeLabel = request.type.label,
                    oneLiner = request.intent.oneLiner, genre = request.type.label,
                    stage = "CONFIRMED", totalUnits = 0, readyUnits = 0,
                    nextUnitIndex = null, words = 0, targetWords = request.intent.target?.words,
                )
            },
            postProposal = { proposals += it },
        )

        fun registry(conversationId: String? = "conv-1"): ToolRegistry = ToolRegistry().also {
            registerClassroomTools(it, deps(conversationId))
        }
    }

    private fun resultJson(result: ToolResult): JSONObject = when (result) {
        is ToolResult.Ok -> JSONObject(result.contentJson)
        is ToolResult.Error -> error("期望成功，实际失败：" + result.message)
    }

    @Test
    fun `没有作品时查询返回空列表和提示`() = runBlocking {
        val r = Recorder()
        val result = r.registry().dispatch("classroom_status", "{}")
        val json = resultJson(result)
        assertEquals(0, json.getJSONArray("works").length())
        assertTrue("要引导模型去出草案", json.getString("note").contains("classroom_propose"))
    }

    @Test
    fun `有作品时查询返回进度`() = runBlocking {
        val r = Recorder()
        r.works = listOf(
            WorkSnapshot(
                id = "p1", title = "同居一个月", typeLabel = "场景",
                oneLiner = "一段同居生活", genre = "场景", stage = "WRITING",
                totalUnits = 8, readyUnits = 6, nextUnitIndex = 7,
                words = 12_000, targetWords = 300_000,
            ),
        )
        val json = resultJson(r.registry().dispatch("classroom_status", "{}"))
        val work = json.getJSONArray("works").getJSONObject(0)
        assertEquals("同居一个月", work.getString("title"))
        assertEquals(6, work.getInt("unitsDone"))
        assertEquals(8, work.getInt("unitsTotal"))
        assertEquals(75, work.getInt("progress"))
        assertEquals(7, work.getInt("nextUnit"))
        assertEquals(300_000, work.getInt("targetWords"))
        assertFalse(work.getBoolean("finished"))
    }

    @Test
    fun `出草案只显示不落库`() = runBlocking {
        val r = Recorder()
        val args = JSONObject()
            .put("title", "同居一个月")
            .put("type", "场景")
            .put("oneLiner", "一段同居生活的长篇，从拘谨写到放开")
            .put("targetWords", 300_000)
            .put("targetVolumes", 6)
            .put("doneWhen", org.json.JSONArray().put("两人关系从客气走到确定"))
            .put("corePremises", org.json.JSONArray().put("妹妹是雌小鬼性格"))
            .put("avoid", org.json.JSONArray().put("不要写成流水账"))
            .put("questions", org.json.JSONArray().put("要不要 BE？"))
            .put("rawRequest", "写一个同居长篇，30 万字")
            .toString()

        val json = resultJson(r.registry().dispatch("classroom_propose", args))

        assertTrue(json.getBoolean("shown"))
        assertEquals("草案必须挂进对话给用户看", 1, r.proposals.size)
        assertTrue("propose 绝不能落库建项目", r.created.isEmpty())
        val card = r.proposals.single()
        assertEquals("同居一个月", card.title)
        assertTrue(card.render().contains("算写完的标志"))
        assertTrue(json.getString("instruction").contains("不要自己说"))

        // 草案卡片文本要给出明确的确认方式
        assertTrue(card.render().contains("就按这个建"))
        assertTrue(card.render().contains("要不要 BE？"))
    }

    @Test
    fun `出草案缺少一句话说明时报错`() = runBlocking {
        val r = Recorder()
        val result = r.registry().dispatch(
            "classroom_propose",
            JSONObject().put("title", "x").put("type", "场景").toString(),
        )
        val error = result as? ToolResult.Error
        assertTrue("缺少 oneLiner 必须报错", error != null)
        assertTrue(error!!.message.contains("oneLiner"))
        assertTrue(r.proposals.isEmpty())
    }

    @Test
    fun `确认后才创建项目并带上意图`() = runBlocking {
        val r = Recorder()
        val args = JSONObject()
            .put("title", "同居一个月")
            .put("type", "场景")
            .put("oneLiner", "一段同居生活的长篇，从拘谨写到放开")
            .put("targetWords", 300_000)
            .put("doneWhen", org.json.JSONArray().put("关系确定"))
            .put("corePremises", org.json.JSONArray().put("妹妹是雌小鬼性格"))
            .put("rawRequest", "写一个同居长篇")
            .toString()

        val json = resultJson(r.registry().dispatch("classroom_create", args))

        assertTrue(json.getBoolean("ok"))
        assertEquals(1, r.created.size)
        val request = r.created.single()
        assertEquals("同居一个月", request.title)
        assertEquals("一段同居生活的长篇，从拘谨写到放开", request.intent.oneLiner)
        assertEquals(300_000, request.intent.target?.words)
        assertEquals(listOf("关系确定"), request.intent.doneWhen)
    }

    @Test
    fun `没有打开的对话时不能创建`() = runBlocking {
        val r = Recorder()
        val result = r.registry(conversationId = null).dispatch(
            "classroom_create",
            JSONObject()
                .put("title", "x").put("type", "场景")
                .put("oneLiner", "一句话").put("rawRequest", "需求").toString(),
        )
        assertTrue(result is ToolResult.Error)
        assertTrue(r.created.isEmpty())
    }

    @Test
    fun `快照按单元状态算进度与下一节`() {
        val snap = snapshotOf(
            projectId = ProjectId("p1"),
            title = "同居",
            typeLabel = "场景",
            intent = WorkIntent(oneLiner = "同居生活"),
            units = listOf(
                1 to UnitStatus.READY,
                2 to UnitStatus.READY,
                3 to UnitStatus.PLANNED,
                4 to UnitStatus.PLANNED,
            ),
            wordsWritten = 1000,
        )
        assertEquals(2, snap.readyUnits)
        assertEquals(4, snap.totalUnits)
        assertEquals(3, snap.nextUnitIndex)
        assertEquals(50, snap.toJson().getInt("progress"))
    }
}
