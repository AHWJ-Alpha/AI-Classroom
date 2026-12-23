package com.aiclassroom.classroom.store

import com.aiclassroom.classroom.domain.*
import com.aiclassroom.classroom.json.asObject
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 作品意图的落库与迁移。
 *
 * 必须保证两件事：
 * 1. 新写的项目能把意图读回来（一字不差）；
 * 2. 旧存档没有 intent 字段时能正常打开，读成空意图而不是崩掉。
 */
class WorkIntentStoreTest {

    private val now = 1_700_000_000_000L

    private fun tempDir(): File = Files.createTempDirectory("work-intent").toFile()

    private fun sampleProject(intent: WorkIntent) = ClassroomProject(
        id = ProjectId("p1"), title = "同居一个月", type = ProjectType.SCENE,
        lifecycle = ProjectLifecycle.ACTIVE, createdAt = now, updatedAt = now,
        intent = intent,
    )

    private val sampleIntent = WorkIntent(
        oneLiner = "一段同居生活的长篇，从拘谨写到放开",
        genre = "场景",
        target = IntentTarget(words = 300_000, volumes = 6),
        doneWhen = listOf("两人关系从客气走到确定", "所有伏笔回收"),
        corePremises = listOf("妹妹是雌小鬼性格"),
        avoid = listOf("不要写成流水账"),
        stage = IntentStage.CONFIRMED,
        confirmedAt = now,
        updatedAt = now,
    )

    @Test
    fun `意图能完整落盘并读回`() {
        val dir = tempDir()
        val first = FileClassroomStore(dir)
        first.createProject(sampleProject(sampleIntent))

        val reopened = FileClassroomStore(dir)
        val restored = reopened.project(ProjectId("p1"))!!.intent

        assertEquals(sampleIntent.oneLiner, restored.oneLiner)
        assertEquals(sampleIntent.genre, restored.genre)
        assertEquals(sampleIntent.target, restored.target)
        assertEquals(sampleIntent.doneWhen, restored.doneWhen)
        assertEquals(sampleIntent.corePremises, restored.corePremises)
        assertEquals(sampleIntent.avoid, restored.avoid)
        assertEquals(sampleIntent.stage, restored.stage)
        assertEquals(sampleIntent.confirmedAt, restored.confirmedAt)
    }

    @Test
    fun `更新意图后重新打开仍是新的`() {
        val dir = tempDir()
        val store = FileClassroomStore(dir)
        store.createProject(sampleProject(WorkIntent()))
        store.transaction {
            val project = store.project(ProjectId("p1"))!!
            store.updateProject(project.copy(intent = sampleIntent))
        }

        val reopened = FileClassroomStore(dir)
        val restored = reopened.project(ProjectId("p1"))!!.intent
        assertTrue(restored.usableForPlanning)
        assertEquals(6, restored.target?.volumes)
    }

    @Test
    fun `旧存档没有 intent 字段时读成空意图`() {
        val dir = tempDir()
        val legacy = sampleProject(WorkIntent())
        val json = StoreCodec.project(legacy)
        // 模拟旧存档：把 intent 字段去掉
        val obj = json.asObject().toMutableMap()
        obj.remove("intent")
        val old = StoreCodec.project(com.aiclassroom.classroom.json.Json.Obj(obj))

        assertNotNull(old)
        assertEquals("", old.intent.oneLiner)
        assertEquals(IntentStage.DISCUSSING, old.intent.stage)
        assertNull(old.intent.confirmedAt)
        assertTrue(old.intent.isEmpty)
    }

    @Test
    fun `空意图不写进存档以保持旧格式干净`() {
        val json = StoreCodec.project(sampleProject(WorkIntent()))
        val obj = json.asObject()
        assertTrue(
            obj["intent"] is com.aiclassroom.classroom.json.Json.Null ||
                obj["intent"] == null,
            "空意图不该写成对象",
        )
    }

    @Test
    fun `意图里的空目标体量读回是 null`() {
        val intent = WorkIntent(oneLiner = "只有一句话", target = null)
        val restored = StoreCodec.intent(StoreCodec.intent(intent))
        assertNull(restored.target)
        assertEquals("只有一句话", restored.oneLiner)
    }
}
