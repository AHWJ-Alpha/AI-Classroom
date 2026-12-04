package com.aiclassroom.classroom.prompt

import com.aiclassroom.classroom.domain.ProjectType
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 规划器必须被要求输出 ending。
 *
 * 真机现象：讨论里已经说好结局（赢了官司、离开苏州去上海），
 * 但总纲的 ending 字段是空的 —— 因为 schema 里从来没要求模型写它，
 * 解析器却在读、界面也在展示，于是永远拿不到内容。
 */
class PlannerEndingTest {

    private fun prompt() = PlannerPrompt.build(
        rawRequest = "按我们聊的写一本 10 万字的书",
        type = ProjectType.NOVEL,
        desiredUnits = 8,
    )

    @Test
    fun `输出 schema 里包含 ending`() {
        val p = prompt()
        assertTrue(p.contains("\"ending\""), "schema 必须列出 ending，否则模型不会写")
    }

    @Test
    fun `给出 ending 的字数限制`() {
        val p = prompt()
        assertTrue(p.contains("ending 不超过"), "要给出长度上限，避免它写成一整段")
    }
}
