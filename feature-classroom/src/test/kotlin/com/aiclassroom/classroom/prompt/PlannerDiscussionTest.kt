package com.aiclassroom.classroom.prompt

import com.aiclassroom.classroom.domain.ProjectType
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 规划必须能看到对话里的讨论结果。
 *
 * 用户的真实用法：先在对话里把世界观、人物、走向聊清楚，
 * 再来课堂说一句「按我们聊的写一本 10 万字的书」。
 * 规划阶段看不到讨论，就只能从那一句话重新发明一套设定。
 */
class PlannerDiscussionTest {

    private fun prompt(discussion: List<String>) = PlannerPrompt.build(
        rawRequest = "按我们聊的写一本 10 万字的书",
        type = ProjectType.NOVEL,
        desiredUnits = 8,
        discussion = discussion,
    )

    @Test
    fun `讨论要点进入规划提示词`() {
        val p = prompt(listOf("主角是民国女医生", "结局她留在小镇"))
        assertTrue(p.contains("[DATA:DISCUSSION]"), "要标明这是讨论区块")
        assertTrue(p.contains("主角是民国女医生"), "讨论内容要真的进请求")
        assertTrue(p.contains("结局她留在小镇"))
    }

    @Test
    fun `明确要求不要推翻已定内容`() {
        val p = prompt(listOf("主角是民国女医生"))
        assertTrue(p.contains("不要改变其中已经确定的人物"), "必须约束模型别重新发明")
        assertTrue(p.contains("以这里为准"), "冲突时讨论优先于一句话需求")
    }

    @Test
    fun `没有讨论时不出现该区块`() {
        val p = prompt(emptyList())
        assertTrue(!p.contains("[DATA:DISCUSSION]"), "空讨论不该留一个空区块")
    }
}
