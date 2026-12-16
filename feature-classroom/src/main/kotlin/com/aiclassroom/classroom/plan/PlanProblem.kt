package com.aiclassroom.classroom.plan

import com.aiclassroom.classroom.domain.UnitId

/**
 * 规划阶段的问题。
 *
 * [blocking] 为真表示不能进入正文生成：依赖环、重复单元、超出预算这类问题
 * 会让后续生成全部作废，必须退回重规划；只是建议的就不该拦路。
 */
data class PlanProblem(
    val code: String,
    val message: String,
    val blocking: Boolean,
    val unitId: UnitId? = null,
    /** 单元序号（1 起）。同一类问题合并展示时用它拼「第 1、2、3 段」。 */
    val unitIndex: Int? = null,
)

/** 规划校验结果。 */
data class PlanValidation(val problems: List<PlanProblem>) {
    val blocking: List<PlanProblem> get() = problems.filter { it.blocking }
    val ok: Boolean get() = blocking.isEmpty()
}

/**
 * 把一堆问题拼成一句给用户看的话。
 *
 * 之前是 `problems.map { it.message }.joinToString("；")`：八个单元同时缺结束条件时，
 * 用户会看到同一句话重复八遍、共 175 个字符，还完全不知道该怎么办。
 *
 * 现在按 code 合并成「8 个单元缺少结束条件（第 1、2…8 段）」，末尾附一句可执行建议。
 */
object PlanMessages {

    /** 每类问题的人话前缀。没有列出的用第一条 message。 */
    private val PREFIX = mapOf(
        "blank-goal" to "个单元缺少目标",
        "no-criteria" to "个单元缺少结束条件",
        "unknown-dependency" to "个单元依赖了不存在的单元",
        "self-dependency" to "个单元依赖了自己",
        "duplicate-id" to "个单元 id 重复",
        "duplicate-index" to "个单元序号重复",
        "dependency-cycle" to "处依赖成环",
        "empty" to "总纲里没有任何单元",
        "no-units" to "总纲里没有 units",
        "unit-count-mismatch" to "单元数与规格不符",
        "bad-unit-count" to "规格的单元数不合法",
        "blank-topic" to "规格没有主题",
        "no-json" to "模型输出里没有完整的 JSON",
        "bad-json" to "规划 JSON 无法解析",
    )

    /** 有这些 code 时，末尾追加一条「你可以怎么做」。 */
    private val HINTS = mapOf(
        "blank-goal" to "可以在「调整方向」里给这些单元补一句目标，或直接重新规划。",
        "no-criteria" to "可以在「调整方向」里给这些单元补一句「这段写完的标志」，或直接重新规划。",
        "no-units" to "模型这次没给出单元列表，重新规划一次通常就能恢复。",
        "bad-json" to "模型输出不是合法 JSON，重新规划一次通常就能恢复。",
        "no-json" to "模型输出被截断或没按格式返回，重新规划一次通常就能恢复。",
    )

    fun summarize(problems: List<PlanProblem>): String {
        if (problems.isEmpty()) return ""
        val blocking = problems.filter { it.blocking }.ifEmpty { problems }
        val merged = blocking.groupBy { it.code }.map { (code, group) ->
            when {
                group.size == 1 -> group.first().message
                code == "blank-goal" || code == "no-criteria" ||
                    code == "unknown-dependency" || code == "self-dependency" -> {
                    val indices = group.mapNotNull { it.unitIndex }.distinct().sorted()
                    val suffix = if (indices.isEmpty()) "" else "（第 " + indices.joinToString("、") + " 段）"
                    group.size.toString() + (PREFIX[code] ?: group.first().message) + suffix
                }                else -> group.size.toString() + " 处" + (PREFIX[code] ?: group.first().message) +
                    "：" + group.map { it.message }.distinct().take(3).joinToString("；")
            }
        }
        val hint = blocking.mapNotNull { HINTS[it.code] }.distinct().firstOrNull()
        return (merged.joinToString("；") + (hint?.let { "。" + it } ?: "")).trim()
    }
}