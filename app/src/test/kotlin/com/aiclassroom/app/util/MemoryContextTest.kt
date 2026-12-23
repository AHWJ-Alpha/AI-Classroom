package com.aiclassroom.app.util

import com.aiclassroom.app.model.ChatMessage
import com.aiclassroom.app.model.Classroom
import com.aiclassroom.app.model.ClassroomConfig
import com.aiclassroom.app.model.ConversationChapter
import com.aiclassroom.app.model.MemoryCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 记忆压缩 / 历史事件模糊检索。
 *
 * 目标：
 * 1. 把已压缩的章节索引、常驻前提喂给模型（之前 11-18 之后被删掉了）；
 * 2. 按当前对话模糊检索最近窗口以外的历史事件；
 * 3. 检索多少条由当前上下文剩余的预算决定。
 */
class MemoryContextTest {

    private fun room(
        messages: List<ChatMessage> = emptyList(),
        cards: List<MemoryCard> = emptyList(),
        chapters: List<ConversationChapter> = emptyList(),
        premises: List<String> = emptyList(),
        config: ClassroomConfig = ClassroomConfig(),
    ) = Classroom(
        name = "测试",
        topic = "小说",
        messages = messages.toMutableList(),
        branches = mutableListOf(),
        memories = mutableListOf(),
        corePremises = premises.toMutableList(),
        memoryCards = cards.toMutableList(),
        chapters = chapters.toMutableList(),
        files = mutableListOf(),
        config = config,
    )

    private fun card(id: String, title: String, summary: String, end: Int = 1, visibility: String = "public") =
        MemoryCard(
            title = title, summary = summary, keywords = emptyList(), type = "narrative",
            priority = 3, startIndex = 0, endIndex = end, visibility = visibility, factId = id,
        )

    @Test
    fun 模糊相似度能命中换了说法的历史事件() {
        assertTrue(fuzzyHistoryScore("钥匙在哪", "钥匙藏在阁楼") > 0f)
        assertEquals(0f, fuzzyHistoryScore("今天天气怎么样", "钥匙藏在阁楼"), 0.0001f)
    }

    @Test
    fun 上下文越长留给历史的预算越少且有下限() {
        assertTrue(MemoryBudget.forRecent(0) > MemoryBudget.forRecent(8000))
        assertTrue(MemoryBudget.forRecent(8000) > MemoryBudget.forRecent(16000))
        assertEquals(MemoryBudget.MIN_CHARS, MemoryBudget.forRecent(10_000_000))
        assertEquals(MemoryBudget.MAX_CHARS, MemoryBudget.forRecent(0))
    }

    @Test
    fun 历史压缩包含常驻前提和章节索引() {
        val messages = (0 until 40).map { ChatMessage("user", "消息$it") }
        val chapters = listOf(
            ConversationChapter("第一章", "两人初次见面", 0, 11),
            ConversationChapter("第二章", "一起做饭", 12, 23),
        )
        val source = room(messages, chapters = chapters, premises = listOf("主角怕黑"))
        val digest = buildMemoryDigest(
            room = source,
            visible = messages,
            recentCount = 32,
            query = "他们第一次见面做什么",
            viewers = null,
            budgetChars = MemoryBudget.forRecent(0),
        )
        assertTrue(digest.premises.contains("主角怕黑"))
        assertEquals(listOf("第一章", "第二章"), digest.chapters.map { it.title })
        assertTrue(
            "premises=" + digest.premises + " chapters=" + digest.chapters.size +
                " events=" + digest.events.size + " budget=" + digest.budgetChars +
                " render=" + digest.render(),
            digest.render().contains("长期前提"),
        )
        assertTrue(digest.render().contains("章节索引"))
    }

    @Test
    fun 角色视角不注入作者前提与章节() {
        val messages = (0 until 40).map { ChatMessage("user", "消息$it", audience = listOf("B")) }
        val source = room(
            messages,
            chapters = listOf(ConversationChapter("秘密章", "作者才知道的事", 0, 11)),
            premises = listOf("作者私密前提"),
        )
        val digest = buildMemoryDigest(
            room = source,
            visible = messages,
            recentCount = 32,
            query = "秘密",
            viewers = setOf("B"),
            budgetChars = MemoryBudget.MAX_CHARS,
        )
        assertTrue(digest.premises.isEmpty())
        assertTrue(digest.chapters.isEmpty())
        assertFalse(digest.render().contains("作者私密前提"))
    }

    @Test
    fun 按当前对话模糊检索最近窗口以外的历史事件() {
        val messages = mutableListOf(ChatMessage("user", "钥匙藏在阁楼第三个抽屉"))
        repeat(34) { messages += ChatMessage("user", "无关的日常闲聊$it") }
        messages += ChatMessage("user", "钥匙在哪来着")
        val source = room(messages)
        val digest = buildMemoryDigest(
            room = source,
            visible = messages,
            recentCount = RECENT_MESSAGE_CONTEXT_LIMIT,
            query = retrievalQuery(messages.takeLast(4)),
            viewers = null,
            budgetChars = MemoryBudget.forRecent(1000),
        )
        assertTrue(
            "必须能模糊命中早期的钥匙事件；events=" + digest.events.size +
                " budget=" + digest.budgetChars + " used=" + digest.usedChars +
                " fuzzy=" + fuzzyHistoryScore(retrievalQuery(messages.takeLast(4)), "钥匙藏在阁楼第三个抽屉"),
            digest.events.any { it.summary.contains("钥匙藏在阁楼") },
        )
        assertTrue(digest.render().contains("相关历史事件"))
        // 最近窗口里的内容不应该被当历史事件再塞一遍
        assertTrue(digest.events.none { it.summary.contains("无关的日常闲聊33") })
    }

    @Test
    fun 检索多少条按预算决定() {
        val messages = mutableListOf<ChatMessage>()
        repeat(60) { messages += ChatMessage("user", "钥匙事件 $it：钥匙藏在第 ${it} 个抽屉") }
        messages += ChatMessage("user", "钥匙在哪里")
        val source = room(messages)
        val query = retrievalQuery(messages.takeLast(4))
        val big = buildMemoryDigest(
            room = source, visible = messages, recentCount = 32, query = query,
            viewers = null, budgetChars = MemoryBudget.MAX_CHARS,
        )
        val small = buildMemoryDigest(
            room = source, visible = messages, recentCount = 32, query = query,
            viewers = null, budgetChars = 200,
        )
        assertTrue("预算越大能塞的历史事件越多", big.events.size > small.events.size)
        assertTrue(small.events.size < MemoryBudget.MAX_EVENTS)
    }

    @Test
    fun 提示词里能看到压缩历史和不重复的普通记忆卡() {
        val messages = mutableListOf(ChatMessage("user", "钥匙藏在阁楼第三个抽屉"))
        repeat(34) { messages += ChatMessage("user", "闲聊$it") }
        messages += ChatMessage("user", "钥匙在哪")
        val source = room(
            messages,
            chapters = listOf(ConversationChapter("第一章", "钥匙埋在土里", 0, 11)),
            premises = listOf("主角怕黑"),
        )
        val prompt = promptMessagesForRoom(source, messages).joinToString("\n") { it.text }
        assertTrue(prompt.contains("长期前提"))
        assertTrue(prompt.contains("第一章"))
        assertTrue(prompt.contains("钥匙藏在阁楼第三个抽屉"))
        assertTrue(prompt.contains("相关历史事件"))
    }

    @Test
    fun 常驻前提合并不重复且有上限() {
        val existing = listOf("主角怕黑", "故事发生在冬天")
        val merged = mergeCorePremises(existing, listOf("主角怕黑", " 故事发生在冬天 ", "女主是医生"))
        assertEquals(listOf("主角怕黑", "故事发生在冬天", "女主是医生"), merged)
        val many = (1..30).map { "前提$it" }
        assertEquals(CORE_PREMISE_LIMIT, mergeCorePremises(many, emptyList()).size)
    }

    @Test
    fun 解析记忆包时保留常驻前提() {
        val raw = """{"corePremises":["主角怕黑","故事发生在冬天"],"cards":[]}"""
        val pack = parseLearningMemoryPack(raw, 0, 3)
        assertEquals(listOf("主角怕黑", "故事发生在冬天"), pack?.corePremises)
    }

    @Test
    fun 记忆页的角色视角只展示可见的章节() {
        val messages = listOf(
            ChatMessage("user", "A 的私聊 SECRET", audience = listOf("A.md")),
            ChatMessage("user", "B 能看到的消息", audience = listOf("B.md")),
            ChatMessage("user", "又一条 B 能看到的消息", audience = listOf("B.md")),
            ChatMessage("user", "最后一条 B 能看到的消息", audience = listOf("B.md")),
        )
        val source = room(
            messages,
            config = ClassroomConfig(activeCharacterId = "B.md"),
        )
        val chapters = listOf(
            ConversationChapter("含隐藏消息的章节", "SECRET 摘要", 0, 3),
            ConversationChapter("公开章节", "公开摘要", 2, 3),
        )
        val shown = displayedChapters(source, chapters)
        assertEquals(listOf("公开章节"), shown.map { it.title })
        assertFalse(shown.any { it.summary.contains("SECRET") })
    }

    @Test
    fun 记忆页的角色视角不展示常驻前提与不可见记忆卡() {
        val source = room(
            premises = listOf("作者私密前提"),
            cards = listOf(
                card("a", "A 才知道", "SECRET_MEMORY", visibility = "character_private"),
                card("b", "公开事实", "公开记忆", visibility = "public"),
            ),
            config = ClassroomConfig(activeCharacterId = "B.md"),
        )
        assertTrue(displayedPremises(source).isEmpty())
        val cards = displayedMemoryCards(source)
        assertEquals(listOf("公开事实"), cards.map { it.title })
        // 作者视角看得到前提与全部最新卡片
        val authorSource = room(
            premises = listOf("作者私密前提"),
            cards = listOf(
                card("b", "公开事实", "公开记忆", visibility = "public"),
                card("a", "A 才知道", "SECRET_MEMORY", visibility = "character_private"),
            ),
        )
        assertEquals(listOf("作者私密前提"), displayedPremises(authorSource))
        assertEquals(2, displayedMemoryCards(authorSource).size)
    }

    @Test
    fun 记忆页没有章节时兜底章节也按角色视角过滤() {
        val source = room(
            messages = listOf(
                ChatMessage("user", "A 的私聊 SECRET", audience = listOf("A.md")),
                ChatMessage("user", "B 能看到的消息", audience = listOf("B.md")),
            ),
            config = ClassroomConfig(activeCharacterId = "B.md"),
        )
        val shown = displayedChapters(source, emptyList())
        assertTrue(shown.isNotEmpty())
        assertFalse(shown.joinToString { it.summary }.contains("SECRET"))
    }

    @Test
    fun 记忆页卡片只展示最新版本() {
        val old = card("key", "钥匙位置", "钥匙在客厅", end = 1)
        val latest = card("key", "钥匙位置", "钥匙在阁楼", end = 5)
        val source = room(cards = listOf(old, latest))
        val cards = displayedMemoryCards(source)
        assertEquals(1, cards.size)
        assertEquals("钥匙在阁楼", cards.single().summary)
    }
}
