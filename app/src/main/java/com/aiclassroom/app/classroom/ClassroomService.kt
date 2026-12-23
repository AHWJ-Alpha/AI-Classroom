package com.aiclassroom.app.classroom

import android.content.Context
import com.aiclassroom.classroom.commit.UnitCommitter
import com.aiclassroom.classroom.domain.*
import com.aiclassroom.classroom.exec.RunControl
import com.aiclassroom.classroom.exec.RunEngine
import com.aiclassroom.classroom.exec.RunOutcome
import com.aiclassroom.classroom.exec.Regeneration
import com.aiclassroom.classroom.exec.RunRecovery
import com.aiclassroom.classroom.exec.UnitExecutor
import com.aiclassroom.classroom.gateway.FinishReason
import com.aiclassroom.classroom.gateway.ModelPolicy
import com.aiclassroom.classroom.gateway.ModelRequests
import com.aiclassroom.classroom.query.ProjectContext
import com.aiclassroom.classroom.gateway.ModelMessage
import com.aiclassroom.classroom.gateway.ModelRequest
import com.aiclassroom.classroom.plan.OutlineValidator
import com.aiclassroom.classroom.plan.PlannedProjectParser
import com.aiclassroom.classroom.plan.PlanMessages
import com.aiclassroom.app.util.latestMemoryCards
import com.aiclassroom.classroom.prompt.PlannerBatch
import com.aiclassroom.classroom.prompt.PlannerPrompt
import com.aiclassroom.classroom.repository.ClassroomStore
import com.aiclassroom.classroom.store.FileClassroomStore
import java.io.File

/**
 * 课堂的宿主装配：存储、网关、执行器、编排器都在这里接起来。
 *
 * 刻意不持有 Compose 状态：任务生命周期不能被界面决定。
 * 界面（阶段 G）只调用这里的方法并观察返回值。
 */
private const val LEASE_TTL_MS = 30 * 60 * 1000L

class ClassroomService(
    private val appContext: Context,
    /** 对外可见：取消落盘等收尾逻辑需要同一时钟。 */
    val clock: () -> EpochMillis = { System.currentTimeMillis() },
    /**
     * 仓库实例由 [ClassroomServiceProvider] 统一提供。
     *
     * 每个页面各建一份 FileClassroomStore 时，两个实例各持一份内存快照，
     * 后台提交的内容会被页面的旧快照写回覆盖 —— 这是会真正丢数据的。
     */
    val store: ClassroomStore = ClassroomServiceProvider.store(appContext),
    /** 测试可注入模拟连接，生产仍使用唯一的真实网关装配。 */
    private val gatewayFactory: (ModelPolicy, String) -> com.aiclassroom.classroom.gateway.ModelGateway = ClassroomGatewayFactory::create,
    /**
     * 自动同步来源设定。
     *
     * 由宿主注入：取数需要读来源对话的 config/files/记忆，那部分只在 app 层。
     * 传 null 时跳过（测试与无宿主的场景）。
     */
    private val autoSyncSource: ((ProjectId) -> Unit)? = null,
) {

    /** 应用启动时调用一次：把上次遗留的「生成中」状态收拾干净。 */
    fun recover(): RunRecovery.Report = RunRecovery.recover(store, clock())

    fun projects(): List<ClassroomProject> = store.projects().sortedByDescending { it.updatedAt }

    /**
     * 某个对话自己的项目。
     *
     * 未关联的旧项目不在这里出现 —— 它们需要显式关联，不能被当前对话顺手接管。
     */
    /** 删除项目及其全部关联数据（不可恢复，调用方必须先确认）。 */
    fun deleteProject(projectId: ProjectId) = store.deleteProject(projectId)

    fun projectsOf(sourceConversationId: String): List<ClassroomProject> =
        projects().filter { it.sourceConversationId == sourceConversationId }

    /** 全部项目：包含其他对话的、以及未关联的旧项目。 */
    fun allProjects(): List<ClassroomProject> = projects()

    /**
     * 调整单元方向或加注释。
     *
     * 只影响这个单元之后的生成：已提交的正文不动，但会标为 STALE ——
     * 因为约束变了，之前的内容不再能宣称「符合当前设定」。
     */
    fun updateDirective(
        projectId: ProjectId,
        unitId: UnitId,
        goalOverride: String?,
        notes: String,
    ) {
        store.transaction {
            val unit = store.unit(unitId) ?: return@transaction
            require(unit.projectId == projectId)
            val cleanGoal = goalOverride?.trim()?.takeIf { it.isNotBlank() }
            val cleanNotes = notes.trim()
            if (unit.directive?.goalOverride == cleanGoal && unit.directive?.notes.orEmpty() == cleanNotes) {
                return@transaction
            }
            val directive = UnitDirective(cleanGoal, cleanNotes, clock())
            val next = directive.takeUnless { it.isEmpty }
            val status = if (unit.status == UnitStatus.READY) UnitStatus.STALE else unit.status
            store.upsertUnit(unit.copy(directive = next, status = status))
            store.project(projectId)?.let {
                store.updateProject(it.copy(updatedAt = clock()))
            }
        }
    }

    fun isPlanning(projectId: ProjectId): Boolean = store.runs(projectId).any {
        it.phase == RunPhase.PLANNING && it.status in setOf(RunStatus.QUEUED, RunStatus.RUNNING)
    }

    fun createProject(
        title: String,
        type: ProjectType,
        rawRequest: String,
        /** 来源对话 id：项目归属靠它，不靠「当前打开的是哪个」。 */
        sourceConversationId: String? = null,
        sourceDisplayName: String? = null,
        /**
         * 作品意图。从对话里 `classroom_propose` 出来的草案由用户确认后传进来；
         * 手动新建的项目可以不传，之后在课堂页补。
         */
        intent: WorkIntent? = null,
    ): ClassroomProject {
        val now = clock()
        val project = ClassroomProject(
            id = ProjectId.new(),
            title = title,
            type = type,
            lifecycle = ProjectLifecycle.DRAFT,
            createdAt = now,
            updatedAt = now,
            sourceConversationId = sourceConversationId,
            sourceDisplayNameSnapshot = sourceDisplayName,
            binding = if (sourceConversationId != null) BindingStatus.BOUND else BindingStatus.UNBOUND,
            // 传进来的意图视为用户已确认（它是从草案卡片点「就按这个建」来的）。
            intent = intent?.copy(
                stage = IntentStage.CONFIRMED,
                confirmedAt = now,
                updatedAt = now,
            ) ?: WorkIntent(),
        )
        store.createProject(project)
        // 原始需求立刻落库：之后规划再改也回得到用户最初的话。
        store.saveSpec(
            ProjectSpec(
                projectId = project.id,
                version = 1,
                rawRequest = rawRequest,
                topic = "",
                goals = emptyList(),
                audience = "",
                language = "zh",
                style = "",
                expectedLength = "",
                unitCount = 0,
                runMode = RunMode.CONFIRM_OUTLINE,
                reviewPolicy = ReviewPolicy.STANDARD,
                hardConstraints = emptyList(),
                authorRules = emptyList(),
                publicWorld = "",
                createdAt = now,
            ),
        )
        return project
    }

    /** 规划结果。 */
    sealed interface PlanResult {
        data class Success(val unitCount: Int) : PlanResult
        data class Invalid(val problems: List<String>) : PlanResult
        data class Failed(val reason: String) : PlanResult
    }

    /** 阅读进度：重启后回到上次那一节。 */
    fun readerProgress(projectId: ProjectId) = store.readerProgress(projectId)

    fun saveReaderProgress(projectId: ProjectId, unitId: UnitId, workVersion: Int) {
        store.saveReaderProgress(
            ReaderProgress(
                projectId = projectId,
                workVersion = workVersion,
                unitId = unitId,
                offset = 0,
                updatedAt = clock(),
            ),
        )
    }

    /** 已发布版本号（新到旧）。 */
    fun workVersions(projectId: ProjectId): List<Int> =
        com.aiclassroom.classroom.domain.ManifestResolver.versions(store, projectId)

    /**
     * 正在写的这一节：把草稿里已通过校验的分段按序拼起来。
     *
     * 只用于阅读展示，不进入正式作品：它没有经过整节审查与提交，
     * 项目检索、讨论与版本清单都不会读它。
     */
    fun draftContent(projectId: ProjectId, unitId: UnitId): com.aiclassroom.classroom.domain.UnitContent? {
        val draft = store.draft(projectId, unitId) ?: return null
        if (draft.segments.isEmpty()) return null
        val unit = store.unit(unitId)
        return com.aiclassroom.classroom.domain.UnitContent(
            unitId = unitId,
            planVersion = unit?.officialVersion ?: 0,
            title = unit?.chapter.orEmpty(),
            blocks = draft.segments.sortedBy { it.index }.flatMap { it.blocks },
            events = draft.segments.sortedBy { it.index }.flatMap { it.events },
            unresolvedItems = emptyList(),
        )
    }

    /** 按版本读某一节；旧项目没有清单时返回 Legacy。 */
    fun revisionAt(projectId: ProjectId, unitId: UnitId, workVersion: Int?) =
        com.aiclassroom.classroom.domain.ManifestResolver.revisionAt(
            store = store, projectId = projectId, unitId = unitId, workVersion = workVersion,
        )

    /**
     * 从正式作品里取相关片段，供对话讨论使用。
     *
     * 只读已提交的 revision（不读草稿、不调模型）；取不到就返回空。
     */
    fun projectContext(
        projectId: ProjectId,
        question: String,
        maxExcerpts: Int = 3,
        authorView: Boolean = true,
    ): ProjectContext? =
        com.aiclassroom.classroom.query.ProjectRetrieval.forProject(
            store = store,
            projectId = projectId,
            question = question,
            maxExcerpts = maxExcerpts,
            authorView = authorView,
        )

    /** 当前对话下可讨论的项目（用于消歧：多个项目并存时不要偷偷选最后一个）。 */
    fun discussableProjects(sourceConversationId: String): List<ClassroomProject> =
        projectsOf(sourceConversationId)

    // ---------- 作品意图 ----------

    /** 读一个项目的意图；旧项目没有时返回空意图（stage=DISCUSSING）。 */
    fun intentOf(projectId: ProjectId): WorkIntent =
        store.project(projectId)?.intent ?: WorkIntent()

    /**
     * 更新意图。
     *
     * 只有 [confirmed] 为真时才把 stage 推到 CONFIRMED 并记确认时间 ——
     * 草案（对话里 propose 出来的）不落库，也就不该走到这里。
     */
    fun updateIntent(projectId: ProjectId, intent: WorkIntent, confirmed: Boolean = false): Boolean =
        store.transaction {
            val project = store.project(projectId) ?: return@transaction false
            val now = clock()
            val next = intent.copy(
                stage = when {
                    confirmed -> IntentStage.CONFIRMED
                    intent.stage == IntentStage.DISCUSSING -> IntentStage.PROPOSED
                    else -> intent.stage
                },
                confirmedAt = if (confirmed) now else intent.confirmedAt,
                updatedAt = now,
            )
            store.updateProject(project.copy(intent = next, updatedAt = now))
            true
        }

    /**
     * 给对话用的「本对话在写什么」摘要。
     *
     * 每次对话请求都会带上它 —— 这是「对话知道有这个课堂」的唯一入口。
     * 项目多时只给一行一个，不展开；一个都没有时返回空串。
     */
    fun worksBriefFor(sourceConversationId: String, maxItems: Int = 6): String {
        val bound = projectsOf(sourceConversationId).take(maxItems)
        if (bound.isEmpty()) return ""
        return buildString {
            bound.forEach { project ->
                append("- 《").append(project.title).append("》")
                val intent = project.intent
                if (intent.oneLiner.isNotBlank()) append("：").append(intent.oneLiner)
                append(" · ").append(project.type.label)
                val units = store.units(project.id)
                if (units.isNotEmpty()) {
                    val done = units.count { it.status == UnitStatus.READY }
                    append(" · ").append(done).append("/").append(units.size).append(" 节")
                    if (done == units.size) append("（已完成）")
                } else {
                    append(" · 还没规划")
                }
                intent.target?.words?.let { append(" · 目标 ").append(it).append(" 字") }
                appendLine()
            }
        }.trim()
    }

    /**
     * 拍一张来源上下文快照。
     *
     * 只由调用方传入**已经整理好的**内容（人格、世界书、资料、事实边界），
     * 宿主负责从对话里取；这里不做「猜」的解析，也不碰凭据。
     */
    fun saveSnapshot(
        projectId: ProjectId,
        mentorName: String,
        mentorPrompt: String,
        userAlias: String,
        viewMode: String,
        activeCharacterId: String?,
        publicWorldBook: String,
        authorWorldBook: String,
        characters: List<SnapshotCharacter>,
        materials: List<SnapshotMaterial>,
        facts: List<com.aiclassroom.classroom.domain.SnapshotFact>,
        historyThroughIndex: Int,
        sourceConversationId: String?,
    ): ContextSnapshot {
        val previous = store.latestSnapshot(projectId)
        val snapshot = ContextSnapshot(
            id = SnapshotId.new(),
            projectId = projectId,
            version = (previous?.version ?: 0) + 1,
            sourceConversationId = sourceConversationId,
            createdAt = clock(),
            mentorName = mentorName,
            mentorPrompt = mentorPrompt,
            userAlias = userAlias,
            viewMode = viewMode,
            activeCharacterId = activeCharacterId,
            publicWorldBook = publicWorldBook,
            authorWorldBook = authorWorldBook,
            // 首次创建时由宿主映射来源角色卡；之后的快照沿用同一批项目角色，
            // 不能因为来源改卡就换一套 id，否则人物状态会串。
            characters = characters.ifEmpty { previous?.characters.orEmpty() },
            materials = materials,
            historyThroughIndex = historyThroughIndex,
            facts = facts,
        )
        store.saveSnapshot(snapshot)
        // 人物也要真正注册进项目：否则状态校验那一侧不认识他们，
        // 提示词里写着有这些人，校验却按空集合处理。
        com.aiclassroom.classroom.domain.CharacterRegistration.register(
            store = store,
            projectId = projectId,
            characters = snapshot.characters,
        )
        return snapshot
    }

    /**
     * 同步来源设定：拍一张新快照，并把已完成的单元保守标记为待复查。
     *
     * 只由用户显式触发 —— 来源改了什么不会自动改写正在跑的任务。
     */
    fun syncSource(
        projectId: ProjectId,
        mentorName: String,
        mentorPrompt: String,
        userAlias: String,
        viewMode: String,
        activeCharacterId: String?,
        publicWorldBook: String,
        authorWorldBook: String,
        characters: List<SnapshotCharacter>,
        materials: List<SnapshotMaterial>,
        facts: List<com.aiclassroom.classroom.domain.SnapshotFact>,
        historyThroughIndex: Int,
        sourceConversationId: String?,
    ): Pair<ContextSnapshot, Int> {
        val snapshot = saveSnapshot(
            projectId = projectId,
            mentorName = mentorName,
            mentorPrompt = mentorPrompt,
            userAlias = userAlias,
            viewMode = viewMode,
            activeCharacterId = activeCharacterId,
            publicWorldBook = publicWorldBook,
            authorWorldBook = authorWorldBook,
            characters = characters,
            materials = materials,
            facts = facts,
            historyThroughIndex = historyThroughIndex,
            sourceConversationId = sourceConversationId,
        )
        // 只在「设定真的变了」时才把已完成单元标成待复查。
        // 以前无条件标：而 run() 每次开始生成前都会自动同步一次快照，
        // 于是每按一次「生成」，所有写好的节全变成「待重写」，
        // 用户看到的就是「一生成进度就没了」。
        // 快照内容与上一张完全一致时，正文并没有失配的理由，不该标。
        val changed = sourceSettingsChanged(store.latestSnapshot(projectId), snapshot)
        val stale = if (changed) {
            com.aiclassroom.classroom.exec.Regeneration.markReadyStale(store, projectId)
        } else {
            0
        }
        if (stale > 0) {
            store.project(projectId)?.let {
                store.updateProject(it.copy(lifecycle = ProjectLifecycle.NEEDS_ATTENTION, updatedAt = clock()))
            }
        }
        return snapshot to stale
    }

    /**
     * 生成规格与总纲。成功后写入规格 v2、总纲 v1，并把每个单元建成 PLANNED。
     *
     * 这一步不改正文，也不消耗生成预算 —— 用户在总览里看到单元后才会点「开始生成」。
     */
    suspend fun plan(
        projectId: ProjectId,
        policy: ModelPolicy,
        apiKey: String,
        desiredUnits: Int = 8,
    ): PlanResult {
        val project = store.project(projectId) ?: return PlanResult.Failed("项目不存在")
        // 已有规划或正文不可由重复点击规划覆盖，保留稳定的单元 ID 与版本引用。
        if (store.units(projectId).isNotEmpty()) return PlanResult.Success(store.units(projectId).size)
        // 场景里要能写台词，就必须有可引用的角色。项目没绑人物卡时，
        // 用对话里的讲师名与用户称呼生成两个参与者，否则模型只能把对白写成转述。
        ensureSceneParticipants(projectId)

        val rawRequest = store.latestSpec(projectId)?.rawRequest.orEmpty()
        if (rawRequest.isBlank()) return PlanResult.Failed("没有原始需求")

        // 总字数决定节数：写「30 万字」时按默认 8 节摊出 37500 字/节，
        // 超过单节上限 20000 会被直接拒绝。先把节数按默认单节目标摊开，
        // 再交给规划器去出总纲（30 万字 → 场景 75 节 / 小说 50 节）。
        val effectiveUnits = LengthPlan.suggestUnitCount(rawRequest, project.type, desiredUnits)

        val gateway = gatewayFactory(policy, apiKey)
        // 单元多时先要骨架，细节随后分批追问：一次写完所有单元的目标必然被输出上限截断，
        // 正确做法是分几次写、由程序合并，而不是让模型少写细节。
        val skeletonFirst = effectiveUnits > PlannerPrompt.BATCH
        // 规划之前先确保讨论要点就绪：记忆卡片是后台异步生成的，带延迟，
        // 规划跑得比它快时卡片还没生成，规划器就只看得到那一句话。
        // 这里补一次同步摘要（不写回记忆卡片，只保证这一次规划看得见）。
        val discussion = discussionOf(projectId, gateway, policy, apiKey)
        val call = gateway.complete(
            ModelRequests.fromPolicy(
                policy = policy,
                messages = listOf(
                    ModelMessage(
                        ModelMessage.Role.USER,
                        PlannerPrompt.build(
                            rawRequest = rawRequest,
                            type = project.type,
                            desiredUnits = effectiveUnits,
                            snapshot = store.latestSnapshot(projectId),
                            // 用户通常先在对话里把设定聊清楚，再来课堂说一句「按我们聊的写」。
                            // 规划看不到讨论记录就只能重新发明一套，与讨论结果脱节。
                            discussion = discussion,
                        ),
                    ),
                ),
                expectJson = true,
            ),
        )
        if (call.error != null) return PlanResult.Failed("调用失败：" + call.error)
        if (call.finishReason is FinishReason.Length) return PlanResult.Failed("规划输出被截断")

        // 骨架阶段只做结构校验：模型此时本来就只被要求写标题，
        // 如果这里就要求 goal/completionCriteria 齐全，会整体作废，
        // 而「分批补细节」恰恰排在它后面 —— 那等于分批机制永远跑不到。
        // 成品校验（goal/criteria/单元数）放到补完之后再做。
        val parsed = PlannedProjectParser.parse(
            raw = call.content,
            projectId = projectId,
            rawRequest = rawRequest,
            fallbackUnitCount = effectiveUnits,
            now = clock(),
            stage = if (skeletonFirst) OutlineValidator.Stage.SKELETON else OutlineValidator.Stage.FINAL,
        )
        val spec = parsed.spec
        var outline = parsed.outline
        // 结构性错误（空总纲、依赖成环、id 重复、JSON 坏掉）无论哪一档都必须拦。
        // 字段缺失类问题在骨架阶段不算错，交给下面补。
        val blocking = parsed.problems.filter { it.blocking }
        if (spec == null || outline == null) {
            return PlanResult.Invalid(listOf(PlanMessages.summarize(blocking).ifBlank { "规划输出不可用" }))
        }
        if (blocking.isNotEmpty() && !skeletonFirst) {
            return PlanResult.Invalid(listOf(PlanMessages.summarize(blocking)))
        }
        if (blocking.any { it.code in STRUCTURAL_CODES }) {
            return PlanResult.Invalid(listOf(PlanMessages.summarize(blocking)))
        }

        var placeholderUnits = 0
        if (skeletonFirst) {
            val titles = outline.units.sortedBy { it.index }.map { it.title }
            val details = mutableMapOf<Int, PlannerBatch.UnitDetail>()
            var from = 1
            while (from <= titles.size) {
                val to = minOf(from + PlannerPrompt.BATCH - 1, titles.size)
                val detailCall = gateway.complete(
                    ModelRequests.fromPolicy(
                        policy = policy,
                        messages = listOf(
                            ModelMessage(
                                ModelMessage.Role.USER,
                                PlannerBatch.request(rawRequest, project.type, titles, from, to),
                            ),
                        ),
                        expectJson = true,
                    ),
                )
                if (detailCall.error == null) {
                    PlannerBatch.parse(detailCall.content, from, to).forEach { details[it.index] = it }
                }
                // 这一批没拿到任何细节（调用失败 / 返回空 / 格式不对）：
                // 用标题兜底，别让整次规划因为一批失败而作废。
                if ((from..to).none { it in details }) {
                    PlannerBatch.fallback(titles, from, to).forEach { details[it.index] = it }
                }
                from = to + 1
            }
            // 分批补细节是「尽力而为」：某一批失败不该让整次规划作废。
            // 补不到的单元用标题兜底，让用户至少能开始写，再在「调整方向」里改。
            outline = outline.copy(
                units = outline.units.map { u ->
                    val d = details[u.index]
                    val goal = d?.goal?.takeIf { it.isNotBlank() } ?: u.goal.takeIf { it.isNotBlank() }
                    val criteria = d?.criteria?.takeIf { it.isNotEmpty() }
                        ?: u.completionCriteria.takeIf { it.isNotEmpty() }
                    if (goal == null || criteria == null) placeholderUnits++
                    u.copy(
                        goal = goal ?: u.title.ifBlank { "第 " + u.index + " 段" },
                        completionCriteria = criteria ?: listOf("这一段写完"),
                    )
                },
            )        }

        // 补完之后才做成品校验：此时还缺字段就是真的缺。
        val finalProblems = OutlineValidator
            .validate(outline, spec, OutlineValidator.Stage.FINAL)
            .blocking
        if (finalProblems.isNotEmpty()) {
            return PlanResult.Invalid(listOf(PlanMessages.summarize(finalProblems)))
        }
        if (placeholderUnits > 0) {
            // 不阻断，但要让用户知道有几节是占位目标，建议手动调整。
            android.util.Log.w(
                "ClassroomService",
                "规划完成：$placeholderUnits 个单元使用了占位目标/结束条件",
            )
        }

        store.transaction {
            store.saveSpec(spec)
            store.saveOutline(outline)
            outline.units.forEach { planned ->
                store.upsertUnit(
                    ClassroomUnit(
                        id = planned.unitId,
                        projectId = projectId,
                        index = planned.index,
                        type = project.type,
                        chapter = planned.title,
                        goal = planned.goal,
                        dependsOn = planned.dependsOn,
                        requiredCharacters = planned.requiredCharacters,
                        completionCriteria = planned.completionCriteria,
                        inputStateVersion = 0,
                        status = UnitStatus.PLANNED,
                    ),
                )
            }
            store.updateProject(
                project.copy(
                    lifecycle = ProjectLifecycle.PLAN_READY,
                    specVersion = spec.version,
                    outlineVersion = outline.version,
                    updatedAt = clock(),
                ),
            )
        }
        return PlanResult.Success(outline.units.size)
    }

    /**
     * 重写待复查的单元。
     *
     * 只把那几节放回队列再跑一轮，其余已完成的单元不受影响；
     * 旧版本不会被删，提交时会标成「被替代」，历史仍可回溯。
     */
    suspend fun regenerateStale(
        projectId: ProjectId,
        policy: ModelPolicy,
        apiKey: String,
        control: RunControl,
        forceLease: Boolean = false,
        runIdentity: RunId? = null,
    ): RunOutcome? {
        val reset = Regeneration.resetStale(store, projectId)
        if (!reset.any) return null
        return run(projectId, policy, apiKey, control, forceLease = forceLease, runIdentity = runIdentity)
    }

    /** 当前项目里待复查的单元数。 */
    fun staleCount(projectId: ProjectId): Int =
        store.units(projectId).count { it.status == UnitStatus.STALE }

    /**
     * 跑一个任务。密钥在执行时才解析，不写进任何课堂数据。
     */
    suspend fun run(
        projectId: ProjectId,
        policy: ModelPolicy,
        apiKey: String,
        control: RunControl,
        /** Worker 传 true：uniqueWork 已保证唯一执行者，可以接管被杀进程留下的租约。 */
        forceLease: Boolean = false,
        runIdentity: RunId? = null,
        /** 只跑这一节：单节生成按钮用；为空时按依赖顺序跑完整项目。 */
        onlyUnitId: UnitId? = null,
    ): RunOutcome {
        // 生成前自动同步来源设定：人格、角色、资料都以来源对话为准。
        // 以前靠界面上的「同步来源设定」按钮，用户不点就永远没有快照，
        // 于是人格是空的、资料检索也没有内容。
        autoSyncSource?.invoke(projectId)
        // 同步之后重建参与者：人格要落到角色档案上，否则提示词里仍然是空的。
        refreshParticipants(projectId)
        ensureSceneParticipants(projectId)

        // 开跑之前先把上次遗留的「生成中 / 草稿待提交」放回队列，
        // 否则那些单元永远不会被重新选中，后面的依赖链会整体卡死。
        // 只恢复当前项目中没有有效执行者的遗留步骤；不能因为启动项目 B
        // 就把项目 A 的 Worker 和已提交检查点重置掉。
        val now = clock()
        val runId = runIdentity ?: RunId.new()

        val units = store.units(projectId)
        // WorkManager 的自动重试复用同一个 WorkRequest ID。不能把旧令牌清零，
        // 否则同一 run 重启后会重新拿到旧 token，破坏接管的单调性。
        val previousRun = store.run(runId)
        store.saveRun(
            GenerationRun(
                id = runId,
                projectId = projectId,
                specVersion = store.latestSpec(projectId)?.version ?: 1,
                outlineVersion = store.latestOutline(projectId)?.version ?: 0,
                phase = RunPhase.GENERATING,
                status = RunStatus.QUEUED,
                totalUnits = units.size,
                startedAt = now,
                updatedAt = now,
                // 冻结本轮策略：中途切换对话/改模型都不影响这次运行。
                frozenProvider = policy.provider,
                frozenPrimaryModel = policy.primaryModel,
                frozenFallbackModels = policy.fallbackModels,
                fencingToken = previousRun?.fencingToken ?: 0,
            ),
        )

        val gateway = gatewayFactory(policy, apiKey)
        val committer = UnitCommitter(store, clock)
        // 任务已落库，现在抢执行权：同一任务同时只能有一个有效提交者。
        val owner = "owner-" + java.util.UUID.randomUUID()
        // 启动前清掉「占着项目但其实已死」的执行者（owner 还在、租约过期），
        // 否则新任务永远拿到 Busy，界面看起来就是点了没反应。
        RunRecovery.cleanupStale(store, projectId, clock())

        val leaseToken = when (val granted = RunLease.acquireForProject(
            store = store,
            projectId = projectId,
            runId = runId,
            owner = owner,
            ttlMillis = LEASE_TTL_MS,
            clock = clock,
            force = forceLease,
        )) {
            is RunLease.Acquired.Granted -> granted.lease.token
            is RunLease.Acquired.Busy -> {
                // 不能静默返回：把原因写进 run，界面与任务卡都能看到「已有任务在跑」。
                store.run(runId)?.let {
                    store.saveRun(
                        it.copy(
                            status = RunStatus.WAITING_INPUT,
                            error = "已有任务正在运行（" + granted.owner + "），稍后再试",
                            updatedAt = clock(),
                        ),
                    )
                }
                return RunOutcome.NeedsAttention(0, "已有任务正在运行，稍后再试")
            }
            is RunLease.Acquired.NotFound -> return RunOutcome.NeedsAttention(0, granted.reason)
        }

        // 取得项目执行权后才恢复单元；此前不能触碰其他仍有效执行者的现场。
        //
        // 只清「生成中」这类中断状态，**不动 DRAFT_READY**：
        // 它表示「草稿已写好、等着提交」，打回 PLANNED 会让界面显示「待生成」、
        // 用户以为进度没了，而 nextReadyUnit 现在已经会挑 DRAFT_READY，
        // 引擎会复用同一候选接着写/直接提交，不需要也不应该重置它。
        store.transaction {
            for (u in store.units(projectId)) {
                if (u.status in setOf(UnitStatus.GENERATING, UnitStatus.REVIEWING, UnitStatus.REVISING))
                    store.upsertUnit(u.copy(status = UnitStatus.PLANNED))
            }
            store.project(projectId)?.let {
                store.updateProject(it.copy(lifecycle = ProjectLifecycle.ACTIVE, currentRunId = runId, updatedAt = now))
            }
        }

        val executor = UnitExecutor(
            gateway = gateway,
            store = store,
            committer = committer,
            clock = clock,
            policy = policy,
            runOwner = owner,
            fencingToken = leaseToken,
            drafts = com.aiclassroom.classroom.repository.DraftStore(store, clock),
            priorTurns = priorTurnsOf(projectId),
            // 完整人格（含一致性规则、边界、世界书、角色卡）一起带进去。
            sourcePersona = sourcePersonaBlock(projectId),
        )
        return try {
            RunEngine(store, executor, control, clock, owner = owner, fenceToken = leaseToken, onlyUnitId = onlyUnitId)
                .run(projectId, runId)
        } finally {
            // 无论正常结束还是被取消都要释放，否则这个任务再也抢不到执行权。
            RunLease.release(store, runId, owner, clock)
        }
    }

    /**
     * 保证场景项目至少有可引用的参与者。
     *
     * 依据来源快照里的讲师名与用户称呼生成两条最小人物档案：只填名字与身份，
     * 人格留空（不替用户编性格）。已有角色时什么都不做。
     */
    /**
     * 来源对话最近的几轮原文。
     *
     * 取最近 6 轮、每轮截 300 字：够模型接上处境，又不会把上下文撑爆。
     * 拿不到对话时返回空，行为与以前一致。
     */
    /**
     * 来源对话里「已经成立的事实」。
     *
     * 优先用记忆卡片（标题 + 摘要）——它们本来就是被总结过的事实，
     * 模型不会把它们当成待续写的台词。只有完全没有卡片时才退回最近几轮原话。
     *
     * 为什么不再默认用原话：对话原文在模型眼里就是一份可续写的对话，
     * 它会把原句搬进正文，甚至接着那几句往下写。
     */
    private fun priorTurnsOf(projectId: ProjectId): List<Pair<String, String>> {
        val room = sourceRoom(projectId) ?: return emptyList()
        // 同一事实可能存了多个版本（用于时间回溯），这里要的是最新版本。
        val cards = latestMemoryCards(room.memoryCards.filter { it.summary.isNotBlank() })
            .sortedByDescending { it.priority }
            .take(8)
            .map { "fact" to (it.title + "：" + it.summary).trim() }
        if (cards.isNotEmpty()) return cards
        // 没有卡片：退回最近几轮，但仍然只取很短的一段。
        return room.messages
            .filter { it.text.isNotBlank() }
            .takeLast(4)
            .map { it.role to it.text.trim().take(150) }
    }

    /**
     * 与用户的讨论记录，整理成要点交给规划器。
     *
     * 优先用记忆卡片（已经被总结过的事实与设定），没有再退回最近的对话原文。
     * 与 priorTurnsOf 的区别：这里要的是「定下来的东西」而不是「最近发生的事」，
     * 所以卡片优先级更高、取的数量也更多。
     */
    private suspend fun discussionOf(
        projectId: ProjectId,
        gateway: com.aiclassroom.classroom.gateway.ModelGateway,
        policy: ModelPolicy,
        apiKey: String,
    ): List<String> {
        val room = sourceRoom(projectId) ?: return emptyList()
        // 记忆卡片够多就直接用：那是后台已经总结好的事实，比现场摘要更准也更省一次调用。
        val cards = latestMemoryCards(room.memoryCards.filter { it.summary.isNotBlank() })
        val hasPending = room.memoryProcessedCount < room.messages.size
        if (!hasPending && cards.size >= 6) {
            return cards.sortedByDescending { it.priority }.take(24)
                .map { (it.title + "：" + it.summary).trim().take(300) }
        }
        // 卡片不够：现场做一次要点摘要。
        // 用户的真实流程是「先在对话里聊清楚，再来课堂说一句按我们聊的写」，
        // 而记忆是后台异步生成的 —— 规划跑得快时卡片还没出来，
        // 不补这一步，规划器就只看得到那一句话。
        return com.aiclassroom.app.classroom.DiscussionDigest.build(
            room = room,
            alreadyDigested = room.memoryProcessedCount,
        ) { system, user ->
            runCatching {
                val call = gateway.complete(
                    ModelRequests.fromPolicy(
                        policy = policy,
                        messages = listOf(ModelMessage(ModelMessage.Role.USER, user)),
                        expectJson = false,
                    ),
                )
                if (call.error != null || !call.transportCompleted) null else call.content
            }.getOrNull()
        }
    }

    /** 来源对话本身：人格、规则、世界书、角色卡都要从它取。 */
    private fun sourceRoom(projectId: ProjectId): com.aiclassroom.app.model.Classroom? {
        val convId = store.project(projectId)?.sourceConversationId ?: return null
        val conversations = runCatching {
            com.aiclassroom.app.readConversationsForBackground(appContext)
        }.getOrDefault(emptyList())
        return conversations.firstOrNull { it.id == convId }
    }

    /**
     * 两张快照的「来源设定」是否真的不同。
     *
     * 只比会影响正文的那几项：人格、称呼、世界书、角色卡、事实、可见性。
     * 不比 historyThroughIndex —— 对话每多一句它就变，但正文不受影响；
     * 拿它当判据会让「每聊一句就整本待重写」。
     */
    private fun sourceSettingsChanged(
        previous: com.aiclassroom.classroom.domain.ContextSnapshot?,
        next: com.aiclassroom.classroom.domain.ContextSnapshot?,
    ): Boolean = sourceSettingsChangedForTest(previous, next)

    companion object {
        /**
         * 无论骨架还是成品阶段都必须拦的结构性错误。
         *
         * 其余（blank-goal / no-criteria / unit-count-mismatch）在骨架阶段不算错：
         * 模型此刻只被要求写标题，分批补细节会把它补齐。
         */
        private val STRUCTURAL_CODES = setOf(
            "empty", "no-units", "no-json", "bad-json",
            "duplicate-id", "duplicate-index", "dependency-cycle",
            "self-dependency", "unknown-dependency",
        )

        /** 供测试直接验证判定逻辑，不依赖整个服务实例。 */
        internal fun sourceSettingsChangedForTest(
            previous: com.aiclassroom.classroom.domain.ContextSnapshot?,
            next: com.aiclassroom.classroom.domain.ContextSnapshot?,
        ): Boolean {
            if (previous == null || next == null) return true
            return previous.mentorName != next.mentorName ||
                previous.mentorPrompt != next.mentorPrompt ||
                previous.userAlias != next.userAlias ||
                previous.publicWorldBook != next.publicWorldBook ||
                previous.authorWorldBook != next.authorWorldBook ||
                previous.characters != next.characters ||
                previous.materials != next.materials ||
                previous.facts != next.facts
        }
    }

    /**
     * 来源对话的完整系统提示词。
     *
     * 课堂不能只搬 mentorPrompt 一个字段：对话真正的人格还包括一致性规则、
     * 回复边界、公开背景、作者世界书与角色卡。只搬一句话，人物的口吻和边界都会走样。
     */
    private fun sourcePersonaBlock(projectId: ProjectId): String {
        val room = sourceRoom(projectId) ?: return ""
        return runCatching { com.aiclassroom.app.util.conversationSystemPrompt(room) }.getOrDefault("")
    }

    /**
     * 用最新快照重建场景参与者。
     *
     * 只在「角色还没有人格」时重建：用户手动改过的人格不能被覆盖。
     */
    private fun refreshParticipants(projectId: ProjectId) {
        val project = store.project(projectId) ?: return
        if (project.type != ProjectType.SCENE) return
        val existing = store.characters(projectId)
        if (existing.isNotEmpty() && existing.any { it.corePersonality.isNotBlank() }) return
        val snapshot = store.latestSnapshot(projectId) ?: return
        // 人格不写进角色卡：它已经由 [SOURCE_PERSONA] 整段注入。
        // 这里只把讲师的名字与身份对齐快照，避免提示词里出现两套称呼。
        val mentorId = existing.firstOrNull()?.id
        store.transaction {
            existing.forEach { stale ->
                val isMentor = stale.id == mentorId
                val name = if (isMentor && snapshot.mentorName.isNotBlank()) snapshot.mentorName else stale.name
                val identity = if (isMentor) "叙述者" else stale.identity.ifBlank { "在场者" }
                if (name == stale.name && identity == stale.identity) return@forEach
                store.saveCharacter(stale.copy(name = name, identity = identity))
            }
        }
    }

    private fun ensureSceneParticipants(projectId: ProjectId) {
        val project = store.project(projectId) ?: return
        if (project.type != ProjectType.SCENE) return
        if (store.characters(projectId).isNotEmpty()) return
        val snapshot = store.latestSnapshot(projectId)
        val names = listOfNotNull(
            snapshot?.mentorName?.takeIf { it.isNotBlank() },
            snapshot?.userAlias?.takeIf { it.isNotBlank() },
        ).distinct().ifEmpty {
            // 没有快照（旧项目或还没同步来源设定）时也要能写对白，
            // 否则提示词要求 speakerId，模型只能把台词塞进叙述。
            listOf("讲师", "对方")
        }
        store.transaction {
            // 只建身份，不写人格：人格统一来自 [SOURCE_PERSONA]（来源对话的系统提示词）。
            // 同一份人格写两遍既浪费上下文，也容易让模型把它当成两个人。
            names.forEachIndexed { index, name ->
                store.saveCharacter(
                    com.aiclassroom.classroom.domain.CharacterProfile(
                        id = com.aiclassroom.classroom.domain.CharacterId(java.util.UUID.randomUUID().toString()),
                        projectId = projectId,
                        name = name,
                        identity = if (index == 0) "叙述者" else "在场者",
                        corePersonality = "",
                        values = "",
                        thinkingStyle = "",
                        speechStyle = "",
                        behaviorRules = emptyList(),
                    ),
                )
            }
        }
    }
}
