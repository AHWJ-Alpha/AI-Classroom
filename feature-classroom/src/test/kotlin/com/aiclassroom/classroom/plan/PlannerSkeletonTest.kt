package com.aiclassroom.classroom.plan

import com.aiclassroom.classroom.domain.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 规划阶段的回归测试。
 *
 * 这些用例对应真机上「连总纲都生成不出来」的三个真实故障：
 * 1. 骨架校验把分批补细节挡在门外（模型只写标题 → 整体作废）；
 * 2. `asArray()` 永不返回 null，导致 `unitCount` 回退分支是死代码，
 *    规格里记下「模型写了几个」而不是用户要几个；
 * 3. 模型在 JSON 前写「以下是总纲 [JSON]：」时被当成数组起点。
 */
class PlannerSkeletonTest {

    private val pid = ProjectId("p1")
    private val now = 1_700_000_000_000L
    private val q = '"'

    private fun f(name: String, value: String) = q + name + q + ":" + value

    private fun unit(i: Int, goal: String?, criteria: Boolean): String {
        val parts = mutableListOf<String>()
        parts += f("index", i.toString())
        parts += f("title", q + "第" + i + "段" + q)
        if (goal != null) parts += f("goal", q + goal + q)
        parts += f("dependsOn", if (i > 1) "[" + (i - 1) + "]" else "[]")
        if (criteria) parts += f("completionCriteria", "[" + q + "标志" + q + "]")
        return "{" + parts.joinToString(",") + "}"
    }

    private fun doc(units: List<String>, specCount: Int? = 8): String {
        val specParts = mutableListOf(f("topic", q + "同居" + q))
        if (specCount != null) specParts += f("unitCount", specCount.toString())
        return "{" + f("spec", "{" + specParts.joinToString(",") + "}") +
            "," + f("units", "[" + units.joinToString(",") + "]") + "}"
    }

    private fun skeleton(n: Int) = doc((1..n).map { unit(it, null, false) })

    // ---------- 1. 骨架阶段不该整体作废 ----------

    @Test
    fun `骨架阶段：只有标题也能通过结构校验`() {
        val parsed = PlannedProjectParser.parse(
            skeleton(8), pid, "写10000-15000字", 8, now,
            stage = OutlineValidator.Stage.SKELETON,
        )
        assertNotNull(parsed.spec, "spec 必须解析出来")
        assertNotNull(parsed.outline, "outline 必须解析出来")
        assertEquals(8, parsed.outline!!.units.size)
        assertTrue(parsed.problems.none { it.blocking }, "骨架阶段不该有阻断问题：" + parsed.problems)
    }

    @Test
    fun `成品阶段：同一份骨架会被判定缺字段`() {
        val parsed = PlannedProjectParser.parse(
            skeleton(8), pid, "写10000-15000字", 8, now,
            stage = OutlineValidator.Stage.FINAL,
        )
        assertFalse(parsed.ok, "成品阶段必须拦下缺 goal/criteria 的骨架")
        assertTrue(parsed.problems.any { it.code == "blank-goal" })
        assertTrue(parsed.problems.any { it.code == "no-criteria" })
    }

    @Test
    fun `骨架阶段仍然拦结构性错误：依赖成环`() {
        val cyclic = doc(listOf(
            "{" + f("index", "1") + "," + f("title", q + "a" + q) + "," + f("dependsOn", "[3]") + "}",
            "{" + f("index", "2") + "," + f("title", q + "b" + q) + "," + f("dependsOn", "[1]") + "}",
            "{" + f("index", "3") + "," + f("title", q + "c" + q) + "," + f("dependsOn", "[2]") + "}",
        ), 3)
        val parsed = PlannedProjectParser.parse(
            cyclic, pid, "需求", 3, now, stage = OutlineValidator.Stage.SKELETON,
        )
        assertTrue(parsed.problems.any { it.code == "dependency-cycle" }, "成环在骨架阶段也必须拦")
    }

    @Test
    fun `骨架阶段仍然拦结构性错误：空总纲`() {
        val parsed = PlannedProjectParser.parse(
            doc(emptyList(), 8), pid, "需求", 8, now, stage = OutlineValidator.Stage.SKELETON,
        )
        assertTrue(parsed.problems.any { it.code == "no-units" })
        assertNull(parsed.outline)
    }

    // ---------- 2. unitCount 回退分支不再是死代码 ----------

    @Test
    fun `spec 没写 unitCount 时用调用方要求而不是模型自己写了几个`() {
        val parsed = PlannedProjectParser.parse(
            doc((1..3).map { unit(it, "目标" + it, true) }, specCount = null),
            pid, "需求", 8, now,
        )
        assertEquals(8, parsed.spec!!.unitCount, "缺 unitCount 时应回退到 desiredUnits(8)，而不是 units.size(3)")
    }

    @Test
    fun `spec 写了 unitCount 时以它为准`() {
        val parsed = PlannedProjectParser.parse(
            doc((1..3).map { unit(it, "目标" + it, true) }, specCount = 5),
            pid, "需求", 8, now,
        )
        assertEquals(5, parsed.spec!!.unitCount)
    }

    @Test
    fun `单元数与要求不符是阻断问题`() {
        val parsed = PlannedProjectParser.parse(
            doc((1..5).map { unit(it, "目标" + it, true) }, specCount = 8),
            pid, "需求", 8, now,
        )
        assertTrue(parsed.problems.any { it.code == "unit-count-mismatch" })
    }

    // ---------- 3. units 写在 spec 里也能读到 ----------

    @Test
    fun `units 嵌在 spec 里时也能解析`() {
        val nested = "{" + f("spec", "{" + f("topic", q + "同居" + q) + "," + f("unitCount", "2") + "," +
            f("units", "[" + unit(1, "目标1", true) + "," + unit(2, "目标2", true) + "]") + "}") + "}"
        val parsed = PlannedProjectParser.parse(nested, pid, "需求", 2, now)
        assertNotNull(parsed.outline, "units 在 spec 里时不该报「总纲里没有 units」")
        assertEquals(2, parsed.outline!!.units.size)
    }

    // ---------- 4. 依赖序号越界不再静默丢弃 ----------

    @Test
    fun `依赖序号越界会报错而不是静默丢掉依赖`() {
        val bad = doc(listOf(
            "{" + f("index", "1") + "," + f("title", q + "a" + q) + "," + f("goal", q + "g" + q) + "," +
                f("dependsOn", "[9]") + "," + f("completionCriteria", "[" + q + "c" + q + "]") + "}",
        ), 1)
        val parsed = PlannedProjectParser.parse(bad, pid, "需求", 1, now)
        assertTrue(
            parsed.problems.any { it.code == "unknown-dependency" },
            "越界序号必须报错：静默丢弃等于改了生成顺序，用户完全看不到",
        )
    }
}

/** 报错文案合并：八个单元同时缺结束条件时不该刷八遍。 */
class PlanMessagesTest {

    private fun problem(code: String, index: Int?, message: String = "单元缺少结束条件，无法判断是否完成：第${index}段") =
        PlanProblem(code = code, message = message, blocking = true, unitIndex = index)

    @Test
    fun `同类问题合并成一条并列出序号`() {
        val problems = (1..8).map { problem("no-criteria", it) }
        val text = PlanMessages.summarize(problems)
        assertEquals(1, Regex("缺少结束条件").findAll(text).count(), "同一句话不该重复八遍")
        assertTrue(text.contains("8个单元"), text)
        assertTrue(text.contains("第 1、2、3、4、5、6、7、8 段"), text)
    }

    @Test
    fun `合并后附一条可执行建议`() {
        val text = PlanMessages.summarize((1..3).map { problem("no-criteria", it) })
        assertTrue(text.contains("调整方向"), "用户需要知道下一步做什么：" + text)
    }

    @Test
    fun `单个问题保持原样`() {
        val text = PlanMessages.summarize(listOf(problem("no-criteria", 8)))
        assertTrue(text.contains("第8段"), text)
    }

    @Test
    fun `不同类问题各自成段`() {
        val text = PlanMessages.summarize(listOf(
            problem("blank-goal", 3, "单元缺少目标：第3段"),
            problem("no-criteria", 8),
        ))
        assertTrue(text.contains("缺少目标"), text)
        assertTrue(text.contains("缺少结束条件"), text)
    }

    @Test
    fun `文案长度远小于逐条拼接`() {
        val problems = (1..8).map { problem("no-criteria", it) }
        val merged = PlanMessages.summarize(problems)
        val naive = problems.joinToString("；") { it.message }
        assertTrue(merged.length < naive.length / 2, "合并后应显著变短：$merged")
    }
}
