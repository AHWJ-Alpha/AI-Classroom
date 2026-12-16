# AI Classroom 全面技术分析（基线 4.1.2 / versionCode 49 / HEAD c9c040d）

> 本文是**当前工作区的静态 + 实测审计**，目的是给后续修 bug 提供一张可执行的地图。
> 所有行号基于本次实际读取的源码；所有「实测」结论都附了命令与输出。
> 分析日期：2026-12-16。工作区干净（`git status --porcelain` 为空）。

---

## 0. 一句话结论

这是一个**领域层做得很扎实、宿主层欠债严重**的项目：`feature-classroom` 有 393 个测试、租约/幂等/事务边界设计正确；但 `app` 模块（24,064 行、占全仓 56%）把 UI、工具注册、存档、HTTP、记忆生成全塞进一个 8,996 行的 `MainActivity.kt`，由此派生出大部分 P0/P1 问题。当前有 **6 条 P0**（1 条阻断构建、2 条数据安全、3 条可被 AI 触发的数据外泄/消耗），全部改动量都不大。

**先修这 6 条**，再谈重构。

---

## 1. 项目概览

### 1.1 技术栈

| 项 | 值 |
|---|---|
| 形态 | Android 本地优先 AI 课堂 / 小说创作 / 场景续写 App |
| 语言 / UI | Kotlin 2.0.20 · Jetpack Compose 1.7.4 · Material3 1.3.0 |
| 构建 | AGP 8.6.1 · Gradle 9.0.0 · JDK 24.0.2 · compileSdk 35 · minSdk 26 |
| 存储 | 本地 JSON 单文档（`classroom_store.json` + `ai_classroom_14_classes.json`）+ SharedPreferences |
| 模型 | OpenAI 兼容 Chat Completions（SSE 流式）+ 视觉 + TTS + 生图 |
| 插件 | Rhino 1.7.14 JS 沙箱 + 声明式 `ui.json` 协议 |

### 1.2 模块与规模（实测）

| 模块 | main 行数 | test 行数 | 测试数 | 说明 |
|---|---:|---:|---:|---|
| `:app` | 24,064 | 917 | 76 | 宿主 UI + 工具注册 + 存档 + HTTP |
| `:feature-classroom` | 8,581 | 8,144 | 393 | 课堂/场景/小说生成引擎（纯 JVM） |
| `:feature-exam` | 4,692 | 0 | 0 | 考试 + 工具契约 + 生图 + 通用 HTTP |
| `:feature-plugin` | 4,574 | 3,368 | 196 | 插件包 + Rhino 沙箱 + UI 协议 |
| `:feature-tools-fs` | 591 | 0 | 0 | 文件工具 |
| `:feature-tools-net` | 567 | 0 | 0 | 网络工具 |
| **合计** | **43,069** | **12,429** | **665** | |

依赖方向是干净的：`fs`/`net` → `exam`（借 `ToolHandler` 契约），`plugin` 与 `classroom` 独立，`:app` 是唯一组装点。

**最大的结构问题**：`:app` 占 56%，且其中 `MainActivity.kt` 一个文件 8,996 行 / 77 个 `@Composable` / 161 个函数，零单测覆盖。

### 1.3 构建与测试现状（实测）

```powershell
.\gradlew.bat :app:assembleDebug --offline
# BUILD SUCCESSFUL in 7s → app-debug.apk 37.9 MB, versionCode 49, versionName 4.1.2

.\gradlew.bat :feature-classroom:test :app:testDebugUnitTest :feature-plugin:test --offline
# BUILD SUCCESSFUL in 18s
# app 76 / feature-classroom 393 / feature-plugin 196，failures=0 errors=0 skipped=0
```

**665 个测试全绿**，这是项目最强的资产。但：

```powershell
.\gradlew.bat :app:compileDebugAndroidTestKotlin --offline
# > Task :app:compileDebugAndroidTestKotlin FAILED
# e: SceneHostDeviceTest.kt:30:71  Unresolved reference 'reviewer'.
# e: SceneHostDeviceTest.kt:30:129 Unresolved reference 'ReviewerInput'.
# BUILD FAILED in 34s
```

→ **实机回归入口已死**（见 P0-1）。

```powershell
.\gradlew.bat :app:assembleRelease --offline
# > Task :app:lintVitalAnalyzeRelease FAILED
# Could not download lint-gradle-31.6.1.jar: No cached version available for offline mode
```

→ release 构建强依赖 lint 全量依赖，无网/镜像不全时直接挂（不是代码问题，但是真实交付风险）。

### 1.4 编译告警（`--rerun-tasks` 实测）

| 类别 | 内容 |
|---|---|
| 已弃用 API | `Icons.Filled.Send` / `ArrowBack` / `MenuBook` → 应改 `Icons.AutoMirrored.*`（4 处） |
| 已弃用 API | `LocalLifecycleOwner`（应移到 `lifecycle-runtime-compose`）、`WebSettings.saveFormData`、`URL(String)` |
| Gradle | "Deprecated Gradle features were used, making this build incompatible with **Gradle 10**"（3 条，全部来自 AGP 8.6.1 内部） |
| 增量编译 | `Could not close incremental caches in feature-exam/feature-plugin/build/kotlin/...`（偶发，重跑即过；建议修 bug 前先 `clean`） |

---

## 2. 架构与真实数据流

### 2.1 两套互不相干的存档

```
对话存档    filesDir/ai_classroom_14_classes.json   ← 课堂列表、消息、考试、记忆卡片、config（含 API Key）
课堂存档    filesDir/classroom/store.json           ← 项目、规格、总纲、单元、正文版本、事实、状态、草稿、事件
                     ↑ 靠 EventOutbox + 每 2.5s 轮询投递 同步
```

这是**大部分数据一致性问题的根源**：删项目要级联删事件、投递要防重复、界面保存要防覆盖，全部围绕这两套存档打补丁。

### 2.2 「用户请求生成一节」的真实链路

```
ClassroomScreen.onStart
  → ClassroomRunManager.start()                       app/classroom/ClassroomRunManager.kt:97
  → ClassroomRunWorker.schedule()  OneTimeWork + enqueueUniqueWork(KEEP)   :234
  → Worker.doWork()                                    ClassroomRunWorker.kt:53
      ├ setForeground(...)                             :60
      ├ ClassroomSourceResolver.resolve()              ← 用项目自己的来源对话取 baseUrl/apiKey
      ├ ClassroomService.run(forceLease=true)          ClassroomService.kt:490
      │   ├ autoSyncSource → ClassroomSourceSync.sync  （拍快照 + 注册角色 + 内容真变才标 STALE）
      │   ├ RunRecovery.cleanupStale()                 ← 清死执行者，token+1
      │   ├ RunLease.acquireForProject(force=true)     ← 项目级互斥，token = 项目内 max+1
      │   ├ 事务内把 GENERATING/REVIEWING/DRAFT_READY 打回 PLANNED   :574-582
      │   └ RunEngine.run()                            RunEngine.kt:70
      │        └ UnitExecutor.execute()                UnitExecutor.kt:79
      │             ├ 续租 + validateForProject        :86-93
      │             ├ SCENE  → executeScene()          :273  分段生成 + 草稿落盘 + 心跳 30s
      │             └ 其它   → 单次整节生成            :132  无草稿、截断即失败
      │             └ proposePatch() 状态提取          :415
      │             └ UnitCommitter.commit()           UnitCommitter.kt:39   ← 唯一正式写入点
      ├ ClassroomNotify.show("任务结束")               :152
      ├ 非正常结束 → EventOutbox.enqueue(...)          :158-188
      └ ClassroomDelivery.deliverPending()             :191
```

**事务边界只有两个**：
1. **提交事务**（`UnitCommitter`）：正文版本 + 状态补丁 + 检查点 + 单元状态 + 项目 workVersion + 版本清单 + 草稿 COMMITTED —— 全有或全无。
2. **收尾事务**（`RunFinalizer`）：run 终态 + 项目 lifecycle + 事件入队。

草稿分段各自独立事务，**不属于**提交事务 —— 这是刻意的（万字一节要多次调用、中断可续）。

### 2.3 状态机

| 枚举 | 值 | 生产代码实际会写的 |
|---|---|---|
| `RunPhase` | SPECIFYING / PLANNING / GENERATING / COMMITTING | PLANNING（仅 plan-only Worker）、GENERATING、COMMITTING；**SPECIFYING 从不写** |
| `RunStatus` | QUEUED / RUNNING / PAUSE_REQUESTED / PAUSED / WAITING_INPUT / COMPLETED / CANCELLED / RETRY_WAIT / FAILED | 除 RETRY_WAIT / FAILED 外都有 |
| `UnitStatus` | PLANNED / GENERATING / REVIEWING / REVISING / DRAFT_READY / READY / STALE / FAILED | 只写 PLANNED / DRAFT_READY / READY / STALE；**另外 4 个是死值** |
| `DraftPhase` | GENERATING / ASSEMBLED / PATCHING / READY_TO_COMMIT / COMMITTED / INVALIDATED | INVALIDATED 从不写（`invalidate()` 生产零调用） |

死值不是洁癖问题：`RunRecovery.STUCK_UNIT` 里 4 个状态有 3 个永远不会出现，UI 的「失败」色/文案不可达。

---

## 3. 缺陷总表

> 分级：**P0** = 阻断构建 / 丢数据 / 密钥或隐私外泄；**P1** = 用户可见的功能失效或成本失控；**P2** = 体验/性能/可维护性。

### 3.1 P0（6 条，先修）

| # | 缺陷 | 位置 | 触发 | 影响 |
|---|---|---|---|---|
| **P0-1** | `androidTest` 编译失败：`SceneHostDeviceTest.kt:30` 调用已被删除的 `PromptTemplates.reviewer()` / `ReviewerInput` | `app/src/androidTest/.../SceneHostDeviceTest.kt:20-37` | 任何 `assembleAndroidTest` / `am instrument` | 实机回归入口完全失效；`testInstrumentationRunner` 指向的 `SceneTestInstrumentation` 无法构建。`75af8d1`「删净审查残留」漏了 androidTest 这一个调用方 |
| **P0-2** | release APK 用 **Android 通用调试证书**签名 | `app/build.gradle.kts:27` 硬编码 `signing/ai-classroom-2x.jks` | 每次 release 构建 | 该 jks 与 `~/.android/debug.keystore` **逐字节相同**（SHA256 `051959…2B33`），密码 `android`，subject `CN=Android Debug`。已发布的 3.3.5 / 4.0.0 / 4.0.1 / 4.0.2 / 4.0.3 全部如此。私钥全世界都有 → 可被同包名替换；Google Play 直接拒收。**仓库里另有一把正当的 `ai-classroom-developer.jks` 从未被使用** |
| **P0-3** | `onlyUnitId` 分支无视 `skipped` → 单节失败重试到 200 次 | `feature-classroom/.../exec/RunEngine.kt:93-98` | 单节生成遇到解析失败/截断/状态提取失败 | `candidates` 过滤了 skipped，但 `onlyUnitId` 分支直接读 `units` → 每轮重跑一次完整生成（2~4 次模型调用）→ 直到 `executed >= 200`。**真机「点一下单节，额度哗哗掉」最可能的来源**。全仓测试对 `onlyUnitId` 零覆盖 |
| **P0-4** | 存档根节点形状未校验 → 静默清空全部正文 | `feature-classroom/.../store/FileClassroomStore.kt:97-105` | 存档被截成 `[]` / `"..."` / `123`（语法合法、形状错误） | `JsonParser` 接受任意根；`asObject()` 返回空 map → 20 张表全部读成空，**不触发** `preserveCorruptFile()`；下一次任意写入即原子覆盖唯一副本 → 正文永久丢失。现有测试只覆盖语法坏文件 |
| **P0-5** | 三条 AI 可控的外泄 / 越权链 | 见下 | 一次提示词注入 | ①`web_allow_domain`（`WebTools.kt:428-461`）AI 可自行把任意域名加入白名单，无用户确认，确认框文案不含域名；配合 `web_act` 的 `js` 动作（`WebTools.kt:320-337`）可读 cookie/登录态外发。②`config_set_base_url`（`ConfigTools.kt:97-111`）AI 可把 baseUrl 改成任意主机 → 下一次请求把真实 API Key 以 `Authorization: Bearer` 发过去；确认框只显示工具名，**看不到新地址**。③`plugin_install`（`PluginInstallTool.kt:92`）一律 `replace=true` 且不检查 `SYSTEM_IDS` → AI 可覆盖内置 `music`/`immersive` 插件；manifest 声明的 19 项权限（含 `dialogs.readAll` + `http.request`）从不展示给用户 |
| **P0-6** | API Key 明文 + `allowBackup=true` 无规则 | `MainActivity.kt:8095`（对话 JSON 的 `config.apiKey`）、`:7917`（prefs `image_api_key`）、`AndroidManifest.xml:39` | 任何一次云备份 / 取证 | 无 `EncryptedSharedPreferences`、无 Keystore、无 `dataExtractionRules` → 全部明文进 Google Drive 备份 |

### 3.2 P1

#### 数据与一致性

| # | 缺陷 | 位置 |
|---|---|---|
| P1-1 | `FileClassroomStore` 只有一半方法带 `@Synchronized`（`deleteProject`/`deleteRun`/`draft`/`saveDraft`/`saveSummary`/`saveManifest`/`saveEvent` 等 13 个缺失），`depth` 非 volatile → Worker 持事务时 UI 线程的写入可能只改内存**永不落盘**，且事务回滚时被静默丢弃 | `FileClassroomStore.kt:256,377,405-442` |
| P1-2 | 检查点按 `runId` 存 → 一个 run 提交 3 节，只留第 3 节的 checkpoint；第 1、2 节的 workVersion/checksum/幂等键永久丢失 | `FileClassroomStore.kt:122,394` |
| P1-3 | `UnitCommitter` 用 `check()` 当控制流：`clearForCommit` 返回 `StaleInput`/`StaleExecutor` 是**正常业务结果**，却抛 `IllegalStateException` → 两层事务回滚 → 已写好的整节作废 | `UnitCommitter.kt:255-258` |
| P1-4 | `SceneContinuation` 的 `failStreak>=3` / `totalChars>acceptMax` 会锁死单元，而 `resume` 只要 inputVersion 不变就复用同一候选，`DraftStore.invalidate()` / `removeDraft()` 生产零调用、UI 也没有「放弃草稿」入口 → **该节对该项目永久不可写** | `SceneContinuation.kt:92,96,286` |
| P1-5 | Worker 调用 `eventIdOf` 时**不传 workVersion**（缺省 0）→ 所有 PAUSED/CANCELLED/FAILED 事件 id 都是 `projectId|0|TYPE` → 该项目一生只弹一张同类型卡 | `ClassroomRunWorker.kt:174` |
| P1-6 | `deleteProject` 漏删 `events` / `learning` / `attempts`（attempts 键是 UUID，过滤条件永远不命中）→ 删除项目后仍往对话里投递历史卡片 | `FileClassroomStore.kt:256-284` |
| P1-7 | `run()` 每次开跑无条件把 `DRAFT_READY` 打回 `PLANNED`，抵消了 `RunRecovery` 里「有草稿就保留进度」的设计 → 暂停→继续后显示「待生成 0 字」并从头重写 | `ClassroomService.kt:574-582` |
| P1-8 | 三条恢复路径策略互不一致：`recover()` 保草稿、`cleanupStale()` 无条件 PLANNED、`recoverProject()` 完全不看 `hasActiveExecutor`；后两条中 `recoverProject`/`markCancelled` 生产零调用 | `RunRecovery.kt:37,115,152,176` |

#### 宿主 / 后台任务

| # | 缺陷 | 位置 |
|---|---|---|
| P1-9 | `applyPermissions` 对已包装的 handler 再包一层 → 改一次权限规则，ASK 级工具弹 N 次窗，最坏 N×120s 挂起（`awaitUser` 单槽 `pending` 会被后一层覆盖） | `MainActivity.kt:1533` + `PermissionGate.kt:114-121` |
| P1-10 | `ExistingWorkPolicy.KEEP` + `planOnly` 先落 `QUEUED` 再入队 → 入队被吞则留下永久孤儿 run → `isPlanning()` 恒 true → **规划按钮永久失效**，重启无效 | `ClassroomRunWorker.kt:242-263` |
| P1-11 | 通知 id 全局共用 4201；`cancel` 的 `PendingIntent` requestCode 固定为 1 → 多项目并发时互相覆盖、取消错项目；前台服务又用 `10000+hash` → 同一次运行出现两条通知 | `ClassroomNotify.kt:24,69,79,136` |
| P1-12 | 首次 `setForeground`（`:60`）未包 `runCatching`（`:119` 包了）→ Android 12+ 后台启动 FGS 抛异常时直接落到 `catch(Throwable)`，run 标 WAITING_INPUT 且**用户看不到任何通知**；Android 15 `dataSync` 6 小时上限无处理 | `ClassroomRunWorker.kt:60-66` |
| P1-13 | 主线程整档读写：首次 `store.load()`、每次 `persist()`（`saveMerged` 先 load 再写 = 解析两遍）、每 2.5s 的 `deliverPending` | `MainActivity.kt:516,552,2194` |
| P1-14 | 取消不产生结果卡：`CancellationException` 分支在 `try` 的正常返回路径之外，事件入队永远执行不到 | `ClassroomRunWorker.kt:158-188 vs 205` |
| P1-15 | 租约 TTL 30 分钟 < 最坏调用链 36 分钟（4 模型 × 3 次 × 180s），且非 SCENE 路径**没有心跳** → 一次慢响应后 `validateForProject` 判过期，整节作废 | `UnitExecutor.kt:50` + `ClassroomService.kt:31` |
| P1-16 | `ClassroomRunManager.paused`/`cancelRequested` 只 `set(true)` 从不复位，`control` 与 `notify()` 是死代码；`start()` 的 `policy`/`apiKey` 参数完全未使用 | `ClassroomRunManager.kt:44-59,151-191` |
| P1-17 | 文件导出的「分享」必然静默失败：`file_paths.xml` 只暴露 `images/`，而 `write_file` 落在 `exports/` → `FileProvider.getUriForFile` 抛异常被 `runCatching` 吞掉 | `file_paths.xml:5-7` + `MainActivity.kt:4224` |
| P1-18 | 系统权限三档（`sys:*`）**没有任何执行点消费**，是纯 UI；`granted.values.all{}` 会把「只给粗定位」误判成拒绝；`everAskedCaps` 不落盘 → 永久拒绝后永远显示「可申请」但系统静默不弹 | `MainActivity.kt:659-675`、`SystemCapability.kt:126-139` |
| P1-19 | 8 个敏感权限（相册/定位/麦克风/相机/通讯录/日历）声明了但**零消费者** | `AndroidManifest.xml:23-33` |

#### 生成引擎

| # | 缺陷 | 位置 |
|---|---|---|
| P1-20 | 非 SCENE 路径（NOVEL/TEACHING/GAL）单次调用整节、零草稿持久化、`FinishReason.Length` 直接失败 → 提示词要求「不少于 3000 字」，供应商默认 4096 token 时必然截断；中途断网则已生成内容全丢。**四种类型能力严重不对等** | `UnitExecutor.kt:119-121,205-207`、`PromptTemplates.kt:44-51` |
| P1-21 | TEXT_GAL 整条链路未接线：`UnitContentParser` 解析 `choice` 时丢弃 `condition`/`effects`；无 `UnitContent → StoryGraph` 构建器；`PlaySession`/`StoryGraphValidator` 生产零调用；阅读器只追加 `optionId` 不推进 `currentNodeId`/`variables` | `UnitContentParser.kt:82-87`、`gal/*` |
| P1-22 | 幂等键在非 SCENE 路径恒失效（`revisionId` 每次新生成）；`sourceHash`/`checksum` 用 `String.hashCode()` 而非内容指纹（SCENE 用的是 SHA-256，两套口径并存） | `UnitExecutor.kt:123,248,258` |
| P1-23 | `SseInterpreter` 三个隐患：同一 choice 同时追加 `delta.content` 与 `message.content`（兼容服务会重复）；非 JSON 的 `data:` 行被当正文拼接；`sawTerminator()` 无人调用 → 无终止标记的正常 EOF 被当成功 | `SseInterpreter.kt:46-52,77-79,127` |
| P1-24 | `expectJson` 的 `structuredPayload = if (request.expectJson) null else null`（两分支相同，未完成的死表达式）；结构化只靠提示词 + 事后 `StructuredPayload.extract` | `HttpModelGateway.kt:71` |
| P1-25 | `RunFinalizer` 用陈旧 project 快照回写 `updateProject(project.copy(...))` → 覆盖期间提交推高的 `workVersion` | `RunFinalizer.kt:49` |
| P1-26 | 预算/作者规则/受众/reviewPolicy/runMode 全是死字段：`ProjectSpec.budget` 只序列化不生效、`authorRules` 从不进任何提示词 | `Project.kt:67-81` |

#### 插件与工具

| # | 缺陷 | 位置 |
|---|---|---|
| P1-27 | Rhino 超时对 **ReDoS 完全失效**（实测 2000ms 预算下 `/(a+)+$/` 跑 44.5s 未中断）；**无内存上限**（实测深递归 1.9s OOM）；宿主阻塞调用期间的超时也不生效 | `JsSandbox.kt:44-46` |
| P1-28 | 单插件一把 `invocationLock`：UI provider 卡住 → 同一插件的 prompt 钩子排队 → 用户点发送后界面卡住 | `PluginRuntime.kt:45,112-130,180-191` |
| P1-29 | 阻塞 JS 跑在 `Dispatchers.Default`（池大小 = CPU 核数）→ 几个 ticker 就能让全 app 协程饥饿 | `PluginEventBus.kt:52`、`PluginUiDriver.kt:27` |
| P1-30 | 自定义工具可覆盖内置工具并绕过总开关：`BUILTIN_TOOL_NAMES` 漏了 `web_*`/`video_*`/`media_*`/`plugin_install`/`send_image`/`write_file`，且 `registerCustomTools` 注册在 `gateTools` **之后**，`register` 同名覆盖 → 被覆盖的是已套好闸门的 handler | `CustomToolSpec.kt:49-59`、`MainActivity.kt:1501-1519` |
| P1-31 | `UniversalCaller.download()` 把用户凭据发给**服务端返回的任意 URL**；`ImageHttp`/`UniversalHttp` 默认 `followRedirects=true` 且带认证头 | `UniversalCall.kt:251-262`、`ImageHttp.kt:138` |
| P1-32 | `UniversalCall.resolveAsync` 用 `Thread.sleep(1000)` 在 `suspend` 函数里轮询（≤300s），协程取消完全无效 | `UniversalCall.kt:147` |
| P1-33 | `UniversalHttp.readCapped` 每 16KB 就把整个已读缓冲全量 `JsonValue.parse` 一次 → 40MB 流式响应是 O(n²) 重解析 | `UniversalHttp.kt:104-136` |
| P1-34 | **9 份独立 JSON 实现**，语义不一致：深度限制只有 `MiniJson` 有（64 层）；尾随逗号只有 `feature-tools-net` 容忍；`NaN/Inf` 在 plugin 写 `"0"`、在 MiniJson 写 `null`；`feature-plugin/Json` 无深度限制（实测 8000 层 StackOverflowError）。结果：模型给的同一份非法 JSON 在不同工具里命运不同 | 见 §5.1 |
| P1-35 | `app/util/JsonExt.kt:15` 的 `escapeJson` **不转义 `\t`**（`\r` 直接删）→ 消息/工具描述含 Tab（代码块、表格常见）时请求体非法 → 严格解析器返回 400。这条在工具注册链上（`toolsJsonOf`） | `JsonExt.kt:15`、`Api.kt:80-83` |

#### 能力包

| # | 缺陷 | 位置 |
|---|---|---|
| P1-36 | WebView 无 cookie 隔离（进程级 `CookieManager` 持久化）、未显式 `setAllowFileAccess(false)`/`setAllowContentAccess(false)`、0.01 alpha 全屏层可能吞触摸 | `WebCaptureEngine.kt:223-274` |
| P1-37 | `NowPlaying.refresh()` 在非主线程 `CountDownLatch.await(3s)`；`MediaNotificationListener.onNotificationPosted` 在**主线程**做 `Icon.loadDrawable` + `Bitmap.createBitmap` | `NowPlaying.kt:213-228`、`MediaNotificationListener.kt:40-79` |
| P1-38 | `MediaDebugHarness`/`WebSelfTest`/`VideoSelfTest` 等验收代码留在 `src/main`；`web_selftest`/`video_selftest` 无 `BuildConfig.DEBUG` 闸门 → release 包可被 adb 触发并写白名单 | `MainActivity.kt:1539-1578` |

### 3.3 P2（摘要）

| 领域 | 问题 |
|---|---|
| 性能 | `AndroidHttpTransport` 无界 cachedThreadPool 且取消回调节点复用同池；`PluginUiRenderer` 的 `uiBindings()` 在主线程组合期解析；`ClassroomScreen` 每秒对所有项目查 WorkManager 并强制重组；插件 user-image 无尺寸限制全量 decode |
| 正确性 | `SseInterpreter` 重复拼接；`ContentCodec.decodeBlock` 静默丢块（缺 id 的块整段消失）；`SceneContinuation` 重复检测过严（短句复现被打回）；`DraftStore.append` 摘要序号用列表位置而非 `segment.index`；`PromptTemplates.VERSION = 1` 从不递增 |
| 资源 | `PluginPackage.of` 绕过 8MB/16MB 限额（reload 会把用户 30MB 图片读进内存）；`PluginKvStorage` 无大小/键数上限、非原子读改写；`UniversalHttp` 40MB 响应峰值 >100MB |
| 交互 | 300ms 防抖窗口内切课堂会丢作答；`speakText` 每调用新建 Scope + 固定文件名；`pixeltext` 字模只支持 `0-9 : .` |
| 语义 | `RunOutcome.Completed` 与落盘的 `WAITING_INPUT/NEEDS_ATTENTION` 矛盾（跳过单元却报「已完成」）；`skipped` 原因只进事件摘要不进 `run.error`，UI 显示不出「哪几节为什么没写」 |
| 安全细节 | `WebDomains` 后缀匹配可被 `com` 之类条目整体放行；`PluginUiRenderer.resolveHostMediaAsset` 只做前缀检查不拒绝 `..`；`host.storageGet/Put` 不校验 `storage` 权限 |

---

## 4. 测试盲区

665 个测试全绿是强项，但**执行器的分类型分支与恢复矩阵基本是空的**：

| 盲区 | 现状 | 后果 |
|---|---|---|
| `RunEngine.onlyUnitId` | **0 测试** | P0-3 藏在这里 |
| `RunEngine` 的 `NetworkInterrupted` / `maxUnitsPerRun` / `RunFinalizer` 被租约挡掉 | 无 | 三条关键路径无保护 |
| `UnitExecutor` 的 TEACHING / TEXT_GAL | 16 例全是 NOVEL，9 例全是 SCENE | P1-20/P1-21 无端到端覆盖 |
| `SceneContinuation` 的 `NeedsAttention` 五种出口 | 只测 Assembled / Paused | P1-4 的永久锁死无测试 |
| `applyPatch` 六种变更 | 只测 `SetEmotion` | `AdjustStress`/`LearnFact`/`SetRelationship` 语义无覆盖 |
| `RevisionImpact` 正向触发 | 只测「首次不标记」 | 「正文变了 → 下游 STALE」核心行为无测试 |
| 存储层并发 | 只并发测 `createProject`（有 `@Synchronized`） | P1-1 测不到 |
| 多节 run 的 checkpoint | 所有提交测试都只提交 1 节 | P1-2 无测试 |
| `load()` 形状错误 | 只测语法坏文件 | P0-4 无测试 |
| Worker 那种「不传 workVersion」的调用形态 | 无 | P1-5 无测试 |
| `feature-exam` / `feature-tools-fs` / `feature-tools-net` | **0 个测试文件** | 生图、通用 HTTP、路径守卫、网络工具全裸奔 |
| `MainActivity.kt`（8,996 行） | 76 个 app 测试全部绕开它 | 覆盖率为零的主文件 |

---

## 5. 工程化与文档一致性

### 5.1 构建配置

| 项 | 现状 | 风险 |
|---|---|---|
| Gradle 9.0.0 + AGP 8.6.1 + Kotlin 2.0.20 | 三者都**超出官方兼容范围**（KGP 2.0.20 支持到 Gradle 8.8；AGP 8.6.1 官方搭配 8.7） | 能跑，但已被 Gradle 判为「不兼容 Gradle 10」；三条告警全部来自 AGP 内部，只能升 AGP 消掉 |
| `kotlinOptions { jvmTarget }` | `app` 用旧 DSL，其余 5 个模块已迁移到 `compilerOptions` | 纯风格漂移，AGP 9 将移除 |
| `isMinifyEnabled = false` | release 完全不做 R8 / 无 `shrinkResources`；`proguard-rules.pro` 92 字节空文件 | release 29.8 MB。**注意**：开 R8 前必须先补 Rhino 反射与 JSON 的 keep 规则，否则插件系统静默崩 |
| 签名配置在 configuration 阶段做文件 IO | `localKeystore.isFile` / `localPasswordFile.readText()` / `file(signingPath).isFile` | 实测：`touch` 密码文件后 `--configuration-cache` 仍「Reusing configuration cache」→ 换钥匙/改密码被忽略；密码明文进 configuration-cache 序列化产物 |
| `api` vs `implementation` | `feature-tools-fs`/`feature-tools-net` 用 `implementation` 依赖 `:feature-exam`，但公开签名 `registerFileTools(registry: ToolRegistry)` 泄漏了 exam 类型 | 目前没炸只因 `:app` 自己同时依赖 exam，属巧合掩盖的配置错误 |
| 协程未显式声明 | `:app` 有 20 个文件 import `kotlinx.coroutines`，但 build 文件里没有该依赖 | 靠 compose/work 传递进来，上游一改就编译失败 |
| 无 version catalog | `gradle/libs.versions.toml` 不存在，版本号硬编码在 6 个 build 文件里，`coroutines:1.8.0`、`junit:4.13.2` 各写两遍 | 重复维护 |

### 5.2 测试框架三套并存

`feature-classroom` 用 JUnit5 Platform、`feature-plugin` 用 JUnit4、`app` 用 JUnit4、`androidTest` 用裸 `Instrumentation()`（无 JUnit 注解、无 runner、无报告）。

另：`app/src/test/.../WriteFileToolTest.kt` 里声明的类是 `class MessageFilesTest`，且类体测的是 `toMessageJson()/toMessages()`（存档 files 字段往返），与 `WriteFileTool` 无关 —— 改名漏改。

### 5.3 文档不一致（18 处，摘要）

| 文档 | 声明 | 实际 |
|---|---|---|
| `README.md:5,7,11,108` | 4.1.1 | **4.1.2 / 49**；且缺 4.1.2 章节与版本记录条目（`releases/AI-Classroom-4.1.2.md` 早已存在） |
| `SCENE_续写接线与验证记录.md:78` | 版本 4.1.0 / 47 | 4.1.2 / 49 |
| 同上 `:37` | 课堂 358 / App 36 项 | 393 / 76（另有 plugin 196） |
| 同上 `:60-63` | 2 条实机 PASS | androidTest 编不过，**当前 HEAD 上不可复现**；描述的「完整正文审查」链路已在 `75af8d1` 删除 |
| `UI_AUDIT.md:20` | 37 / 3.3.0 | 49 / 4.1.2 |
| `UI_AUDIT.md:5,28,225` | MainActivity 3749 行、唯一源文件 | **8,996 行**、74 个 main 源文件、7 个模块 |
| `UI_REFACTOR_REPORT.md:18` | 3925 行 | 8,996 行 |
| 6 份 `AI-Classroom_4.1.0_*.md`（2,899 行） | 基线 46、目标 47、目标版本 4.1.0 | 49 / 4.1.2；v3 还写着「本轮不增加导出」，而 4.1.2 恰恰交付了导出 |
| `scripts/Verify-ReleaseSigning.ps1:2,11` | build-tools 36.1.0、证书 `07c9af…`（developer.jks） | 只有 34.0.0 / 37.0.0；实际全是 `4fffa5…`（Android Debug）→ **脚本从写下那天起就没跑通过**，也正因如此 P0-2 一直没被发现 |
| `scripts/Publish-3.3.0.ps1` | 发布 v3.3.0、`git add` MainActivity 单文件 | 完全不可用 |

**这 6 份提示词文档现在构成风险**：任何人（或 AI）读它们会得到「当前 46 / 目标是 47」的错误前提。建议移入 `docs/prompts/` 并加过期说明。

### 5.4 仓库体积

| 目录 | 磁盘 | tracked | 结论 |
|---|---:|---:|---|
| `shots/` | 1,286.9 MB | 0 | ✅ 已忽略（1428 个 PNG 验证截图） |
| `releases/` | 887.6 MB | 69 | ⚠️ **32 个 APK 共 500.3 MB 仍在库里**（1.x–2.5.x 时代的 debug 包，`*.apk` 规则加入前就 commit 了） |
| `app/` | 591.5 MB | — | 绝大部分是 `app/build/` |
| `video/` | 175.7 MB | 0 | ✅ 已忽略 |
| `design-preview/` | 131.8 MB | 0 | ⚠️ 被忽略，但 `UI_REFACTOR_REPORT.md:10` 把它当交付物引用 → clone 下来的人拿不到 |
| `build/` `.evidence/` `backup_migration/` `.tmp_aa/` | 66 / 65 / 41 / 20 MB | 0 | ✅ 已忽略 |
| `.git` | 58.5 MB | — | 98.9% 是单个 pack，装的基本全是历史 APK |
| `build_log.txt` / `build_release.log` | 13.8 KB | **各 1** | 🔴 应忽略却已跟踪；`.gitignore` 只单独忽略了 `emulator.log`，缺 `*.log` 与 `.agents/` |

**总计被跟踪 ≈ 532 MB，其中 94% 是历史 APK。**

### 5.5 代码健康度（实测扫描）

| 指标 | 结果 |
|---|---|
| `TODO` / `FIXME` / `HACK` / `XXX` | **0 处**（全仓，含 md/js/ps1） |
| `GlobalScope` | **0 处** |
| 字面空 `catch {}` | **0 处** |
| `@Suppress` | 8 处（其中 1 个是 WebView 必须的 `SetJavaScriptEnabled`） |
| `!!` | 222 处，**main 源集仅 21 处**（最高单文件 3 处），其余全在测试 |
| `runBlocking` | 3 处真实调用：1 个 debug-only 自测、2 个是自研同名桥接 `BlockingSuspend`（建议改名 `awaitWithTimeout` 避免误读） |
| `Thread.sleep` | 2 处：1 个 debug-only，1 个**生产**（`UniversalCall.kt:147`） |
| `catch (Exception/Throwable)` | 92 处 / 38 文件，其中**真正静默无日志**的 7 处（`NowPlaying.kt` 4 处、`ImageProbe.kt:180`、`CustomToolSpec.kt:80` 有注释说明） |

**这是健康的分布。** 唯一遗憾：0 个 TODO 意味着遗留问题没有任何「路标」——P0-1 那种「删了 API 忘了调用方」的问题本可以靠一条 TODO 避免。

---

## 6. 修复路线图

### 第 1 批：止血（改动量小、收益最高，建议一次做完）

1. **修 `androidTest` 编译**（P0-1）：删 `probeMmmReview()` 与 `reviewer`/`ReviewerInput` 引用；保留 `testBlockedTransportCancellationReturnsBeforeReadTimeout`（它验证 `AndroidHttpTransport` 取消语义，仍有价值）。
2. **换签名钥匙**（P0-2）：`app/build.gradle.kts:27` 改指 `signing/ai-classroom-developer.jks` + `keystore-password.txt`；删除 `ai-classroom-2x.jks`（它是公开的 debug keystore 副本）；debug 走默认 debug.keystore 并接受「debug 不能覆盖 release」这一正常事实。
3. **修 `onlyUnitId`**（P0-3）：`RunEngine.kt:95` 改 `candidates.firstOrNull {...}`；`RunOutcome` 增加 `PartiallyCompleted` 或 `skipped` 非空时不返回 `Completed`。**同时补一条测试**。
4. **存档形状校验**（P0-4）：`load()` 要求根是 `Json.Obj` 且 `schemaVersion` 存在，否则走 `preserveCorruptFile()`；20 张表逐条 `runCatching` 并记录坏条目数。
5. **封三条外泄链**（P0-5）：`web_allow_domain` 加用户确认或直接删除；`config_set_base_url` 提到 ASK 且确认框显示新旧 host；`plugin_install` 拒绝覆盖 `SYSTEM_IDS` 并把 `manifest.permissions` 原样展示。
6. **密钥与备份**（P0-6）：`EncryptedSharedPreferences` 或 Keystore 包一层；`allowBackup=false` 或加 `dataExtractionRules` 排除存档与 prefs。
7. **权限闸门幂等**（P1-9）：`applyPermissions` 改成「从原始 handler 表重建」；`awaitUser` 按 toolCallId 排队而非单槽 `pending`。

### 第 2 批：数据正确性

8. 检查点改按 `unitId` 存（或 `runId#unitId`）+ `deleteRun` 级联删（P1-2）。
9. `UnitCommitter.kt:257` 的 `check()` 改成正常返回 `CommitResult.Rejected`（P1-3）。
10. 草稿生命周期加出口：`failStreak>=3` 时自动换 `candidateId`，或 UI 加「放弃本节重写」按钮（P1-4）。
11. Worker 的 `eventIdOf` 传 `workVersion`（P1-5）；`deleteProject` 补删 `events`/`learning`/`attempts`（P1-6）。
12. `FileClassroomStore` 统一同步策略：要么全 `@Synchronized`，要么 `ReentrantLock` + `depth` 改 `ThreadLocal`（P1-1）。
13. 统一三条恢复路径成一个带 policy 枚举的 `recover()`，删死代码（P1-8）。

### 第 3 批：宿主与后台任务

14. WorkManager：`planOnly` 先入队成功再落 run；`_running` 改按 projectId 的 map；KEEP 命中时回写界面（P1-10）。
15. 通知 id 改 `4201 + projectId.hashCode()`；cancel 的 requestCode 用 projectId；两处 `setForeground` 都包 `runCatching` 并降级（P1-11/P1-12）。
16. 主线程 IO 全部 `withContext(Dispatchers.IO)`；`deliverPending` 改 WorkManager 周期任务（P1-13）。
17. `file_paths.xml` 增加 `<files-path name="exports" path="exports/"/>`（P1-17）。
18. 租约 TTL 与调用链对齐，非 SCENE 路径也加心跳（P1-15）。

### 第 4 批：生成引擎

19. **把非 SCENE 路径接到 `SceneContinuation` 的分段机制上** —— 这是 P1-20 的根治，也是「四种类型能力不对等」的根治。目标：SCENE 与非 SCENE 只在提示词与块白名单上不同。
20. TEXT_GAL 接线或明确下线（P1-21）—— 不要留一个「生成了 choice 但玩不了」的半成品。
21. `SseInterpreter` 修三处；`expectJson` 的死表达式清掉（P1-23/P1-24）。

### 第 5 批：插件与工具

22. Rhino 加**墙钟硬超时**（独立线程 + `Future.get`）+ 内存观察者；provider 与逻辑脚本分开锁（P1-27/P1-28）。
23. 阻塞 JS 从 `Dispatchers.Default` 移到独立 `newFixedThreadPoolContext`（P1-29）。
24. `registerCustomTools` 注册前 `registry.find(name) != null` 直接拒绝；保留名单改成「内置名全集 + 前缀全集」（P1-30）。
25. `download()` 加同源判断；默认关闭重定向（P1-31）。
26. **JSON 统一**：以 `MiniJson` 为蓝本（有深度限制、读写对称、NaN 处理明确）替换另外三份；补 `escapeJson` 的 `\t` 与控制字符转义（P1-34/P1-35）。这能一次性消掉一整类「模型给的参数在某些工具里能过、某些报错」的疑难。

### 第 6 批：工程化与文档

27. README 更新到 4.1.2 + 补 4.1.2 章节；`SCENE_*`/`UI_AUDIT`/`UI_REFACTOR_REPORT` 加「历史快照」标注；6 份提示词移入 `docs/prompts/`。
28. `scripts/Verify-ReleaseSigning.ps1` 修 build-tools 路径与期望指纹（或按第 1 批换钥匙后保持 `07c9af…`）。
29. `git rm --cached releases/*.apk`；`.gitignore` 加 `*.log`、`.agents/`；删 `build_log.txt`/`build_release.log`。
30. Gradle：wrapper 降到 8.7（最低风险）或升 AGP 8.13+（正解但要重测）；`app` 补 `kotlinx-coroutines-core` 声明、迁到 `compilerOptions`；`feature-tools-*` 的 exam 依赖改 `api`。
31. 验收代码（`VideoSelfTest`/`WebSelfTest`/`MediaDebugHarness`）移入 `src/debug`；`web_selftest`/`video_selftest` 加 `BuildConfig.DEBUG` 闸门。
32. **开 R8 之前**先补 Rhino 反射与 JSON 的 keep 规则。

### 不建议动的部分

- `FsPathGuard` 的规范化顺序（先 canonicalize 再判包含）—— 正确，含 Windows junction 处理。
- `HostFacade` 的统一 `guarded` 模板 —— 除 `storageGet/Put` 漏校验外正确。
- `PluginUiParser` 的语义 token + 全有或全无策略 —— 设计意图明确，改动会破坏「插件不能越出设计语言」的保证。
- `UniversalJsonPath` 只取值不求值 —— 克制是对的。
- `RunLease` 的项目级互斥 + fencing token 单调 —— 设计正确，问题只在 TTL 与心跳。

---

## 7. 附：关键实测命令

```powershell
# 构建与测试
.\gradlew.bat :app:assembleDebug --offline                          # BUILD SUCCESSFUL in 7s
.\gradlew.bat :feature-classroom:test :app:testDebugUnitTest :feature-plugin:test --offline
                                                                    # 665 tests, 0 failures
.\gradlew.bat :app:compileDebugAndroidTestKotlin --offline          # FAILED: 2 unresolved reference
.\gradlew.bat :app:assembleRelease --offline                        # FAILED: lintVitalAnalyzeRelease (offline)

# 签名（P0-2 证据）
(Get-FileHash 'signing/ai-classroom-2x.jks').Hash
(Get-FileHash "$env:USERPROFILE\.android\debug.keystore").Hash
# → 两者同为 0519592246D69E61497D0689D9315FFB2FE89A665E3F9CC154C3DCDCD1F32B33
# signing/keystore-2x-password.txt 内容 = "android"

# 体积
git count-objects -vH                     # size-pack: 56.76 MiB
git ls-files '*.apk' | wc -l              # 32（共 500.3 MB）

# 代码健康度
grep -rn "TODO\|FIXME\|HACK\|XXX" --include=*.kt app/src feature-*/src | wc -l   # 0
grep -rn "GlobalScope" --include=*.kt app/src feature-*/src | wc -l              # 0
```

---

*本报告未修改任何源码。唯一副作用是构建产物（`app/build/`、`build/reports/`，均已被 `.gitignore` 忽略）。*
