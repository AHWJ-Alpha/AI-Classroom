package com.aiclassroom.app.permission

import android.content.Context
import android.content.SharedPreferences

/**
 * 工具权限的三档策略。
 *
 * 以前每个工具只有「开 / 关」两档：关掉就彻底用不了，开着就完全放手。
 * 但真实需求在中间那一档 —— 允许它用，但每次调用前问一句。
 */
enum class ToolPermission {
    /** 直接拒绝，不发任何请求、不碰任何文件。 */
    DENY,

    /** 每次调用都弹确认框，用户点了才执行。 */
    ASK,

    /** 直接放行。 */
    ALLOW;

    companion object {
        fun parse(raw: String?): ToolPermission =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: ASK
    }
}

/**
 * 一条工具权限规则。
 *
 * [pattern] 是工具名前缀：`web_` 覆盖 web_search / web_act / web_capture 等一组，
 * 精确名则只覆盖那一个。判定时取「最长的匹配前缀」，所以可以先用组规则，
 * 再给某个具体工具单独收紧。
 */
data class PermissionRule(
    val pattern: String,
    val permission: ToolPermission,
) {
    fun matches(toolName: String): Boolean =
        toolName == pattern || (pattern.endsWith("_") && toolName.startsWith(pattern))
}

/**
 * 权限决策 + 自然语言解析。
 *
 * 用户不需要进设置页逐个点：直接在对话里说「以后联网都问我」「视频工具关掉」
 * 「写文件不用问了」，由 [NaturalLanguagePermissionParser] 翻成规则。
 */
object ToolPermissions {

    /**
     * 默认规则。
     *
     * 危险度决定默认值：
     * - 会对外发请求、读别的应用、写文件的 → ASK（先问一句）
     * - 纯本地读、纯格式化输出的 → ALLOW
     */
    val DEFAULTS: List<PermissionRule> = listOf(
        // 网络：会带着用户的内容出去，默认先问。
        PermissionRule("web_", ToolPermission.ASK),
        // 写文件 / 发图：会产生用户可见的副作用。
        PermissionRule("write_file", ToolPermission.ASK),
        PermissionRule("send_image", ToolPermission.ALLOW),
        PermissionRule("generate_image", ToolPermission.ASK),
        // 视频抽帧：读别的应用的视频文件，吃 CPU。
        PermissionRule("video_", ToolPermission.ASK),
        // 插件安装：能改应用行为，必须问。
        PermissionRule("plugin_install", ToolPermission.ASK),
        // 考试工具：纯本地状态，不问。
        PermissionRule("exam_", ToolPermission.ALLOW),
        // 课堂（写长篇的地方）：
        // - 查进度 / 出草案都是只读或只显示，不落库，不问；
        // - 真建项目有副作用，必须问。
        PermissionRule("classroom_status", ToolPermission.ALLOW),
        PermissionRule("classroom_propose", ToolPermission.ALLOW),
        PermissionRule("classroom_create", ToolPermission.ASK),
        // 音乐 / 正在播放：读系统媒体状态。
        PermissionRule("media_", ToolPermission.ASK),
    )

    /**
     * 判定一个工具的权限：取最长匹配前缀的规则，没有规则时按 ASK 处理。
     *
     * 为什么缺省是 ASK 而不是 ALLOW：新加的工具不该默认拥有权限。
     * 也不该默认 DENY —— 那样用户会以为功能坏了。
     */
    fun decide(toolName: String, rules: List<PermissionRule>): ToolPermission {
        val matched = rules.filter { it.matches(toolName) }
        if (matched.isEmpty()) return ToolPermission.ASK
        return matched.maxByOrNull { it.pattern.length }!!.permission
    }
}

/**
 * 自然语言 → 权限规则。
 *
 * 只认明确的句式，认不出来就返回 null（让界面提示用户去设置页改），
 * 不猜 —— 权限猜错比没生效更糟。
 */
object NaturalLanguagePermissionParser {

    /**
     * 工具名的中文别名。用户不会说「web_search」，会说「联网」「搜索」。
     */
    private val ALIASES: List<Pair<List<String>, String>> = listOf(
        listOf("联网", "网络", "上网", "搜索", "网页", "爬") to "web_",
        listOf("写文件", "写文件工具", "生成文件", "存文件") to "write_file",
        listOf("发图", "发图片", "发送图片") to "send_image",
        listOf("生图", "画图", "生成图片", "画一张") to "generate_image",
        listOf("视频", "抽帧", "看视频") to "video_",
        listOf("装插件", "安装插件", "插件安装") to "plugin_install",
        listOf("考试", "出题") to "exam_",
        listOf("音乐", "正在播放", "听歌") to "media_",
    )

    /** 「不用问」「直接做」→ ALLOW；「每次都问」「先问我」→ ASK；「别用」「关掉」→ DENY。 */
    private val ALLOW_WORDS = listOf("不用问", "不用确认", "直接", "随便", "都行", "放行", "允许")
    private val ASK_WORDS = listOf("每次都问", "每次问", "先问", "问我", "确认", "询问")
    private val DENY_WORDS = listOf("别用", "不要用", "关掉", "禁用", "不许", "禁止", "拒绝")

    /**
     * 只解析「动作」：允许 / 询问 / 拒绝，不管目标是谁。
     *
     * 系统能力那一侧自己匹配目标（相册 / 定位 / 麦克风…），
     * 所以这里把动作单独暴露出来，两边共用同一套措辞。
     */
    fun parseIntent(text: String): ToolPermission? = when {
        DENY_WORDS.any { text.contains(it) } -> ToolPermission.DENY
        ASK_WORDS.any { text.contains(it) } -> ToolPermission.ASK
        ALLOW_WORDS.any { text.contains(it) } -> ToolPermission.ALLOW
        else -> null
    }

    /** 一次解析结果；[rules] 为空表示没听懂。 */
    data class Parsed(val rules: List<PermissionRule>, val echo: String)

    /**
     * 解析一句话。
     *
     * 返回 null 表示「没有识别出任何权限意图」，调用方据此决定是否当普通聊天处理。
     */
    fun parse(text: String): Parsed? {
        val permission = when {
            DENY_WORDS.any { text.contains(it) } -> ToolPermission.DENY
            ASK_WORDS.any { text.contains(it) } -> ToolPermission.ASK
            ALLOW_WORDS.any { text.contains(it) } -> ToolPermission.ALLOW
            else -> return null
        }
        // 「全部」「所有」= 给所有已知前缀都写一条。
        val all = listOf("全部", "所有", "什么都", "一律").any { text.contains(it) }
        val targets = if (all) {
            ToolPermissions.DEFAULTS.map { it.pattern }.distinct()
        } else {
            ALIASES.filter { (words, _) -> words.any { text.contains(it) } }
                .map { it.second }
                .distinct()
        }
        if (targets.isEmpty()) return null
        val rules = targets.map { PermissionRule(it, permission) }
        val action = when (permission) {
            ToolPermission.ALLOW -> "不再询问"
            ToolPermission.ASK -> "每次询问"
            ToolPermission.DENY -> "直接拒绝"
        }
        return Parsed(rules, targets.joinToString("、") + " → " + action)
    }
}

/**
 * 权限规则的持久化。
 *
 * 存在同一个 SharedPreferences 里，键是 `perm_<pattern>`，值是枚举名。
 * 读的时候与 [ToolPermissions.DEFAULTS] 合并：用户没设过的用默认值。
 */
class PermissionStore(private val prefs: SharedPreferences) {

    fun load(): List<PermissionRule> {
        val stored = prefs.all
            .filterKeys { it.startsWith(KEY_PREFIX) }
            .mapNotNull { (key, value) ->
                val pattern = key.removePrefix(KEY_PREFIX)
                if (pattern.isBlank()) null
                else PermissionRule(pattern, ToolPermission.parse(value as? String))
            }
        // 默认值打底，用户设置覆盖同前缀的那条。
        val byPattern = ToolPermissions.DEFAULTS.associateBy { it.pattern }.toMutableMap()
        stored.forEach { byPattern[it.pattern] = it }
        return byPattern.values.toList()
    }

    fun save(rules: List<PermissionRule>) {
        val editor = prefs.edit()
        rules.forEach { editor.putString(KEY_PREFIX + it.pattern, it.permission.name) }
        editor.apply()
    }

    /** 只改一条，保留其余。 */
    fun update(pattern: String, permission: ToolPermission): List<PermissionRule> {
        val current = load().associateBy { it.pattern }.toMutableMap()
        current[pattern] = PermissionRule(pattern, permission)
        val next = current.values.toList()
        save(next)
        return next
    }

    private companion object {
        const val KEY_PREFIX = "perm_"
    }
}
