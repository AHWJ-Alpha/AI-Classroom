# AI Classroom 4.3.0

> 这一版修的是两个真机上「怎么点都不动」的问题：**长篇写到一半永久卡住**，以及**连总纲都生成不出来**。
> 两个都不是网络问题，也不是模型问题，是状态机和校验顺序的 bug。

---

## 一、写到一半就永久卡住

### 现象

一节目标 1875 字、上限 2250 字。模型两段写了 2364 字，但两段都没有声明「本段收尾」。
之后点「继续生成」——**一次模型都不调，直接报错**，反复点、重启 App 都一样。

### 根因

`SceneContinuation` 里这条判断：

```kotlin
if (draft.totalChars > TextCount.acceptMax(req.plan.unitTarget))
    return Result.NeedsAttention("篇幅超出目标且尚未自然收束，草稿已保留", ...)
```

这个条件**一旦命中就永久成立**：

- 字数只增不减，所以「超上限」永远为真；
- 「是否收尾」只由模型自己在 JSON 里写 `finished`，代码不会替它决定；
- 而 `NeedsAttention` 不重置草稿，恢复时又复用同一个候选。

三者叠加 = 死锁。更糟的是 `DraftStore.invalidate()` 与 `removeDraft()` 在生产代码里
**零调用**，UI 也没有「丢弃草稿」的入口，用户没有任何逃生路径。

### 修复

| 改动 | 位置 |
|---|---|
| 超上限时先**强制收束一次**：`mustFinish=true`、每段限 120 字，让模型把当前阶段收尾 | `SceneContinuation.kt` |
| 连这次也失败才 `invalidate` 草稿、换新候选重写 | 同上 |
| 分段数 / 调用数 / 连续纠正次数达上限时同样作废候选，不再留死草稿 | 同上 |
| `mustFinish` 判定预留 1.5 倍余量，不会等到最后一段才发现已经超了 | 同上 |

### 真机验证

修复前一直卡死的那本（`模拟`，8 节）：

| | 修复前 | 修复后 |
|---|---|---|
| 第 7 节状态 | `GENERATING`，2364 字，2 段 `finished=false` | `COMMITTED` |
| 点「继续」 | **0 次模型调用** → 直接失败 | **3 次调用** → 正常提交 |
| 全书 | 6/8，`Stalled` | **8/8 READY，workVersion 8** |
| 正文 | — | 第 7 节 **8434 字**、第 8 节 **9161 字** |

---

## 二、连总纲都生成不出来

### 现象

点「生成总纲」直接报错，红字是一长串：

> 单元缺少结束条件，无法判断是否完成：第1段；单元缺少结束条件，无法判断是否完成：第2段；……
> （175 个字符，同一句话重复八遍）

### 根因

`ClassroomService.plan()` 的判定顺序反了：

```kotlin
val parsed = PlannedProjectParser.parse(...)   // ← 这里已经跑了最严的校验
if (!parsed.ok) {
    return PlanResult.Invalid(...)             // ← 直接 return
}
if (skeletonFirst) {                           // ← 「分批补细节」在这里，永远跑不到
    ... 分批补 goal / completionCriteria ...
}
```

`OutlineValidator` 要求**每个单元都必须有 goal + completionCriteria**，
而 `PlannerBatch` 的设计前提恰恰是「第一次只要骨架（标题），之后每次只补一批」。

**两段代码的前提互相矛盾**，结果是分批机制这条唯一的救场路径永远不会执行。

更麻烦的是提示词也在教模型走另一条路：

- `[SIZE_BUDGET]`：「如果内容写不完，**就减少细节**而不是截断 JSON」
- `[VALIDATION_RULES]`：「每个单元**都必须**有非空 goal 和至少一条 completionCriteria」

长内容下 token 紧张，模型最自然的「减少细节」就是砍掉 `completionCriteria`。
砍了 → 整体作废 → 点一次失败一次。

### 修复

| 改动 | 位置 |
|---|---|
| `OutlineValidator` 加 `Stage.SKELETON / FINAL`：骨架阶段只查结构（空总纲、id/序号重复、依赖越界、自依赖、成环） | `OutlineValidator.kt` |
| `plan()` 先补细节，再做成品校验；结构性错误在骨架阶段也照拦 | `ClassroomService.kt` |
| 某一批补写失败不再让整次规划作废，用标题兜底生成最小可用的目标与结束条件 | `PlannerBatch.fallback()` |
| 提示词改成分层取舍：序号/标题/依赖必写，目标与完成条件可留空等程序补 | `PlannerPrompt.kt` |
| 报错合并同类问题：「8 个单元缺少结束条件（第 1、2…8 段）」+ 一句该怎么办 | `PlanMessages.summarize` |

---

## 三、单节生成会烧掉额度

点「生成这一节」，某一节失败后引擎会**无限重选同一节**，每轮跑一次完整生成（2~4 次模型调用），
直到撞上单次任务上限 200。真机事件表里留下过「超过单次任务的单元上限 200」这条记录。

根因是 `RunEngine` 的 `onlyUnitId` 分支直接读 `units`，而不是过滤过 `skipped` 的 `candidates`。

**修复**：改用 `candidates`；同时让 `Stalled` 的说明带上「哪几节失败、为什么失败」，
不再只说「还有 N 个单元无法开始」。

---

## 四、进度不再被打回

`ClassroomService.run()` 每次开跑都无条件把 `DRAFT_READY` 打回 `PLANNED`，
抵消了恢复逻辑里「有草稿就保留进度」的设计。用户看到的是「待生成 0 字」，以为进度没了。

**修复**：`UnitExecutor.nextReadyUnit` 现在会挑 `DRAFT_READY`，引擎直接复用同一候选
（够字数就组装提交，不够就接着写），不再需要打回重置。

---

## 五、解析容错

| 模型输出 | 旧行为 | 新行为 |
|---|---|---|
| `{"spec":{...,"units":[...]}}` | `总纲里没有 units` | 能读到 |
| `以下是总纲 [JSON]：{...}` | `规划 JSON 无法解析`（把 `[JSON]` 当数组起点） | 正常解析 |
| `dependsOn: [11]`（序号越界） | **静默丢弃**，悄悄改变生成顺序 | 明确报错 |
| 没写 `unitCount` | 拿模型自己写了几个当用户要求 | 回退到本次要求 |

---

## 六、验证

### 自动化

```
classroom  419 项  0 失败
plugin     196 项  0 失败
app         62 项  0 失败
合计       677 项  全绿
```

比 4.1.2 的 665 项新增 12 项，全部针对本轮修复：

- `PlannerSkeletonTest`（14 例）：骨架阶段放行、成品阶段拦截、结构错误仍拦、
  `unitCount` 回退、spec 内嵌 units、依赖越界报错、报错文案合并
- `SceneContinuationOverflowTest`（4 例）：超上限强制收束、收束失败换候选、
  纠正上限作废候选、正常写完不浪费调用
- `SingleUnitRunTest`（8 例）：单节失败不重试、单节成功不连带、停滞说明带原因、
  `DRAFT_READY` 可被选中

### 真机

设备 vivo V2454DA（Android 17 / API 37），覆盖安装后：

1. 打开修复前卡死的《模拟》项目 → 第 7 节显示「待保存 · 已保存 2 段 · 正文 2364 字」
2. 点「继续生成」→ 3 次模型调用 → 第 7 节提交（8434 字）
3. 第 8 节接着写完（9161 字）→ 界面显示「全部完成」
4. 存档确认：8/8 READY、`workVersion 8`、`lifecycle READY`

---

## 七、已知限制

- 单节目标支持 1～20000 字；达到分段或调用预算仍不够时会停下并标记待处理，不会假装完成。
- 规划阶段「模型返回空 units」这类问题仍需要重新规划一次，程序无法凭空补出单元列表。
- 本节修复聚焦「卡死」与「整体作废」，以下已知问题**不在本版范围**：
  - 点「生成总纲」偶发没反应（`ExistingWorkPolicy.KEEP` 吞掉入队请求）
  - 一个 run 写多节时检查点只保留最后一节
  - release 包仍使用调试证书签名
  - `androidTest` 源码树编译失败，实机回归入口不可用
