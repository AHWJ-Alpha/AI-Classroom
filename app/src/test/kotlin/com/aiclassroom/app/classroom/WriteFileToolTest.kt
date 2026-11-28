package com.aiclassroom.app.classroom

import com.aiclassroom.app.model.ChatMessage
import com.aiclassroom.app.util.toMessageJson
import com.aiclassroom.app.util.toMessages
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** AI 生成的文文件要能存进存档、读得回来，否则重启后用户就找不到它们了。 */
class MessageFilesTest {

    @Test
    fun 文件路径能存进存档并读回() {
        val original = listOf("/data/user/0/com.aiclassroom.app/files/exports/笔记.txt")
        val message = ChatMessage(role = "assistant", text = "写好了", files = original)

        val json = message.toMessageJson()
        val restored = JSONArray().put(json).toMessages().single()

        assertEquals(original, restored.files)
        assertEquals("写好了", restored.text)
    }

    @Test
    fun 旧存档没有files键时读成空列表() {
        // 兼容：旧版本的存档里根本没有这个字段，不能因此读失败。
        val json = org.json.JSONObject().put("role", "assistant").put("text", "旧的")
        val restored = JSONArray().put(json).toMessages().single()
        assertTrue(restored.files.isEmpty())
        assertEquals("旧的", restored.text)
    }
}
