package com.aiclassroom.classroom.gateway

/**
 * 从模型输出里提取结构化 JSON。
 *
 * 模型经常这样回答：一句客套话 + 代码块 + 一句总结。整体 parse 会失败，
 * 所以这里按「最外层括号配对」截取，并且**只在真正闭合时返回** ——
 * 半截 JSON 必须返回 null，让调用方进入待检查，而不是拿残缺数据当成功。
 */
object StructuredPayload {

    /** 反引号用 Char 拼出来，避免源码里出现三连反引号被当成 Kotlin 原始字符串。 */
    private val FENCE: String = Char(96).toString().repeat(3)

    fun extract(text: String): String? {
        var from = 0
        while (true) {
            val start = text.indexOf(FENCE, from)
            if (start < 0) break
            val end = text.indexOf(FENCE, start + FENCE.length)
            if (end < 0) break
            val inner = text.substring(start + FENCE.length, end).trim()
            val body = if (inner.startsWith("json")) inner.removePrefix("json").trim() else inner
            if (body.startsWith("{") || body.startsWith("[")) {
                extractBalanced(body)?.let { return it }
            }
            from = end + FENCE.length
        }
        return extractBalanced(text)
    }

    /**
     * 扫描第一段括号平衡的子串；不平衡返回 null。字符串里的括号不计入深度。
     *
     * `{` 总是 JSON 对象的起点；`[` 只有在**像 JSON 数组**时才算 ——
     * 判据是它后面第一个非空白字符是 `{`、`"`、`[`、`]` 或数字。
     * 没有这道判断，模型在 JSON 前面写一句「以下是总纲 [JSON]：」时，
     * 这里会从那个 `[` 开始配对，把 `[JSON]` 当成数组返回，
     * 调用方拿去解析必然失败，用户看到的是「规划 JSON 无法解析」。
     */
    fun extractBalanced(text: String): String? {
        var start = -1
        var depth = 0
        var inString = false
        var escaped = false
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (start < 0) {
                if (c == '{' || (c == '[' && looksLikeArrayStart(text, i))) {
                    start = i
                    depth = 1
                }
                i++
                continue
            }
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                i++
                continue
            }
            when (c) {
                '"' -> inString = true
                '{', '[' -> depth++
                '}', ']' -> {
                    depth--
                    if (depth == 0) return text.substring(start, i + 1)
                }
            }
            i++
        }
        return null
    }

    /** `[` 后面第一个非空白字符是不是合法的数组首元素起点。 */
    private fun looksLikeArrayStart(text: String, bracketIndex: Int): Boolean {
        var j = bracketIndex + 1
        while (j < text.length && text[j].isWhitespace()) j++
        if (j >= text.length) return false
        return when (val next = text[j]) {
            '{', '"', '[', ']' -> true
            else -> next.isDigit() || next == '-' || next == 't' || next == 'f' || next == 'n'
        }
    }
}