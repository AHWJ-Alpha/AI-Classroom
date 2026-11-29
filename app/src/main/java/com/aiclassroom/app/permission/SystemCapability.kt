package com.aiclassroom.app.permission

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * 一项 Android 系统权限。
 *
 * 与 [ToolPermission] 是两回事：那个管「AI 能不能用某个工具」，
 * 这个管「应用本身能不能读相册 / 定位 / 麦克风」。用户要的是后者也能问。
 */
enum class SystemCapability(
    /** 给用户看的名字。 */
    val label: String,
    /** 一句话说明 AI 拿它做什么。 */
    val why: String,
    /** 需要的 Manifest 权限；空表示不需要运行时授权（低版本被系统忽略）。 */
    val permissions: List<String>,
    /** 低于这个 API 级别时不适用。 */
    val minSdk: Int = 0,
) {
    /** 相册：让 AI 看你选的图。走 SAF 时不需要权限，但「直接读相册」需要。 */
    READ_MEDIA_IMAGES(
        label = "读取相册",
        why = "让 AI 查看你相册里的图片",
        permissions = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
                listOf(Manifest.permission.READ_MEDIA_IMAGES)
            else -> listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        },
        minSdk = Build.VERSION_CODES.M,
    ),

    /** 定位：给「附近」「现在几点在哪」这类对话用。 */
    LOCATION(
        label = "定位",
        why = "让 AI 知道你大概在哪，用于天气、路线这类问题",
        permissions = listOf(
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ),
        minSdk = Build.VERSION_CODES.M,
    ),

    /** 麦克风：语音输入。 */
    MICROPHONE(
        label = "麦克风",
        why = "让你用语音输入，不用打字",
        permissions = listOf(Manifest.permission.RECORD_AUDIO),
        minSdk = Build.VERSION_CODES.M,
    ),

    /** 相机：拍照提问。 */
    CAMERA(
        label = "相机",
        why = "让你拍照后直接问 AI",
        permissions = listOf(Manifest.permission.CAMERA),
        minSdk = Build.VERSION_CODES.M,
    ),

    /** 通讯录：让 AI 帮你整理联系人。 */
    CONTACTS(
        label = "通讯录",
        why = "让 AI 帮你查联系人、整理名单",
        permissions = listOf(
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.WRITE_CONTACTS,
        ),
        minSdk = Build.VERSION_CODES.M,
    ),

    /** 日历：日程类问题。 */
    CALENDAR(
        label = "日历",
        why = "让 AI 看你的日程安排",
        permissions = listOf(
            Manifest.permission.READ_CALENDAR,
            Manifest.permission.WRITE_CALENDAR,
        ),
        minSdk = Build.VERSION_CODES.M,
    ),

    /** 通知：课堂生成完成提醒。 */
    NOTIFICATION(
        label = "通知",
        why = "课堂写完一节时提醒你",
        permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            listOf(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            emptyList()
        },
        minSdk = Build.VERSION_CODES.TIRAMISU,
    ),
    ;

    /** 这台设备上是否真的需要申请（版本够 + 有权限要申）。 */
    val applicable: Boolean
        get() = Build.VERSION.SDK_INT >= minSdk && permissions.isNotEmpty()
}

/** 一项系统能力的当前状态。 */
enum class CapabilityState {
    /** 已经授予。 */
    GRANTED,
    /** 还没授予，但可以弹系统对话框。 */
    REQUESTABLE,
    /** 用户选了「不再询问」，只能去系统设置里开。 */
    BLOCKED,
    /** 这台设备 / 这个版本用不到。 */
    NOT_APPLICABLE,
}

/**
 * 系统能力的实际状态查询。
 *
 * 「还能不能弹框」这个判断在各版本上不一样：
 * Android 11+ 有 shouldShowRequestPermissionRationale，
 * 但用户第一次进来时它也是 false，所以不能只靠它区分 REQUESTABLE 与 BLOCKED。
 * 这里用「用户明确拒绝过（记在 prefs） + 系统不再允许弹框」两个条件一起判断。
 */
class SystemCapabilityChecker(private val context: Context) {

    fun stateOf(capability: SystemCapability, everAsked: Boolean): CapabilityState {
        if (!capability.applicable) return CapabilityState.NOT_APPLICABLE
        val granted = capability.permissions.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
        if (granted) return CapabilityState.GRANTED
        if (!everAsked) return CapabilityState.REQUESTABLE
        // 问过了还是没给：看系统还允不允许弹。
        val canAskAgain = capability.permissions.any { permission ->
            context is android.app.Activity &&
                androidx.core.app.ActivityCompat.shouldShowRequestPermissionRationale(context, permission)
        }
        return if (canAskAgain) CapabilityState.REQUESTABLE else CapabilityState.BLOCKED
    }
}

/**
 * 把系统能力也纳入同一套三档策略。
 *
 * 语义上比工具权限更严格：ASK 表示「AI 需要时会弹系统授权框」，
 * DENY 表示「连弹框都不弹，直接告诉 AI 没这个能力」。
 */
object SystemCapabilityRules {

    /** 默认全部 ASK：这些都是敏感权限，不该默认给，也不该默认关。 */
    val DEFAULTS: List<PermissionRule> = SystemCapability.entries
        .map { PermissionRule(patternOf(it), ToolPermission.ASK) }

    fun patternOf(capability: SystemCapability): String = "sys:" + capability.name

    /** 从规则里取某项能力的策略。 */
    fun decide(capability: SystemCapability, rules: List<PermissionRule>): ToolPermission =
        rules.firstOrNull { it.pattern == patternOf(capability) }?.permission ?: ToolPermission.ASK
}

/**
 * 自然语言里对系统能力的称呼。
 *
 * 与工具权限分开：用户说「联网」是工具，「相册」是系统能力，
 * 解析时先看工具别名、再看系统能力，避免「视频」被当成「相册」这类误判。
 */
object SystemCapabilityAliases {

    private val ALIASES: List<Pair<List<String>, SystemCapability>> = listOf(
        listOf("相册", "照片", "图片权限", "看图") to SystemCapability.READ_MEDIA_IMAGES,
        listOf("定位", "位置", "gps", "Gps", "GPS") to SystemCapability.LOCATION,
        listOf("麦克风", "录音", "语音输入") to SystemCapability.MICROPHONE,
        listOf("相机", "拍照", "摄像头") to SystemCapability.CAMERA,
        listOf("通讯录", "联系人") to SystemCapability.CONTACTS,
        listOf("日历", "日程") to SystemCapability.CALENDAR,
        listOf("通知", "提醒") to SystemCapability.NOTIFICATION,
    )

    fun match(text: String): List<SystemCapability> =
        ALIASES.filter { (words, _) -> words.any { text.contains(it) } }
            .map { it.second }
            .distinct()
}
