package com.aiclassroom.app.permission

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** 权限三档与自然语言解析。 */
class ToolPermissionTest {

    @Test
    fun 最长前缀优先() {
        val rules = listOf(
            PermissionRule("web_", ToolPermission.ASK),
            PermissionRule("web_search", ToolPermission.ALLOW),
        )
        // 精确名比组规则长，所以它说了算。
        assertEquals(ToolPermission.ALLOW, ToolPermissions.decide("web_search", rules))
        assertEquals(ToolPermission.ASK, ToolPermissions.decide("web_act", rules))
    }

    @Test
    fun 没有规则时按询问处理() {
        // 新加的工具不该默认拥有权限，也不该默认拒绝（用户会以为坏了）。
        assertEquals(ToolPermission.ASK, ToolPermissions.decide("brand_new_tool", emptyList()))
    }

    @Test
    fun 默认规则里网络是询问() {
        assertEquals(ToolPermission.ASK, ToolPermissions.decide("web_search", ToolPermissions.DEFAULTS))
    }

    @Test
    fun 自然语言_联网每次都问() {
        val parsed = NaturalLanguagePermissionParser.parse("以后联网每次都问我")!!
        assertEquals(ToolPermission.ASK, parsed.rules.single().permission)
        assertEquals("web_", parsed.rules.single().pattern)
    }

    @Test
    fun 自然语言_写文件不用问() {
        val parsed = NaturalLanguagePermissionParser.parse("写文件不用问了")!!
        assertEquals(ToolPermission.ALLOW, parsed.rules.single().permission)
    }

    @Test
    fun 自然语言_视频关掉() {
        val parsed = NaturalLanguagePermissionParser.parse("视频工具关掉")!!
        assertEquals(ToolPermission.DENY, parsed.rules.single().permission)
    }

    @Test
    fun 自然语言_全部直接做() {
        val parsed = NaturalLanguagePermissionParser.parse("所有工具都不用问")!!
        // 「所有」= 给每条默认规则都写一遍。
        assertEquals(ToolPermissions.DEFAULTS.size, parsed.rules.size)
        assertEquals(true, parsed.rules.all { it.permission == ToolPermission.ALLOW })
    }

    @Test
    fun 认不出来的话不当作权限指令() {
        // 权限猜错比没生效更糟，所以认不出就返回 null，当普通聊天处理。
        assertNull(NaturalLanguagePermissionParser.parse("今天天气不错"))
        // 有动词但没有目标，也不算。
        assertNull(NaturalLanguagePermissionParser.parse("不用问了"))
    }
}
