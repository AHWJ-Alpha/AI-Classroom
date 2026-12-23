package com.aiclassroom.app.permission

import com.aiclassroom.feature.exam.tool.ToolHandler
import com.aiclassroom.feature.exam.tool.ToolRegistry
import com.aiclassroom.feature.exam.tool.ToolResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 一次待确认的工具调用。
 *
 * 模型发起调用后，[PermissionGate] 造一个它、挂进队列、等用户点。
 * 用户点「允许」→ [resolve] true；点「拒绝」→ false；超时 → false。
 */
class PendingApproval(
    val toolName: String,
    val argumentsJson: String,
    val description: String,
    private val deferred: CompletableDeferred<Boolean> = CompletableDeferred(),
) {
    val decision: CompletableDeferred<Boolean> get() = deferred
    fun resolve(allow: Boolean) { deferred.complete(allow) }
}

/**
 * 工具权限闸门。
 *
 * 模型每发起一次调用，先问这里：DENY 直接回错、ALLOW 直接放行、
 * ASK 则把请求挂到队列里等界面确认。
 *
 * 为什么要超时：工具调用发生在协程里，用户可能根本没看屏幕。
 * 一直挂着会让整轮对话卡死，所以到点按「拒绝」处理并回一条可读原因。
 */
class PermissionGate(
    private val rules: () -> List<PermissionRule>,
    private val onAsk: (PendingApproval) -> Unit,
    private val timeoutMillis: Long = 120_000L,
) {
    /** 当前待确认的调用；界面从这里取第一条渲染对话框。 */
    @Volatile
    var pending: PendingApproval? = null
        private set

    /** 把一次 ASK 变成用户决定。返回 true 表示放行。 */
    suspend fun awaitUser(toolName: String, argumentsJson: String): Boolean {
        val description = describe(toolName, argumentsJson)
        val request = PendingApproval(toolName, argumentsJson, description)
        pending = request
        onAsk(request)
        val answer = withTimeoutOrNull(timeoutMillis) { request.decision.await() }
        pending = null
        return answer == true
    }

    /**
     * 给模型看的一句话：它决定了模型能不能把「用户拒绝了」解释清楚。
     *
     * 只说工具名与关键参数，不把整段 argumentsJson 抖出来 ——
     * 里面可能有很长的小说正文。
     */
    private fun describe(toolName: String, argumentsJson: String): String {
        val summary = when {
            toolName.startsWith("web_") -> "联网访问网络"
            toolName == "write_file" -> "写一个文件到本机"
            toolName.startsWith("video_") -> "读取视频并抽帧"
            toolName == "plugin_install" -> "安装一个插件"
            toolName.startsWith("media_") -> "读取当前播放的音乐"
            toolName == "generate_image" -> "调用生图接口"
            toolName == "classroom_create" -> "创建一部长篇作品（课堂）"
            else -> toolName
        }
        // 建作品时要让用户看到建的是哪一部，而不是一串工具名。
        val hintRegex = if (toolName == "classroom_create") {
            Regex("\"(title)\"\\s*:\\s*\"([^\"]{0,40})")
        } else {
            Regex("\"(url|filename|query|path)\"\\s*:\\s*\"([^\"]{0,60})")
        }
        val hint = hintRegex
            .find(argumentsJson)
            ?.groupValues?.getOrNull(2)
            ?.takeIf { it.isNotBlank() }
        return if (hint == null) summary else summary + "：" + hint
    }
}

/**
 * 把权限判定套在每个工具外面。
 *
 * 这是唯一的拦截点：不管工具来自内置、插件还是自定义，
 * 都先过 [PermissionGate]，所以「新加的工具忘了加开关」这类漏洞不会再出现。
 */
class PermissionAwareHandler(
    private val delegate: ToolHandler,
    private val gate: PermissionGate,
    private val permissionOf: (String) -> ToolPermission,
) : ToolHandler {

    override val name: String get() = delegate.name
    override val description: String get() = delegate.description
    override val parametersJson: String get() = delegate.parametersJson

    override suspend fun execute(argumentsJson: String): ToolResult =
        when (permissionOf(delegate.name)) {
            ToolPermission.DENY -> ToolResult.Error(
                "用户已关闭「" + delegate.name + "」的权限，本次调用没有执行。需要的话请让用户到设置里打开。",
            )
            ToolPermission.ALLOW -> delegate.execute(argumentsJson)
            ToolPermission.ASK ->
                if (gate.awaitUser(delegate.name, argumentsJson)) {
                    delegate.execute(argumentsJson)
                } else {
                    ToolResult.Error(
                        "用户没有批准这次「" + delegate.name + "」调用，本次没有执行。" +
                            "不要重复尝试同一个操作，可以换个做法或直接问用户。",
                    )
                }
        }
}

/** 给注册表里每个工具套上权限闸门；重复调用是安全的（后者覆盖前者）。 */
fun ToolRegistry.applyPermissions(
    gate: PermissionGate,
    rules: () -> List<PermissionRule>,
) {
    all().forEach { inner ->
        register(PermissionAwareHandler(inner, gate) { name -> ToolPermissions.decide(name, rules()) })
    }
}
