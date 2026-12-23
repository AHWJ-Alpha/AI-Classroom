package com.aiclassroom.classroom.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** 作品意图：一句话说清在写什么，未确认的草案不能拿去规划。 */
class WorkIntentTest {

    private fun sample() = WorkIntent(
        oneLiner = "一段同居生活的长篇，从拘谨写到放开",
        genre = "场景",
        target = IntentTarget(words = 300_000, volumes = 6),
        doneWhen = listOf("两人关系从客气走到确定"),
        corePremises = listOf("妹妹是雌小鬼性格"),
        avoid = listOf("不要写成流水账"),
        stage = IntentStage.CONFIRMED,
        confirmedAt = 1_000L,
        updatedAt = 1_000L,
    )

    @Test
    fun `确认过的意图才可用于规划`() {
        assertTrue(sample().usableForPlanning)
        assertFalse(sample().copy(confirmedAt = null).usableForPlanning, "草案没确认就不能进规划")
        assertFalse(sample().copy(oneLiner = "  ").usableForPlanning, "没有一句话说明也不可用")
    }

    @Test
    fun `给规划器的描述包含意图的全部要点`() {
        val text = sample().forPlanner()
        assertTrue(text.contains("一段同居生活的长篇"), text)
        assertTrue(text.contains("300000 字"), text)
        assertTrue(text.contains("6 卷"), text)
        assertTrue(text.contains("必须保持的设定"), text)
        assertTrue(text.contains("妹妹是雌小鬼性格"), text)
        assertTrue(text.contains("算写完的标志"), text)
        assertTrue(text.contains("明确不要写"), text)
        assertTrue(text.contains("不要写成流水账"), text)
    }

    @Test
    fun `空意图没有可展示的内容`() {
        assertTrue(WorkIntent().isEmpty)
        assertTrue(WorkIntent().brief().isBlank())
        assertFalse(sample().isEmpty)
        assertEquals("一段同居生活的长篇，从拘谨写到放开", sample().brief())
    }

    @Test
    fun `目标体量三项都可空`() {
        assertTrue(IntentTarget().isEmpty)
        assertTrue(IntentTarget(words = 1000).isEmpty.not())
    }

    @Test
    fun `默认阶段是讨论中`() {
        assertEquals(IntentStage.DISCUSSING, WorkIntent().stage)
        assertEquals(IntentStage.CONFIRMED, sample().stage)
    }
}
