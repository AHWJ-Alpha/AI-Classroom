package com.aiclassroom.classroom.exec

import com.aiclassroom.classroom.commit.InMemoryStore
import com.aiclassroom.classroom.content.TextCount
import com.aiclassroom.classroom.domain.*
import com.aiclassroom.classroom.gateway.*
import com.aiclassroom.classroom.repository.DraftStore
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * 长篇场景「写超了就永久卡住」的回归测试。
 *
 * 真机现场（vivo，project 6d9dbafe / unit 50216196）：
 * 单节目标 1875 字、上限 2250，模型两段写了 2364 字，两段都声明 `finished=false`。
 * 旧代码在 `totalChars > acceptMax` 时直接 NeedsAttention，而该分支不重置草稿、
 * resume 又复用同一 candidateId —— 条件永久成立，下次点「继续」一次模型都不调。
 */
class SceneContinuationOverflowTest {

    private var now = 1_000L
    private val projectId = ProjectId("p1")
    private val unitId = UnitId("u1")
    private val runId = RunId("r1")
    private val owner = "worker-a"

    private class FakeGateway(vararg bodies: Any) : ModelGateway {
        private val queue = ArrayDeque(bodies.toList())
        var calls = 0
        override suspend fun complete(request: ModelRequest): ModelCallResult {
            calls++
            return when (val next = queue.removeFirstOrNull()) {
                null -> error("脚本用完了：第 $calls 次调用")
                is ModelCallError -> ModelCallResult("", null, null, false, null, null, next, null)
                else -> ModelCallResult(next as String, "m", FinishReason.Stop, true, null, null, null, null)
            }
        }
    }

    /** 一段指定字数的正文，可控制 finished。 */
    private fun segment(tag: String, chars: Int, finished: Boolean): String {
        val text = tag + "她".repeat(chars)
        return "{\"blocks\":[{\"id\":\"b1\",\"type\":\"narration\",\"text\":\"$text\"}]," +
            "\"events\":[],\"unresolvedItems\":[],\"finished\":$finished}"
    }

    private fun setup(): Pair<InMemoryStore, DraftStore> {
        val s = InMemoryStore()
        s.createProject(
            ClassroomProject(
                id = projectId, title = "t", type = ProjectType.SCENE,
                lifecycle = ProjectLifecycle.ACTIVE, createdAt = now, updatedAt = now,
            ),
        )
        s.upsertUnit(
            ClassroomUnit(
                id = unitId, projectId = projectId, index = 1, type = ProjectType.SCENE,
                chapter = "第 1 段", goal = "目标", dependsOn = emptyList(),
                requiredCharacters = emptyList(), completionCriteria = listOf("完成"),
                inputStateVersion = 0, status = UnitStatus.PLANNED,
            ),
        )
        s.saveRun(
            GenerationRun(
                id = runId, projectId = projectId, specVersion = 1, outlineVersion = 1,
                phase = RunPhase.GENERATING, status = RunStatus.QUEUED,
                totalUnits = 1, startedAt = now, updatedAt = now,
            ),
        )
        RunLease.acquireForProject(s, projectId, runId, owner, 60_000, { now })
        return s to DraftStore(s) { now }
    }

    private fun request(plan: LengthPlan.Ok, store: InMemoryStore) = SceneContinuation.Request(
        projectId = projectId,
        unit = store.unit(unitId)!!,
        spec = ProjectSpec(
            projectId = projectId, version = 1, rawRequest = "写10000-15000字", topic = "同居",
            goals = listOf("x"), audience = "自己", language = "zh", style = "细腻",
            expectedLength = "10000-15000字", unitCount = 8,
            runMode = RunMode.CONFIRM_OUTLINE, reviewPolicy = ReviewPolicy.STANDARD,
            hardConstraints = emptyList(), authorRules = emptyList(), publicWorld = "",
            createdAt = now,
        ),
        outlineSummary = "同居", timeRange = "第 1-2 天",
        characters = listOf(
            CharacterProfile(
                id = CharacterId("pc-a"), projectId = projectId, name = "她", identity = "借住者",
                corePersonality = "谨慎", values = "尊重", thinkingStyle = "细致",
                speechStyle = "简短", behaviorRules = emptyList(),
            ),
        ),
        plan = plan, inputVersion = "v1", candidateId = "c1", expectedCandidateVersion = 0,
        runId = runId, owner = owner, fencingToken = store.run(runId)!!.fencingToken,
        policy = ModelPolicyResolver.resolve("p", "https://x.invalid", listOf("m"), temperature = 0.3),
    )

    /** 真机参数：整部 10000-15000 字 / 8 节 → 单节 1875，acceptMax 2250。 */
    private fun devicePlan(): LengthPlan.Ok =
        assertIs<LengthPlan.Ok>(LengthPlan.parse("写10000-15000字", ProjectType.SCENE, 8))

    @Test
    fun `超上限且未 finished 时强制收束而不是直接判死`() = runBlocking {
        val plan = devicePlan()
        assertEquals(1875, plan.unitTarget)
        assertEquals(2250, TextCount.acceptMax(plan.unitTarget))

        val (store, drafts) = setup()
        // 第一段 1500 字未收尾 → 第二段再来 1500 字，总数 3000 > 2250。
        // 旧代码在这里直接 NeedsAttention；新代码会再发一次「收尾」调用。
        val gw = FakeGateway(
            segment("第一段", 1490, false),
            segment("第二段", 1490, false),
            segment("收尾", 100, true),
        )
        val result = SceneContinuation(gw, store, drafts) { now }.run(request(plan, store))

        val assembled = assertIs<SceneContinuation.Result.Assembled>(result)
        assertTrue(assembled.chars >= TextCount.acceptMin(plan.unitTarget), "收束后必须够下限")
        assertEquals(3, gw.calls, "超上限后应该多一次强制收束调用")
    }

    @Test
    fun `强制收束也失败时才放弃并换候选，不会永久锁死`() = runBlocking {
        val plan = devicePlan()
        val (store, drafts) = setup()
        val gw = FakeGateway(
            segment("第一段", 1490, false),
            segment("第二段", 1490, false),
            segment("收尾仍不收", 100, false),
        )
        val first = SceneContinuation(gw, store, drafts) { now }.run(request(plan, store))
        assertIs<SceneContinuation.Result.NeedsAttention>(first)

        val draft = drafts.current(projectId, unitId)!!
        assertEquals(DraftPhase.INVALIDATED, draft.phase, "失败后必须作废候选，否则下次原样命中")

        // 下一次进来应换新候选重新开始，而不是零调用直接失败。
        val gw2 = FakeGateway(segment("新候选", 1800, true))
        val second = SceneContinuation(gw2, store, drafts) { now }.run(
            request(plan, store).copy(candidateId = "c2"),
        )
        assertTrue(gw2.calls > 0, "作废后必须真的重新调用模型")
        assertIs<SceneContinuation.Result.Assembled>(second)
    }

    @Test
    fun `达到分段或纠正上限时作废候选而不是留下死草稿`() = runBlocking {
        val plan = devicePlan()
        val (store, drafts) = setup()
        // 连续三次给出不完整 JSON → failStreak 到 3
        val gw = FakeGateway("不是 JSON", "不是 JSON", "不是 JSON")
        val result = SceneContinuation(gw, store, drafts) { now }.run(request(plan, store))
        assertIs<SceneContinuation.Result.NeedsAttention>(result)
        assertEquals(
            DraftPhase.INVALIDATED,
            drafts.current(projectId, unitId)!!.phase,
            "纠正上限也必须作废候选，否则这一节对该项目永久不可写",
        )
    }

    @Test
    fun `正常写够且声明 finished 时直接组装不浪费调用`() = runBlocking {
        val plan = devicePlan()
        val (store, drafts) = setup()
        val gw = FakeGateway(segment("一次写完", 1800, true))
        val result = SceneContinuation(gw, store, drafts) { now }.run(request(plan, store))
        assertIs<SceneContinuation.Result.Assembled>(result)
        assertEquals(1, gw.calls)
    }
}
