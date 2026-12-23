package com.aiclassroom.app.classroom

import com.aiclassroom.app.model.ChatMessage
import com.aiclassroom.app.model.Classroom
import com.aiclassroom.app.model.ClassroomConfig
import com.aiclassroom.app.model.MemoryCard
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 规划前的讨论摘要。
 *
 * 用户的真实流程：先在对话里聊清楚设定，再来课堂说一句「按我们聊的写」。
 * 而记忆卡片是后台异步生成的 —— 规划跑得快时还没出来。
 */
class DiscussionDigestTest {

    private fun room(messages: List<ChatMessage>, cards: List<MemoryCard> = emptyList()) =
        Classroom(
            name = "测试",
            topic = "小说",
            messages = messages.toMutableList(),
            branches = mutableListOf(),
            memories = mutableListOf(),
            corePremises = mutableListOf(),
            memoryCards = cards.toMutableList(),
            chapters = mutableListOf(),
            files = mutableListOf(),
            config = ClassroomConfig(),
        )

    private fun card(title: String, summary: String) = MemoryCard(
        title = title, summary = summary, keywords = emptyList(), type = "narrative",
        priority = 3, startIndex = 0, endIndex = 1,
    )

    @Test
    fun 卡片够多时直接用卡片不调模型() = runBlocking {
        val cards = (1..8).map { card("要点" + it, "内容" + it) }
        var called = false
        val source = room(listOf(ChatMessage("user", "聊了很久")), cards).apply {
            // 这些消息已经整理过了，才允许直接用卡片。
            memoryProcessedCount = 1
        }
        val points = DiscussionDigest.build(source, 0) { _, _ ->
            called = true
            null
        }
        assertTrue("卡片够用就不该再调模型", !called)
        assertTrue(points.size >= 6)
    }

    @Test
    fun 有未整理的新消息时即使卡片很多也要整理新内容() = runBlocking {
        val cards = (1..8).map { card("旧要点" + it, "旧内容" + it) }
        var called = false
        // memoryProcessedCount = 0，消息有 2 条 —— 说明还有没整理的新讨论。
        val source = room(
            listOf(ChatMessage("user", "新设定：主角改成女医生"), ChatMessage("assistant", "好")),
            cards,
        )
        val points = DiscussionDigest.build(source, 0) { _, _ ->
            called = true
            "- 主角改成女医生"
        }
        assertTrue("有新消息就必须整理，不能只看旧卡片", called)
        assertEquals(listOf("主角改成女医生"), points)
    }

    @Test
    fun 卡片不够时现场摘要() = runBlocking {
        val messages = listOf(
            ChatMessage("user", "我想写一本民国背景的小说"),
            ChatMessage("assistant", "好，主角设定成女医生怎么样"),
        )
        var called = false
        val points = DiscussionDigest.build(room(messages), 0) { _, _ ->
            called = true
            "- 主角是民国女医生\n- 结局留在小镇"
        }
        assertTrue("卡片不够就该调模型做摘要", called)
        assertEquals(listOf("主角是民国女医生", "结局留在小镇"), points)
    }

    @Test
    fun 模型返回解释文字时只取要点行() = runBlocking {
        val messages = listOf(ChatMessage("user", "聊聊设定"))
        val points = DiscussionDigest.build(room(messages), 0) { _, _ ->
            "好的，我提取如下：\n- 主角是女医生\n\n以上是全部要点。\n- 结局留在小镇"
        }
        // 解释文字不能被当成设定喂给规划器。
        assertEquals(listOf("主角是女医生", "结局留在小镇"), points)
    }

    @Test
    fun 模型失败时返回空而不是抛异常() = runBlocking {
        val messages = listOf(ChatMessage("user", "聊聊"))
        val points = DiscussionDigest.build(room(messages), 0) { _, _ -> null }
        assertTrue(points.isEmpty())
    }

    @Test
    fun 空对话直接返回空() = runBlocking {
        val points = DiscussionDigest.build(room(emptyList()), 0) { _, _ -> "- 不该被调用" }
        assertTrue(points.isEmpty())
    }
}
