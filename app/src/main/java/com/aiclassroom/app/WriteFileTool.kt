package com.aiclassroom.app

import android.content.Context
import android.os.Build
import android.os.Environment
import android.util.Log
import com.aiclassroom.feature.exam.tool.ToolHandler
import com.aiclassroom.feature.exam.tool.ToolResult
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * AI 在本轮对话里通过 write_file 生成的文件。
 *
 * 与 TurnImageBuffer 同一个模式：新一轮开始前 clear()，回复落定后 drain()
 * 取走并挂到那条 assistant 消息上。分开存是因为文件的渲染与操作都不同
 * （导出 / 分享，而不是全屏看图）。
 */
internal class TurnFileBuffer {

    private val entries = mutableListOf<String>()

    fun clear() {
        synchronized(this) { entries.clear() }
    }

    fun add(path: String): Boolean = synchronized(this) {
        if (entries.size >= MAX_ATTACHED_FILES) return false
        entries.add(path)
        true
    }

    fun drain(): List<String> = synchronized(this) {
        val copy = entries.toList()
        entries.clear()
        copy
    }
}

/** 一轮对话最多挂几个文件：再多就不是「整理成文件」，而是在刷屏。 */
private const val MAX_ATTACHED_FILES = 5

/** 单次写入的文本上限：再大就不是「生成一个文件」，而是让用户等很久。 */
private const val MAX_TEXT_BYTES = 2 * 1024 * 1024

/**
 * write_file：让 AI 把正文写成一份真正的文件，用户能导出、能分享。
 *
 * 之前模型只能把内容打在聊天里，用户想存成 txt 只能手动复制；
 * 而应用私有目录用户又看不到。这里两步都做：
 * 先落盘到 filesDir/exports，再尽量往系统「下载」目录补一份。
 */
internal class WriteFileTool(
    private val context: Context,
    private val filesDir: () -> File,
    private val buffer: TurnFileBuffer,
) : ToolHandler {

    override val name: String = "write_file"

    override val description: String =
        "把文本写成一份文件，用户可以在对话里直接导出或分享。" +
            "filename 必填（如 读书笔记.txt，扩展名决定格式，支持 txt / md / json / csv）；" +
            "content 必填，是要写进文件的完整内容。" +
            "写入后会在系统「下载」目录补一份，Android 10 以下则复制到应用外部目录。" +
            "只调用这个工具不会产生文字回复，需要说明时请在同一轮正文里写出来。"

    override val parametersJson: String = """
        {
          "type": "object",
          "properties": {
            "filename": {
              "type": "string",
              "description": "文件名，带扩展名，例如 会议纪要.md 或 数据.csv。只允许字母、数字、中文、点、横线、下划线。"
            },
            "content": {
              "type": "string",
              "description": "要写进文件的完整文本内容。"
            }
          },
          "required": ["filename", "content"],
          "additionalProperties": false
        }
    """.trimIndent()

    override suspend fun execute(argumentsJson: String): ToolResult {
        val arguments = try {
            JSONObject(argumentsJson.ifBlank { "{}" })
        } catch (failure: Throwable) {
            return ToolResult.Error("write_file 的参数不是合法 JSON：" + (failure.message ?: "解析失败"))
        }
        val rawName = arguments.optString("filename").trim()
        if (rawName.isBlank()) return ToolResult.Error("write_file 需要 filename 参数，例如 笔记.txt。")
        val content = arguments.optString("content")
        if (content.isBlank()) return ToolResult.Error("write_file 的 content 是空的，没有可写入的内容。")

        val safeName = sanitize(rawName)
            ?: return ToolResult.Error(
                "文件名不合法：" + rawName + "；只能用字母、数字、中文、点、横线、下划线，且不能以点开头。",
            )
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_TEXT_BYTES) {
            return ToolResult.Error(
                "内容太大（" + (bytes.size / 1024) + "KB），单次上限 " + (MAX_TEXT_BYTES / 1024 / 1024) + "MB；" +
                    "请拆成几个文件分别写。",
            )
        }

        return try {
            val directory = File(filesDir(), DIRECTORY)
            if (!directory.isDirectory && !directory.mkdirs()) {
                return ToolResult.Error("无法创建导出目录：" + directory.absolutePath)
            }
            val target = uniqueFile(directory, safeName)
            target.writeBytes(bytes)
            if (target.length() != bytes.size.toLong()) {
                target.delete()
                return ToolResult.Error("写入不完整，文件已删除：" + safeName)
            }
            // 外部副本是加分项：失败不影响私有目录里那份。
            val exported = runCatching { copyOut(target) }
                .onFailure { Log.w(TAG, "复制到公共目录失败（已保存到私有目录）：" + it.message) }
                .getOrNull()
            if (!buffer.add(target.absolutePath)) {
                return ToolResult.Error("本轮最多挂 " + MAX_ATTACHED_FILES + " 个文件，这个已经写盘但没有附到回复上：" + target.absolutePath)
            }
            ToolResult.Ok(
                JSONObject()
                    .put("ok", true)
                    .put("path", target.absolutePath)
                    .put("name", target.name)
                    .put("bytes", bytes.size)
                    .put("exportedTo", exported ?: "")
                    .toString(),
            )
        } catch (io: IOException) {
            ToolResult.Error("写入文件失败：" + (io.message ?: io.javaClass.simpleName))
        }
    }

    /** 清洗文件名：去掉路径分隔符与控制字符，拒绝空名与以点开头的隐藏文件。 */
    private fun sanitize(raw: String): String? {
        val base = raw.substringAfterLast('/').substringAfterLast('\\').trim()
        if (base.isBlank() || base.startsWith('.')) return null
        val cleaned = base.replace(Regex("[^A-Za-z0-9\u4e00-\u9fff._-]"), "_").trim('.', '_')
        if (cleaned.isBlank()) return null
        return cleaned.take(120)
    }

    private fun uniqueFile(directory: File, name: String): File {
        val candidate = File(directory, name)
        if (!candidate.exists()) return candidate
        val stem = name.substringBeforeLast('.')
        val extension = name.substringAfterLast('.', "")
        var index = 1
        while (index <= 999) {
            val next = File(directory, stem + "-" + index + (if (extension.isBlank()) "" else "." + extension))
            if (!next.exists()) return next
            index++
        }
        return File(directory, stem + "-" + System.currentTimeMillis() + (if (extension.isBlank()) "" else "." + extension))
    }

    /**
     * 往公共目录补一份，用户能用文件管理器找到。
     *
     * Android 10+ 走 MediaStore.Downloads（无需权限）；更低版本只能复制到应用外部目录，
     * 那里文件管理器也能进，只是路径深一点。
     */
    private fun copyOut(file: File): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Downloads.DISPLAY_NAME, file.name)
                put(android.provider.MediaStore.Downloads.MIME_TYPE, mimeOf(file))
                put(
                    android.provider.MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/" + ALBUM,
                )
                put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return null
            try {
                val output = resolver.openOutputStream(uri) ?: return null
                output.use { sink -> file.inputStream().use { it.copyTo(sink) } }
                values.clear()
                values.put(android.provider.MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                return "下载/" + ALBUM + "/" + file.name
            } catch (throwable: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw throwable
            }
        }
        val external = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return null
        if (!external.isDirectory && !external.mkdirs()) return null
        val target = File(external, file.name)
        file.copyTo(target, overwrite = true)
        return target.absolutePath
    }

    private fun mimeOf(file: File): String = when (file.extension.lowercase()) {
        "md" -> "text/markdown"
        "json" -> "application/json"
        "csv" -> "text/csv"
        "html" -> "text/html"
        else -> "text/plain"
    }

    private companion object {
        const val TAG: String = "WriteFileTool"
        const val DIRECTORY: String = "exports"
        const val ALBUM: String = "AIClassroom"
    }
}
