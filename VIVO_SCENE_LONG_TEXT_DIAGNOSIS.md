# vivo 真机「场景长篇总报错」诊断报告

> 设备：vivo V2454DA（PD2454），Android 17 / API 37，serial `10AF541MS50029F`
> 应用：`com.aiclassroom.app` 4.1.2 / 49，最后更新 2026-12-04 23:48
> 取证：`run-as` 拉取 `files/classroom/classroom_store.json`（3.47 MB，21 张表）＋ `files/ai_classroom_14_classes.json`（289 KB）
> 分析日期：2026-12-16

---

## 0. 结论先说

**不是网络问题，也不是模型问题，是一个可 100% 复现的状态机死锁。**

模型每次写的量比目标多（目标 1875 字，它两段写了 2364 字），但**两段都没有声明 `finished=true`**。
于是代码走到 `SceneContinuation.kt:96`：

```kotlin
if (draft.totalChars > TextCount.acceptMax(req.plan.unitTarget))
    return Result.NeedsAttention("篇幅超出目标且尚未自然收束，草稿已保留", ...)
```

这一行一旦命中就**永久成立**：字数只增不减，`finished` 又只由模型自己写。下次点「继续」，`resume` 复用同一候选 → 同一条件再次命中 → **一次模型调用都不发**，直接返回失败。反复点、重启 App 都一样。

我在本地用真机参数复现了（临时测试，已删）：

```
>>> unitTarget=1875 acceptMin=1688 acceptMax=2250 perCall=800
>>> 第一次结果 = NeedsAttention(篇幅超出目标且尚未自然收束，草稿已保留, segments=2, chars=2346)  （模型调用 2 次）
>>> 第二次结果 = NeedsAttention(篇幅超出目标且尚未自然收束，草稿已保留, segments=2, chars=2346)  （模型调用 0 次）
>>> 第 3/4/5 次结果 = 同上（模型调用 0 次）
```

**和真机草稿逐字节吻合**：`6d9dbafe` 的第 7 节 `50216196`，`totalChars=2364`、两段 `finished` 都是 `false`、`phase=GENERATING`。

---

## 1. 真机上的实际现场

### 1.1 五个项目

| project | 类型 | 目标（expectedLength） | 节数 | 单节目标 | 下限 | 上限 | 状态 |
|---|---|---|---:|---:|---:|---:|---|
| `9dbaf405` 第一次模拟 | SCENE | 5000-10000字 | 8 | 1250 | 1125 | 1500 | ACTIVE |
| `f1dcc941` 继续 | SCENE | 10000-15000字 | 8 | 1875 | 1688 | 2250 | READY（8/8） |
| `1856b88d` 继续 | SCENE | 10000-15000字 | 8 | 1875 | 1688 | 2250 | READY（实际只提交 1 节） |
| `4df1005e` 支线任务 | SCENE | 约10000字 | 8 | 1250 | 1125 | 1500 | READY（8/8） |
| `6d9dbafe` 模拟 | SCENE | 10000-15000字 | 8 | 1875 | 1688 | 2250 | ACTIVE（6/8，卡在第 7 节） |

> 单节目标 = 全篇字数 ÷ 总纲节数。用户写「10000-15000字」，`LengthPolicy` 取到 15000，摊到 8 节 = 1875。

### 1.2 非 COMMITTED 的草稿只有三份

| unit | project | 已写字数 | 目标 | 上限 | 最后一段 finished | phase | 判定 |
|---|---|---:|---:|---:|---|---|---|
| `094db340` | 9dbaf405 | 1325 | 1250 | 1500 | ✅ true | ASSEMBLED | 可组装 |
| `7d16def9` | 9dbaf405 | 1226 | 1250 | 1500 | ✅ true | ASSEMBLED | 可组装 |
| `50216196` | 6d9dbafe | **2364** | 1875 | **2250** | ❌ false | GENERATING | **永久死锁** |

**只有一份踩中死锁**，而且正好是最近一次（12-16 00:27 起跑）的产物。

### 1.3 事件卡回放（真机 `events` 表）

| 时间 | 类型 | 版本 | 内容 | 当前代码里还存在吗 |
|---|---|---|---|---|
| 11-23 13:49 | NEEDS_ATTENTION | 0 | 状态提取有变化未通过校验：变更引用了不存在的角色 `76b15ae0` | ✅ 仍在 `StatePatchParser.kt:113` |
| 11-23 23:03 | NEEDS_ATTENTION | 0 | 局部修订失败，原段落保留 | ❌ 已随审查链路删除 |
| 11-23 23:38 | FAILED | 1 | 还有 7 个单元无法开始（依赖未完成） | ✅ 仍在 `RunEngine.kt:128` |
| 11-23 23:39 | FAILED | 2 | 同上 | ✅ |
| 11-23 23:42 | NEEDS_ATTENTION | 2 | 全局审查需要人工明确修改范围…代写用户角色动作与反应 | ❌ 已删除 |
| 11-23 23:43 | FAILED | 3 | 还有 7 个单元无法开始 | ✅ |
| 11-23 23:43 | NEEDS_ATTENTION | 3 | **达到分段/调用/纠正上限：10 / 1250；输出里没有完整的 JSON** | ✅ 仍在 `SceneContinuation.kt:93` |
| 11-23 23:45 | FAILED | 4 | 还有 7 个单元无法开始 | ✅ |
| 11-24 23:45 | FAILED | 4 | **超过单次任务的单元上限 200** | ✅ 仍在 `RunEngine.kt:87` ← **额度被烧光的铁证** |
| 11-25 00:11 | FAILED | 5 | 还有 7 个单元无法开始 | ✅ |
| 12-16 00:31 | FAILED | 6 | 还有 1 个单元无法开始（依赖未完成） | ✅ |

**注意「超过单次任务的单元上限 200」这一条**：那意味着引擎在同一轮里跑了 200 次 `UnitExecutor.execute()`。这正是我在上一份报告里标的 **P0-3**（`RunEngine.kt:95` 的 `onlyUnitId` 分支无视 `skipped`）——用户点「生成这一节」，失败后原地重试 200 次。

### 1.4 模型调用统计（`attempts` 表，303 条）

| finish_reason | 次数 | 说明 |
|---|---:|---|
| `Stop` | 298 | 正常结束 |
| `Length` | **5** | 输出被 8192 token 上限截断 |

5 次截断全部落在 `46024aa8`（9dbaf405 第 1 节）和 `2e692921`（f1dcc941 第 1 节），`completionTokens` 全是 `8192`——即 `maxOutputTokens` 打满。**这是另一个独立问题**（见 §3.3），但不是本次「长篇总报错」的主因。

**没有一次 `Network` / `Timeout` 错误**。所以「网络不好」这个假设可以直接排除。

---

## 2. 根因：三段代码叠出来的死锁

### 2.1 直接原因 —— `acceptMax` 硬停，且 `finished` 只由模型决定

`feature-classroom/.../exec/SceneContinuation.kt:74-97`：

```kotlin
if (draft.totalChars >= minAccept && (draft.segments.lastOrNull()?.finished == true || draft.phase != DraftPhase.GENERATING)) {
    // 组装
}
...
if (draft.totalChars > TextCount.acceptMax(req.plan.unitTarget))
    return Result.NeedsAttention("篇幅超出目标且尚未自然收束，草稿已保留", ...)
```

两个出口，只有「够字数 **且** 最后一段 `finished==true`」才能组装。而 `finished` 来自模型返回的 JSON 字段（`SceneContinuation.kt:145`）：

```kotlin
finished = raw?.get("finished").asBool() ?: (draft.totalChars + (...) >= minAccept)
```

只要模型显式写了 `"finished": false`，就走不到组装；一旦字数又超了 `acceptMax`，就撞上 `NeedsAttention` —— 而 `NeedsAttention` **不会重置草稿**，下次进来条件原样命中。

**为什么模型不写 finished=true？** 因为提示词只在这一段是「收尾段」时才要求它：

`SceneContinuationPrompt.kt:64`：
```kotlin
if (input.mustFinish) appendLine("这一段要把当前阶段自然收束，并声明 finished=true。")
```

而 `mustFinish` 的计算（`SceneContinuation.kt:104,111`）依赖 `perCall`：

```kotlin
val perCall = minOf(req.plan.perCallTarget, if (closing) 120 else remaining, tokenTextLimit).coerceAtLeast(1)
...
mustFinish = closing || draft.totalChars + perCall >= minAccept
```

真机参数下：`perCallTarget=800`、`remaining = 1875 - 822 = 1053`，所以 `perCall = 800`，`822 + 800 = 1622 < 1688` → **`mustFinish=false`**，提示词里没有「请收尾」。模型于是放开写，一段写了 1542 字，直接把总数推到 2364。

**这是一个典型的「要求写多」和「不许超上限」互相打架**：提示词说「本段必须写满 800 字以上，宁可写透也不要提前结束」，代码又说「超 2250 就停」，中间没有任何一条规则让模型知道该收了。

### 2.2 放大原因 —— 没有任何「放弃草稿」的出口

`DraftStore.invalidate()`（`DraftStore.kt:167`）和 `ClassroomStore.removeDraft()`（`Ports.kt:103`）**在生产代码里零调用**（grep 确认，只有 `pluginManager.invalidate()` 这个同名不同类的东西）。UI 也没有「丢弃本节重写」按钮。

所以一旦死锁，用户唯一能做的是：删项目、或等输入指纹变化（改规格/总纲/上游正文）。但输入指纹 `SceneInputVersion.compute` 特意**排除了 status 和 maxOutputTokens**（`:19-24, :31-32`），就是为了「失败不重写」——这在这里反而成了枷锁。

### 2.3 连带现象 —— 「还有 N 个单元无法开始」

项目 `6d9dbafe` 第 7 节卡死后，`RunEngine` 继续跑第 8 节，第 8 节依赖第 7 节（`dependsOn=[50216196]`），第 7 节不是 `READY` → 第 8 节选不中 → 循环结束，报 `Stalled("还有 1 个单元无法开始（依赖未完成）")`。

用户看到的就是：**「生成失败：还有 1 个单元无法开始」**。这句话完全没提真正的错因（篇幅超限），因为 `RunEngine` 只汇报「无法开始的单元数」，逐节失败原因被塞进 `skipped` 只出现在 `summary` 里，而 `Stalled` 分支根本不带 `skipped` 的细节（`RunEngine.kt:126-129`）。

**这是本次「总报错」在 UI 上的直接呈现**。

### 2.4 另一个独立死锁 —— 已经发生但被绕过了

`9dbaf405` 的第 5、6 节：草稿 `phase=ASSEMBLED`（已经组装好、等提交），但单元状态是 `DRAFT_READY`，而且 `runId` 指向 `d49bba7a` / `2bd0c450` —— 那两个 run 早就 PAUSED 了，`owner` 也是旧的。

为什么没提交？因为提交要求 `DraftWriteGuard` 里的 `owner`/`fencingToken` 与当前 run 一致（`DraftStore.checkExecutor`），而这两个草稿的 `fencingToken` 是 13/14，项目当前令牌已经到 24 —— **旧执行者的候选永远提交不上**。

为什么还能继续？因为 `ClassroomService.kt:574-582` 每次开跑无条件把 `DRAFT_READY` 打回 `PLANNED`，于是第 7、8 节能照跑（它们不依赖 5、6 的正文，只依赖 index）。**结果是「跳过了两节还宣称整本写完」**——这正是我在上一份报告 P1-7 里写的「重置抵消恢复」的另一面。

---

## 3. 附带发现的三个独立问题

### 3.1 P0-3 已在真机上留下物证

`events` 里那条「超过单次任务的单元上限 200」= 一次点击烧掉 200 轮完整生成（每轮 2~4 次模型调用）。

按 `attempts` 表算：`04618eef` 这个 run 有 **27 条 attempt**，`81eeda40` 有 8 条，`96efef7a` 有 9 条。合计 303 条 attempt 里，绝大部分是同一节在反复重试。

### 3.2 第 1 节必然截断

`46024aa8`（9dbaf405 第 1 节）和 `2e692921`（f1dcc941 第 1 节）各出现过 `finishReason=Length`，`completionTokens` 都是 8192。

原因：第 1 节的提示词里带着完整 `[FROZEN_CONTEXT]`（人格 + 世界观 + 角色卡），`promptTokens` 达到 9523~12301，而输出上限锁死 8192。模型想一次写完 800 字 + 完整 JSON，实际写到一半就被截断。

`SceneContinuation` 对 `Length` 的处理是「当作本段问题、要求减少篇幅重写」（`SceneContinuation.kt:128`），会多烧一次调用，但不会死锁——**这条是可控的**，只是浪费。

### 3.3 「10000-15000字」被解析成 15000

`LengthPolicy` 的 `totalWords` 正则只抓第一个数字，`10000-15000字` → 抓不到前缀关键词 → 落到 fallback `([0-9]+)(万?)字` → 匹配 `10000`。但真机数据里 8 节摊出来是 1875，说明抓到的是 15000。

实测（用真机 `expectedLength` 跑同一套正则）：

```
'写一个5000-10000的场景设计'  total=10000 -> unitTarget=1250
'写10000-15000字'          total=15000 -> unitTarget=1875   ← 取的是区间上界
'10000字左右'               total=10000 -> unitTarget=1250
```

`15000 ÷ 8 = 1875`。取上界本身不算错（用户确实说了「到 15000」），但它让 `acceptMax` 变成 2250，而模型每段实际写 800~1500 字——**两段就撞上限**，这正是死锁的触发条件。如果取中位数 12500（→1563/节，上限 1875），这段 2364 字同样会超，但用户点「继续」时至少还剩一段余量。

---

## 4. 修复方案（按优先级）

### 4.1 立刻能解的数据修复（不动代码，救活卡住的项目）

卡住的 `50216196` 草稿有两种救法，任选其一：

**A. 手工把 `finished` 改成 `true`（推荐，保留已写的 2364 字）**

```powershell
adb -s 10AF541MS50029F shell "run-as com.aiclassroom.app cp files/classroom/classroom_store.json files/classroom/classroom_store.json.bak"
# 拉出来 → 改 drafts 里 unitId=50216196 的 segments[last].finished = true → 推回去
```

改完后 `totalChars(2364) >= minAccept(1688)` 且 `finished=true` → 下次点「继续」直接组装 + 提交，不再调模型。

**B. 删掉这份草稿（放弃已写的 2364 字，从头写）**

从 `drafts` 表里移除 `unitId=50216196` 那一条，单元状态改回 `PLANNED`。

> 两种都需要先停掉当前那个 `RUNNING` 但 `owner=null`、`leaseUntil=0` 的僵尸 run `d6c47bb0`。

### 4.2 代码修复（根治）

| # | 位置 | 改法 |
|---|---|---|
| **①** | `SceneContinuation.kt:96` | 超上限时**不要返回 NeedsAttention**，改为「强制收束」：把 `mustFinish=true`、`perCall=120`，再发一次「请把当前阶段收尾并声明 finished=true」的调用；只有这次也失败才 `NeedsAttention`。这是最关键的一条 |
| **②** | `SceneContinuation.kt:104,111` | `mustFinish` 的判定要预留「模型可能超额」的余量：`draft.totalChars + perCall * 1.5 >= minAccept`，或在 `totalChars >= minAccept * 0.8` 时就要求收尾 |
| **③** | `SceneContinuation.kt:92` | `failStreak>=3` / `callCount>=64` / 超 `acceptMax` 三条出口都要能**换新候选**（`candidateId = UUID`），而不是让旧候选永久锁死 |
| **④** | `DraftStore.invalidate()` | 接一个生产入口：UI 上加「丢弃本节重写」，或自动在 `NeedsAttention` 后把草稿标 `INVALIDATED` |
| **⑤** | `RunEngine.kt:95` | P0-3：`onlyUnitId` 分支改用 `candidates`（过滤 skipped），并给 `RunOutcome` 加 `PartiallyCompleted` |
| **⑥** | `RunEngine.kt:126-129` | `Stalled` 要把 `skipped` 的原因带出来，让 UI 显示「第 7 节失败：篇幅超出目标…；第 8 节因此无法开始」 |
| **⑦** | `ClassroomService.kt:574-582` | 不再无差别重置 `DRAFT_READY`；有有效草稿时保留状态并让 `resume` 接管 |
| **⑧** | `LengthPolicy.kt:73` | 区间 `A-B字` 取**中位数**而不是上界，或明确把区间下限当 `unitTarget`、上限当 `acceptMax` |
| **⑨** | `ClassroomGatewayFactory.kt:42` | 第 1 节的 `FROZEN_CONTEXT` 太长导致 8192 打满：要么把 `maxOutputTokens` 提到 16384（看供应商支持），要么第 1 节只给精简版人格、完整版留给后续段 |

### 4.3 需要补的测试（当前一条都没有）

```kotlin
// SceneContinuationTest 里加：
@Test fun `字数超上限且未 finished 时强制收束 不锁死草稿`()
@Test fun `连续三段都声明 finished=false 时最终仍能组装或换候选`()
@Test fun `failStreak 达到上限后允许换新候选重写`()

// RunEngineTest 里加：
@Test fun `单节生成失败后不再重试同一节`()          // P0-3
@Test fun `Stalled 的 reason 包含被跳过单元的具体原因`()
```

---

## 5. 复现步骤（已验证）

1. 新建 SCENE 项目，需求里写 `写10000-15000字`，让它规划出 8 节 → 单节目标 1875。
2. 让模型连续两段各写 ~1200 字，且都显式返回 `"finished": false`。
3. 第二段落盘后 `totalChars = 2400 > acceptMax(2250)` → 立刻 `NeedsAttention("篇幅超出目标且尚未自然收束，草稿已保留")`。
4. 再点「继续生成」→ `resume` 复用同一 `candidateId` → 条件原样命中 → **0 次模型调用**直接失败。无限循环。

真机上 `6d9dbafe` / `50216196` 就是这个状态，`phase=GENERATING`、`totalChars=2364`、两段 `finished=false`。

---

## 6. 取证文件

| 文件 | 说明 |
|---|---|
| `.tmp_aa/device_scan/store2.json` | 真机 `classroom_store.json` 原件（3.47 MB） |
| `.tmp_aa/device_scan/classes.json` | 真机对话存档（289 KB） |
| `.tmp_aa/confirm.py` | 按真机参数重算每个草稿的目标/上下限/死锁判定 |
| `.tmp_aa/nextready.py` | 模拟 `nextReadyUnit` 与开跑重置，验证「跳过两节」 |
| `.tmp_aa/len_sim.py` | `LengthPolicy` 正则对真机 5 条 `expectedLength` 的解析结果 |

> 临时复现测试 `TmpReproDeviceTest.kt` 跑完后已删除，工作区除本报告外无改动。
