package com.aiclassroom.classroom.domain

/**
 * 作品意图：这个课堂到底在写什么。
 *
 * 与 [ProjectSpec.rawRequest] 的区别很重要：
 * - `rawRequest` 是**用户原话**，可能有废话、可能改过三次、可能写得很长；
 * - `WorkIntent` 是一句话结论 —— 人和模型都能一眼看懂「这部作品是什么」。
 *
 * 它存在的理由很具体：对话里聊了半天设定，这些讨论从来没被结构化地传给课堂，
 * 于是模型不知道「这次要写什么」，用户还得在课堂里手动把需求再填一遍。
 * 有了意图之后，对话、规划、UI 三处都能直接用它。
 */
data class WorkIntent(
    /** 一句话说清：例如「一段同居生活的长篇，从拘谨写到放开，30 万字 8 卷」。 */
    val oneLiner: String = "",
    /** 体裁：场景 / 小说 / 文字 GAL / 连贯长内容。与 ProjectType 对应，但允许用户改。 */
    val genre: String = "",
    /** 目标体量；null 表示用户没提。 */
    val target: IntentTarget? = null,
    /** 完成标志：怎么算写完了。 */
    val doneWhen: List<String> = emptyList(),
    /** 核心设定：人物、世界观、不能改的规则。 */
    val corePremises: List<String> = emptyList(),
    /** 明确不要写的东西（避免模型自作主张）。 */
    val avoid: List<String> = emptyList(),
    /** 当前阶段。 */
    val stage: IntentStage = IntentStage.DISCUSSING,
    /** 用户确认过的时间；null 表示还是草案，不能拿去规划。 */
    val confirmedAt: EpochMillis? = null,
    /** 意图最后一次变化的时间。 */
    val updatedAt: EpochMillis = 0,
) {
    val isEmpty: Boolean get() = oneLiner.isBlank() && corePremises.isEmpty() && doneWhen.isEmpty()

    /** 只有用户确认过的意图才允许进入规划。 */
    val usableForPlanning: Boolean
        get() = confirmedAt != null && oneLiner.isNotBlank()

    /** 给对话用的短摘要：一行说清这是什么、写到哪了。 */
    fun brief(): String = if (oneLiner.isBlank()) "" else oneLiner

    /** 给规划器用的完整描述。 */
    fun forPlanner(): String = buildString {
        if (oneLiner.isNotBlank()) appendLine("这部作品是：" + oneLiner)
        if (genre.isNotBlank()) appendLine("体裁：" + genre)
        target?.let { t ->
            val parts = mutableListOf<String>()
            t.words?.let { parts += it.toString() + " 字" }
            t.volumes?.let { parts += it.toString() + " 卷" }
            t.units?.let { parts += it.toString() + " 节" }
            if (parts.isNotEmpty()) appendLine("目标体量：" + parts.joinToString("、"))
        }
        if (corePremises.isNotEmpty()) {
            appendLine("必须保持的设定：")
            corePremises.forEach { appendLine("- " + it) }
        }
        if (doneWhen.isNotEmpty()) {
            appendLine("算写完的标志：")
            doneWhen.forEach { appendLine("- " + it) }
        }
        if (avoid.isNotEmpty()) {
            appendLine("明确不要写：")
            avoid.forEach { appendLine("- " + it) }
        }
    }.trim()
}

/** 目标体量。三项都可空，用户说到哪算哪。 */
data class IntentTarget(
    val words: Int? = null,
    val volumes: Int? = null,
    val units: Int? = null,
) {
    val isEmpty: Boolean get() = words == null && volumes == null && units == null
}

/**
 * 意图的阶段。
 *
 * 与 [ProjectLifecycle] 的区别：那个是「项目能不能跑」，
 * 这个是「意图本身走到哪一步」—— 草案、确认、已规划。
 */
enum class IntentStage {
    /** 讨论中：还在对话里聊，没定下来。 */
    DISCUSSING,

    /** 草案已出，等用户确认。 */
    PROPOSED,

    /** 已确认，可以拿去规划。 */
    CONFIRMED,

    /** 规划中 / 已规划。 */
    PLANNED,

    /** 写作中。 */
    WRITING,

    /** 写完了。 */
    DONE,
}
