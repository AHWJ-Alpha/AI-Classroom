package com.aiclassroom.app.classroom

import com.aiclassroom.classroom.domain.IntentStage
import com.aiclassroom.classroom.domain.IntentTarget
import com.aiclassroom.classroom.domain.ProjectId
import com.aiclassroom.classroom.domain.ProjectType
import com.aiclassroom.classroom.domain.UnitStatus
import com.aiclassroom.classroom.domain.WorkIntent
import com.aiclassroom.feature.exam.tool.ToolHandler
import com.aiclassroom.feature.exam.tool.ToolResult
import com.aiclassroom.feature.exam.tool.ToolRegistry
import org.json.JSONArray
import org.json.JSONObject

/**
 * 让模型能在对话里「看见并规划」长篇作品的三个工具。
 *
 * 为什么需要它们：在此之前 29 个工具里一个跟课堂相关的都没有，
 * 对话完全不知道有课堂在跑。用户说「帮我写本 30 万字的小说」，
 * 模型只能回一段文字，不会建项目；用户建了项目再回对话，模型也不知道。
 *
 * 三个工具刻意分开，避免模型自作主张建项目：
 * - [ClassroomStatusTool]：只读，随时可调
 * - [ClassroomProposeTool]：出草案，**不落库**，给用户看
 * - [ClassroomCreateTool]：真的建，需要用户确认（权限闸门默认 ASK）
 */
fun registerClassroomTools(
    registry: ToolRegistry,
    deps: ClassroomToolDeps,
) {
    registry.register(ClassroomStatusTool(deps))
    registry.register(ClassroomProposeTool(deps))
    registry.register(ClassroomCreateTool(deps))
}

/** 宿主注入：读当前对话、读/写项目。不直接碰 Compose 状态。 */
class ClassroomToolDeps(
    /** 当前对话 id：项目归属靠它，不靠「当前打开的是哪个」。 */
    val conversationId: () -> String?,
    val conversationName: () -> String?,
    val listWorks: (String) -> List<WorkSnapshot>,
    val createWork: (CreateWorkRequest) -> WorkSnapshot?,
    /** 把草案挂到对话里给用户看；返回是否成功。 */
    val postProposal: (ProposalCard) -> Unit = {},
)

/** 一部作品的对外快照：工具只需要这些，不需要整个 Project 对象。 */
data class WorkSnapshot(
    val id: String,
    val title: String,
    val typeLabel: String,
    val oneLiner: String,
    val genre: String,
    val stage: String,
    val totalUnits: Int,
    val readyUnits: Int,
    val nextUnitIndex: Int?,
    val words: Int,
    val targetWords: Int?,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("title", title)
        .put("type", typeLabel)
        .put("oneLiner", oneLiner)
        .put("genre", genre)
        .put("stage", stage)
        .put("unitsDone", readyUnits)
        .put("unitsTotal", totalUnits)
        .put("progress", if (totalUnits > 0) (readyUnits * 100 / totalUnits) else 0)
        .put("nextUnit", nextUnitIndex ?: JSONObject.NULL)
        .put("wordsWritten", words)
        .put("targetWords", targetWords ?: JSONObject.NULL)
        .put("finished", totalUnits > 0 && readyUnits >= totalUnits)
}

data class CreateWorkRequest(
    val title: String,
    val type: ProjectType,
    val rawRequest: String,
    val intent: WorkIntent,
)

/** 草案卡片：显示在对话里，等用户点「就按这个建」。 */
data class ProposalCard(
    val title: String,
    val typeLabel: String,
    val oneLiner: String,
    val target: String,
    val doneWhen: List<String>,
    val corePremises: List<String>,
    val avoid: List<String>,
    val questions: List<String>,
    val rawRequest: String,
    val type: ProjectType,
) {
    fun render(): String = buildString {
        appendLine("[课堂草案]《" + title + "》· " + typeLabel)
        if (oneLiner.isNotBlank()) appendLine("这部作品是：" + oneLiner)
        if (target.isNotBlank()) appendLine("目标体量：" + target)
        if (corePremises.isNotEmpty()) {
            appendLine("设定：")
            corePremises.forEach { appendLine("· " + it) }
        }
        if (doneWhen.isNotEmpty()) {
            appendLine("算写完的标志：")
            doneWhen.forEach { appendLine("· " + it) }
        }
        if (avoid.isNotEmpty()) {
            appendLine("不要写：")
            avoid.forEach { appendLine("· " + it) }
        }
        if (questions.isNotEmpty()) {
            appendLine("还需要确认：")
            questions.forEach { appendLine("？" + it) }
        }
        append("确认后回复「就按这个建」，或直接说要改哪里。")
    }
}

// ---------- classroom_status ----------

private class ClassroomStatusTool(private val deps: ClassroomToolDeps) : ToolHandler {

    override val name: String = "classroom_status"

    override val description: String =
        "查看本对话关联的长篇作品（界面上叫「课堂」）：写了什么、写到哪一节、完成多少。" +
            "用户问「写到哪了」「进度怎样」「那本小说怎么样」时调用。" +
            "只读，不会改动任何内容。"

    override val parametersJson: String = """
        {"type":"object","properties":{},"additionalProperties":false}
    """.trimIndent()

    override suspend fun execute(argumentsJson: String): ToolResult {
        val conversationId = deps.conversationId()
            ?: return ToolResult.Error("当前没有打开的对话，无法查询作品。")
        val works = deps.listWorks(conversationId)
        if (works.isEmpty()) {
            return ToolResult.Ok(
                JSONObject()
                    .put("works", JSONArray())
                    .put("note", "本对话还没有关联任何长篇作品。如果用户想写长内容，可以用 classroom_propose 先出一个草案。")
                    .toString(),
            )
        }
        val array = JSONArray()
        works.forEach { array.put(it.toJson()) }
        return ToolResult.Ok(
            JSONObject()
                .put("works", array)
                .put("count", works.size)
                .toString(),
        )
    }
}

// ---------- classroom_propose ----------

private class ClassroomProposeTool(private val deps: ClassroomToolDeps) : ToolHandler {

    override val name: String = "classroom_propose"

    override val description: String =
        "在对话里为一部长篇作品出草案，交给用户确认。" +
            "当用户表达「想写一篇长文/小说/场景/剧情/GAL」并且已经聊清楚要写什么时调用。" +
            "**不会创建任何东西**：草案只显示给用户看，用户确认后才会真的建。" +
            "一次只提一个作品；不确定的细节放进 questions，不要自己编。"

    override val parametersJson: String = """
        {
          "type":"object",
          "properties":{
            "title":{"type":"string","description":"作品名，2-20 字"},
            "type":{"type":"string","enum":["场景","小说","文字 GAL","连贯长内容"],"description":"体裁"},
            "oneLiner":{"type":"string","description":"一句话说清这部作品在写什么，30-60 字"},
            "targetWords":{"type":"integer","description":"目标总字数，例如 300000。用户没提就省略"},
            "targetVolumes":{"type":"integer","description":"目标卷数，例如 8。用户没提就省略"},
            "doneWhen":{"type":"array","items":{"type":"string"},"description":"怎么算写完，1-4 条"},
            "corePremises":{"type":"array","items":{"type":"string"},"description":"必须保持的设定：人物、世界观、不能改的规则"},
            "avoid":{"type":"array","items":{"type":"string"},"description":"明确不要写的东西"},
            "questions":{"type":"array","items":{"type":"string"},"description":"还需要用户确认的问题，最多 3 条"},
            "rawRequest":{"type":"string","description":"把用户的原话整理成一段完整需求，保留原意"}
          },
          "required":["title","type","oneLiner","rawRequest"],
          "additionalProperties":false
        }
    """.trimIndent()

    override suspend fun execute(argumentsJson: String): ToolResult {
        val args = runCatching { JSONObject(argumentsJson.ifBlank { "{}" }) }.getOrNull()
            ?: return ToolResult.Error("参数不是合法 JSON。")
        val title = args.optString("title").trim()
        if (title.isBlank()) return ToolResult.Error("缺少 title。")
        val typeLabel = args.optString("type").trim()
        val type = parseType(typeLabel)
        val oneLiner = args.optString("oneLiner").trim()
        if (oneLiner.isBlank()) return ToolResult.Error("缺少 oneLiner：一句话说清这部作品在写什么。")
        val rawRequest = args.optString("rawRequest").trim().ifBlank { oneLiner }

        val words = args.optInt("targetWords", 0).takeIf { it > 0 }
        val volumes = args.optInt("targetVolumes", 0).takeIf { it > 0 }
        val target = if (words == null && volumes == null) "" else buildString {
            words?.let { append(it).append(" 字") }
            volumes?.let { if (isNotEmpty()) append("、"); append(it).append(" 卷") }
        }

        val card = ProposalCard(
            title = title,
            typeLabel = type.label,
            oneLiner = oneLiner,
            target = target,
            doneWhen = args.stringList("doneWhen", 4),
            corePremises = args.stringList("corePremises", 6),
            avoid = args.stringList("avoid", 4),
            questions = args.stringList("questions", 3),
            rawRequest = rawRequest,
            type = type,
        )
        deps.postProposal(card)

        return ToolResult.Ok(
            JSONObject()
                .put("ok", true)
                .put("shown", true)
                .put(
                    "instruction",
                    "草案已经显示给用户了。**不要自己说「已创建」**——它还没有被创建。" +
                        "请用一两句话说明这个草案的要点，然后等用户确认或提出修改。" +
                        "用户确认后，系统会提示你调用 classroom_create。",
                )
                .toString(),
        )
    }

    private fun parseType(raw: String): ProjectType = when {
        raw.contains("场景") -> ProjectType.SCENE
        raw.contains("GAL", true) -> ProjectType.TEXT_GAL
        raw.contains("小说") -> ProjectType.NOVEL
        else -> ProjectType.TEACHING
    }
}

// ---------- classroom_create ----------

private class ClassroomCreateTool(private val deps: ClassroomToolDeps) : ToolHandler {

    override val name: String = "classroom_create"

    override val description: String =
        "把 classroom_propose 的草案真正创建成作品，开始规划。" +
            "**只在用户明确同意之后调用**（例如「就按这个建」「可以」「开写」）。" +
            "用户还在讨论、还在改细节时不要调用。"

    override val parametersJson: String = """
        {
          "type":"object",
          "properties":{
            "title":{"type":"string","description":"作品名，与草案一致"},
            "type":{"type":"string","enum":["场景","小说","文字 GAL","连贯长内容"]},
            "oneLiner":{"type":"string","description":"一句话说清在写什么"},
            "targetWords":{"type":"integer"},
            "targetVolumes":{"type":"integer"},
            "doneWhen":{"type":"array","items":{"type":"string"}},
            "corePremises":{"type":"array","items":{"type":"string"}},
            "avoid":{"type":"array","items":{"type":"string"}},
            "rawRequest":{"type":"string","description":"完整需求"}
          },
          "required":["title","type","oneLiner","rawRequest"],
          "additionalProperties":false
        }
    """.trimIndent()

    override suspend fun execute(argumentsJson: String): ToolResult {
        val conversationId = deps.conversationId()
            ?: return ToolResult.Error("当前没有打开的对话，无法创建作品。")
        val args = runCatching { JSONObject(argumentsJson.ifBlank { "{}" }) }.getOrNull()
            ?: return ToolResult.Error("参数不是合法 JSON。")
        val title = args.optString("title").trim()
        if (title.isBlank()) return ToolResult.Error("缺少 title。")
        val oneLiner = args.optString("oneLiner").trim()
        if (oneLiner.isBlank()) return ToolResult.Error("缺少 oneLiner。")
        val type = when {
            args.optString("type").contains("场景") -> ProjectType.SCENE
            args.optString("type").contains("GAL", true) -> ProjectType.TEXT_GAL
            args.optString("type").contains("小说") -> ProjectType.NOVEL
            else -> ProjectType.TEACHING
        }

        val words = args.optInt("targetWords", 0).takeIf { it > 0 }
        val volumes = args.optInt("targetVolumes", 0).takeIf { it > 0 }
        val intent = WorkIntent(
            oneLiner = oneLiner,
            genre = type.label,
            target = if (words == null && volumes == null) null else IntentTarget(words, volumes),
            doneWhen = args.stringList("doneWhen", 4),
            corePremises = args.stringList("corePremises", 6),
            avoid = args.stringList("avoid", 4),
            stage = IntentStage.CONFIRMED,
        )
        val created = deps.createWork(
            CreateWorkRequest(
                title = title,
                type = type,
                rawRequest = args.optString("rawRequest").trim().ifBlank { oneLiner },
                intent = intent,
            ),
        ) ?: return ToolResult.Error("创建失败：宿主没有返回作品信息。")

        return ToolResult.Ok(
            JSONObject()
                .put("ok", true)
                .put("title", created.title)
                .put("id", created.id)
                .put(
                    "instruction",
                    "作品已创建。告诉用户：「《" + created.title + "》已经建好了，" +
                        "接下来可以在课堂里生成总纲、再开写」。不要编造进度。",
                )
                .toString(),
        )
    }
}

private fun JSONObject.stringList(key: String, max: Int): List<String> {
    val array = optJSONArray(key) ?: return emptyList()
    val out = ArrayList<String>(minOf(array.length(), max))
    for (i in 0 until array.length()) {
        if (out.size >= max) break
        val value = array.optString(i).trim()
        if (value.isNotBlank()) out += value
    }
    return out
}

/** 把领域对象转成工具用的快照；放在这里避免工具层依赖整个 store。 */
fun snapshotOf(
    projectId: ProjectId,
    title: String,
    typeLabel: String,
    intent: WorkIntent,
    units: List<Pair<Int, UnitStatus>>,
    wordsWritten: Int,
): WorkSnapshot {
    val total = units.size
    val ready = units.count { it.second == UnitStatus.READY }
    val next = units.filter { it.second != UnitStatus.READY }.minByOrNull { it.first }?.first
    return WorkSnapshot(
        id = projectId.value,
        title = title,
        typeLabel = typeLabel,
        oneLiner = intent.oneLiner,
        genre = intent.genre.ifBlank { typeLabel },
        stage = intent.stage.name,
        totalUnits = total,
        readyUnits = ready,
        nextUnitIndex = next,
        words = wordsWritten,
        targetWords = intent.target?.words,
    )
}
