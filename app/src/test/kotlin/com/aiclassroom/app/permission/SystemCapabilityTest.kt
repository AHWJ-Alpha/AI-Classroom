package com.aiclassroom.app.permission

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 系统权限：默认全问、别名识别、动作解析。 */
class SystemCapabilityTest {

    @Test
    fun 每项系统能力默认都是询问() {
        // 敏感权限不该默认给，也不该默认关 —— 关了用户会以为功能坏了。
        SystemCapability.entries.forEach { cap ->
            assertEquals(
                "默认应为 ASK：" + cap.name,
                ToolPermission.ASK,
                SystemCapabilityRules.decide(cap, SystemCapabilityRules.DEFAULTS),
            )
        }
    }

    @Test
    fun 规则模式带sys前缀() {
        // 与工具权限共用一套规则表，靠前缀区分，避免同名冲突。
        assertEquals("sys:LOCATION", SystemCapabilityRules.patternOf(SystemCapability.LOCATION))
    }

    @Test
    fun 别名能认出相册() {
        val matched = SystemCapabilityAliases.match("相册每次都问我")
        assertEquals(listOf(SystemCapability.READ_MEDIA_IMAGES), matched)
    }

    @Test
    fun 别名能认出定位() {
        assertEquals(listOf(SystemCapability.LOCATION), SystemCapabilityAliases.match("定位关掉"))
    }

    @Test
    fun 别名能认出麦克风() {
        assertEquals(listOf(SystemCapability.MICROPHONE), SystemCapabilityAliases.match("麦克风不用问"))
    }

    @Test
    fun 认不出时返回空() {
        assertTrue(SystemCapabilityAliases.match("今天天气不错").isEmpty())
    }

    @Test
    fun 动作解析与工具权限共用措辞() {
        assertEquals(ToolPermission.ALLOW, NaturalLanguagePermissionParser.parseIntent("相册不用问了"))
        assertEquals(ToolPermission.ASK, NaturalLanguagePermissionParser.parseIntent("相册每次都问我"))
        assertEquals(ToolPermission.DENY, NaturalLanguagePermissionParser.parseIntent("相册关掉"))
        assertNull(NaturalLanguagePermissionParser.parseIntent("相册"))
    }

    @Test
    fun 系统能力与工具别名不互相误判() {
        // 「视频」是工具权限（video_），不该被当成相册。
        assertTrue(SystemCapabilityAliases.match("视频工具关掉").isEmpty())
        // 「联网」同理。
        assertTrue(SystemCapabilityAliases.match("联网每次都问我").isEmpty())
    }
}
