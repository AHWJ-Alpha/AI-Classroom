package com.aiclassroom.classroom.exec

import com.aiclassroom.classroom.commit.InMemoryStore
import com.aiclassroom.classroom.domain.*
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * 单节生成的回归测试。
 *
 * 真机现场：点一次「生成这一节」，某一节失败后引擎会**无限重选同一节**，
 * 每轮跑一次完整生成（2~4 次模型调用），直到撞上 maxUnitsPerRun(200)。
 * 事件表里留下过「超过单次任务的单元上限 200」。
 *
 * 根因：`onlyUnitId` 分支直接读 `units` 而不是过滤过 skipped 的 `candidates`。
 */
class SingleUnitRunTest {

    private val now = 1_700_000_000_000L
    private val projectId = ProjectId("p1")
    private val runId = RunId("r1")

    private class RecordingRunner(
        private val outcomes: Map<String, UnitOutcome>,
        private val store: InMemoryStore,
    ) : UnitRunner {
        val executed = mutableListOf<String>()
        override suspend fun execute(projectId: ProjectId, unitId: UnitId, runId: RunId): UnitOutcome {
            executed += unitId.value
            val outcome = outcomes[unitId.value] ?: error("没有为 " + unitId.value + " 准备结果")
            if (outcome is UnitOutcome.Committed) {
                store.upsertUnit(store.unit(unitId)!!.copy(status = UnitStatus.READY))
            }
            return outcome
        }
    }

    private fun unit(id: String, index: Int, dependsOn: List<String> = emptyList()) = ClassroomUnit(
        id = UnitId(id), projectId = projectId, index = index, type = ProjectType.SCENE,
        chapter = "第 " + index + " 段", goal = "目标", dependsOn = dependsOn.map(::UnitId),
        requiredCharacters = emptyList(), completionCriteria = listOf("done"),
        inputStateVersion = 0, status = UnitStatus.PLANNED,
    )

    private fun storeWith(vararg units: ClassroomUnit): InMemoryStore {
        val store = InMemoryStore()
        store.createProject(
            ClassroomProject(
                id = projectId, title = "测试", type = ProjectType.SCENE,
                lifecycle = ProjectLifecycle.ACTIVE, createdAt = now, updatedAt = now,
            ),
        )
        store.saveRun(
            GenerationRun(
                id = runId, projectId = projectId, specVersion = 1, outlineVersion = 1,
                phase = RunPhase.GENERATING, status = RunStatus.RUNNING,
                totalUnits = units.size, startedAt = now, updatedAt = now,
            ),
        )
        units.forEach { store.upsertUnit(it) }
        return store
    }

    private val alwaysGo = object : RunControl {
        override fun shouldContinue() = true
    }

    @Test
    fun `单节失败后不再重试同一节`() = runBlocking {
        val store = storeWith(unit("u1", 1), unit("u2", 2, listOf("u1")))
        val runner = RecordingRunner(mapOf("u1" to UnitOutcome.NeedsAttention("篇幅超出目标")), store)

        val outcome = RunEngine(
            store, runner, alwaysGo, { now },
            owner = null, fenceToken = null, onlyUnitId = UnitId("u1"),
        ).run(projectId, runId)

        assertEquals(listOf("u1"), runner.executed, "失败过的单节不该被反复重选：真机上会重试到 200 次")
        assertTrue(outcome !is RunOutcome.Stalled || !outcome.reason.contains("200"))
    }

    @Test
    fun `单节成功后就收尾，不顺手把后面的节也写掉`() = runBlocking {
        val store = storeWith(unit("u1", 1), unit("u2", 2, listOf("u1")))
        val runner = RecordingRunner(
            mapOf(
                "u1" to UnitOutcome.Committed(
                    RevisionId("rev-u1"),
                    Checkpoint(
                        runId = runId, unitId = UnitId("u1"), revisionId = RevisionId("rev-u1"),
                        workVersion = 1, stateVersion = 0, outlineVersion = 1,
                        committedAt = now, checksum = "c", idempotencyKey = "k",
                    ),
                ),
            ),
            store,
        )

        RunEngine(
            store, runner, alwaysGo, { now },
            owner = null, fenceToken = null, onlyUnitId = UnitId("u1"),
        ).run(projectId, runId)

        assertEquals(listOf("u1"), runner.executed, "单节模式不该连带生成别的节")
    }

    @Test
    fun `单节已经 READY 时直接跳过`() = runBlocking {
        val store = storeWith(unit("u1", 1).copy(status = UnitStatus.READY))
        val runner = RecordingRunner(emptyMap(), store)

        RunEngine(
            store, runner, alwaysGo, { now },
            owner = null, fenceToken = null, onlyUnitId = UnitId("u1"),
        ).run(projectId, runId)

        assertTrue(runner.executed.isEmpty())
    }

    @Test
    fun `停滞说明里要带出被跳过单元的具体原因`() = runBlocking {
        // u2 依赖 u1；u1 失败被跳过 → u2 永远无法开始 → Stalled。
        // 旧文案只说「还有 1 个单元无法开始（依赖未完成）」，用户不知道 u1 为什么失败。
        val store = storeWith(unit("u1", 1), unit("u2", 2, listOf("u1")))
        val runner = RecordingRunner(mapOf("u1" to UnitOutcome.NeedsAttention("状态提取输出无法解析")), store)

        val outcome = RunEngine(store, runner, alwaysGo, { now }).run(projectId, runId)

        val stalled = assertIs<RunOutcome.Stalled>(outcome)
        assertTrue(stalled.reason.contains("状态提取输出无法解析"), "必须带出真实原因：" + stalled.reason)
        assertTrue(stalled.reason.contains("第 1 节"), "必须指出是哪一节：" + stalled.reason)
    }
}

/** 开跑重置不该抹掉 DRAFT_READY 的进度。 */
class DraftReadySelectionTest {

    private val projectId = ProjectId("p1")
    private val now = 1_700_000_000_000L

    private fun unit(id: String, index: Int, status: UnitStatus, dependsOn: List<String> = emptyList()) =
        ClassroomUnit(
            id = UnitId(id), projectId = projectId, index = index, type = ProjectType.SCENE,
            chapter = "第 " + index + " 段", goal = "目标", dependsOn = dependsOn.map(::UnitId),
            requiredCharacters = emptyList(), completionCriteria = listOf("done"),
            inputStateVersion = 0, status = status,
        )

    @Test
    fun `DRAFT_READY 的单元能被选中继续`() {
        val units = listOf(
            unit("u1", 1, UnitStatus.READY),
            unit("u2", 2, UnitStatus.DRAFT_READY, listOf("u1")),
        )
        assertEquals(UnitId("u2"), UnitExecutor.nextReadyUnit(units)?.id)
    }

    @Test
    fun `DRAFT_READY 依赖未满足时仍不选`() {
        val units = listOf(
            unit("u1", 1, UnitStatus.PLANNED),
            unit("u2", 2, UnitStatus.DRAFT_READY, listOf("u1")),
        )
        assertEquals(UnitId("u1"), UnitExecutor.nextReadyUnit(units)?.id)
    }

    @Test
    fun `PLANNED 与 STALE 仍然可选`() {
        val units = listOf(unit("u1", 1, UnitStatus.STALE))
        assertEquals(UnitId("u1"), UnitExecutor.nextReadyUnit(units)?.id)
    }

    @Test
    fun `全部 READY 时返回 null`() {
        val units = listOf(unit("u1", 1, UnitStatus.READY), unit("u2", 2, UnitStatus.READY))
        assertEquals(null, UnitExecutor.nextReadyUnit(units))
    }
}
