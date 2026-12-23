package com.aiclassroom.app.util

import com.aiclassroom.app.model.ConversationChapter
import com.aiclassroom.app.model.MemoryCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 思维导图：章节与记忆卡同图，且卡片连到所属章节与相似节点。 */
class MindMapTest {

    private fun chapter(start: Int, end: Int, title: String = "章节$start") =
        ConversationChapter(title, "摘要$start", start, end)

    private fun card(id: String, title: String, summary: String, end: Int, type: String = "narrative") =
        MemoryCard(
            title = title, summary = summary, keywords = emptyList(), type = type,
            priority = 2, startIndex = end, endIndex = end, factId = id,
        )

    @Test
    fun 章节和记忆卡都变成导图节点() {
        val nodes = memoryMindNodes(
            chapters = listOf(chapter(0, 11), chapter(12, 23)),
            cards = listOf(card("c1", "钥匙", "钥匙藏在阁楼", 15)),
        )
        assertEquals(3, nodes.size)
        assertEquals(listOf("chapter", "chapter", "card"), nodes.map { it.kind })
        val cardNode = nodes.last()
        assertEquals("钥匙", cardNode.title)
        assertEquals(15, cardNode.startIndex)
        assertEquals("narrative", cardNode.typeLabel)
    }

    @Test
    fun 导图节点数量有上限且保留最新章节() {
        val chapters = (0 until 20).map { chapter(it * 10, it * 10 + 9) }
        val cards = (0 until 20).map { card("c$it", "事实$it", "内容$it", it) }
        val nodes = memoryMindNodes(chapters, cards)
        assertEquals(12 + 8, nodes.size)
        // 保留最近 12 章（从第 8 章开始），最近 8 张卡由调用方排序后传入
        assertEquals("章节80", nodes.first().title)
    }

    @Test
    fun 记忆卡连到覆盖它的章节() {
        val nodes = memoryMindNodes(
            chapters = listOf(chapter(0, 11), chapter(12, 23)),
            cards = listOf(card("c1", "钥匙", "钥匙藏在阁楼", 15)),
        )
        val links = buildMindLinks(nodes)
        val cardIndex = nodes.indexOfFirst { it.kind == "card" }
        assertTrue("卡片应连到所属章节", links.any { it.from == 1 && it.to == cardIndex || it.from == cardIndex && it.to == 1 })
        assertTrue("相邻章节应相连", links.any { (it.from == 0 && it.to == 1) || (it.from == 1 && it.to == 0) })
        assertTrue("不能自连", links.none { it.from == it.to })
    }

    @Test
    fun 相似记忆卡之间会连线() {
        val nodes = memoryMindNodes(
            chapters = listOf(chapter(0, 11)),
            cards = listOf(
                card("c1", "钥匙", "钥匙藏在阁楼第三个抽屉", 5),
                card("c2", "抽屉", "钥匙藏在阁楼第三个抽屉里", 6),
            ),
        )
        val links = buildMindLinks(nodes)
        val a = nodes.indexOfFirst { it.kind == "card" && it.title == "钥匙" }
        val b = nodes.indexOfFirst { it.kind == "card" && it.title == "抽屉" }
        assertTrue("相似卡片之间应连线", links.any { (it.from == a && it.to == b) || (it.from == b && it.to == a) })
    }

    @Test
    fun 只有一个节点时没有连线() {
        val nodes = memoryMindNodes(chapters = listOf(chapter(0, 11)), cards = emptyList())
        assertTrue(buildMindLinks(nodes).isEmpty())
        assertTrue(buildMindLinks(emptyList()).isEmpty())
    }
}
