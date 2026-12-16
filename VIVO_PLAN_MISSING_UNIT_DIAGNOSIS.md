# 规划阶段「缺 unit」报错诊断（与生成阶段死锁是两个独立问题）

> 承接 [VIVO_SCENE_LONG_TEXT_DIAGNOSIS.md](VIVO_SCENE_LONG_TEXT_DIAGNOSIS.md)。
> 那份讲的是**正文写超了**之后的死锁；这份讲的是**连总纲都出不来**。
> 两者都发生在 vivo V2454DA（Android 17 / API 37，`10AF541MS50029F`）上，但代码路径完全不同。

---

## 0. 一句话结论

`ClassroomService.plan()` **先用最严的校验把规划结果整个判死，再才轮到「分批补细节」去补它**——顺序反了。

```kotlin
// ClassroomService.kt:388-398
val parsed = PlannedProjectParser.parse(...)     // ← 这里就会跑 OutlineValidator
if (!parsed.ok) {
    return PlanResult.Invalid(parsed.problems.map { it.message })   // ← 直接 return，分批细化永远跑不到
}
val spec = parsed.spec!!
var outline = parsed.outline!!
if (skeletonFirst) {                              // ← 骨架模式（8 节 > 4 节，恒为 true）
    ... 分批补 goal / completionCriteria ...
}
```

`OutlineValidator` 要求**每个单元**都必须有 `goal` 和至少一条 `completionCriteria`（`OutlineValidator.kt:41-53`）。
而 `PlannerBatch` 的设计前提恰恰是「第一次只要骨架（标题），之后每次只补一批单元的 goal 与完成条件」（`PlannerBatch.kt:14-17`）。

**两段代码的前提互相矛盾**：如果模型真的照骨架来（只给标题），校验必然失败；如果模型一次给全，那分批细化就是纯浪费。

于是「分批补细节」这条**唯一能救场的路径，永远不会被执行**。

---

## 1. 实测：把 `plan()` 的判定顺序原样跑一遍

用 `PlannedProjectParser` + `OutlineValidator` + `PlannerPrompt.BATCH` 复刻 `ClassroomService.plan()` 的顺序（临时测试，跑完已删）：

```
skeletonFirst = true（desiredUnits=8 > BATCH=4）

A 纯骨架(只有 title)        -> ❌ 整体作废：[单元缺少目标, 单元缺少结束条件…第1段 … 第8段]
B 省掉 completionCriteria  -> ❌ 整体作废：[单元缺少结束条件…第1段 … 第8段]
C 只漏第 8 个 criteria     -> ❌ 整体作废：[单元缺少结束条件，无法判断是否完成：第8段]
D 只漏第 3 个 goal         -> ❌ 整体作废：[单元缺少目标]
E 全部完整                 -> ✅ 通过校验，随后进入分批补细节
F 只写 7 个                -> ❌ 整体作废：[规划了 7 个单元，规格要求 8 个]
G units=[]                 -> ❌ 整体作废：[总纲里没有 units]
```

**只有 E 能过。** 也就是说：分批细化机制存在的理由（省 token、避免截断），被它前面那道校验完全抵消了。

---

## 2. 用户实际看到的那句红字

`PlanResult.Invalid` 的每条 `message` 用 `；` 拼起来，写进 `run.error` 和通知：

```kotlin
// ClassroomRunWorker.kt:94
is ClassroomService.PlanResult.Invalid -> result.problems.joinToString("；")
```

模型漏了 8 个单元的 `completionCriteria` 时，用户看到的是：

> 单元缺少结束条件，无法判断是否完成：第1段；单元缺少结束条件，无法判断是否完成：第2段；单元缺少结束条件，无法判断是否完成：第3段；单元缺少结束条件，无法判断是否完成：第4段；单元缺少结束条件，无法判断是否完成：第5段；单元缺少结束条件，无法判断是否完成：第6段；单元缺少结束条件，无法判断是否完成：第7段；单元缺少结束条件，无法判断是否完成：第8段

**175 个字符、8 遍同样的句子**，而且全程没有一个字提到「你该怎么办」。这句话会被 `ClassroomScreen.kt:597` 当红字显示在原始需求下面，同时进系统通知。

> 用户说的「缺少 unit」应该就是这类文案（`总纲里没有 units` / `单元缺少目标` / `单元缺少结束条件`）。
> 我在代码里全仓搜过，**没有** `缺少 unit` 这个字面串，最接近的就是上面这三条。

---

## 3. 触发条件（为什么「一超长就必然遇到」）

### 3.1 字数越长 → 单元越多 → 越容易漏字段

`desiredUnits` 是硬编码 8（`ClassroomService.kt:344`），`skeletonFirst = 8 > 4 = true`。所以每次规划都会走「骨架 + 分批」这条路。

但**提示词本身在教模型走另一条路**。`PlannerPrompt.kt:114-123` 的 `[SIZE_BUDGET]` 说：

> 如果内容写不完，就减少细节而不是截断 JSON。

而 `:139-141` 的 `[VALIDATION_RULES]` 又说：

> units 的数量必须等于 8。
> 每个单元都必须有非空 goal 和至少一条 completionCriteria。

**「减少细节」和「必须有 goal + criteria」直接冲突。** 模型在长内容下 token 紧张，最自然的「减少细节」就是砍掉 `completionCriteria`（它是每单元最占字数的字段，而且 `:117` 允许最多 2 条）。

砍掉 → 校验失败 → 整体作废 → 分批细化永远跑不到 → 用户点一次「生成总纲」就失败一次。

### 3.2 字数越长 → `FROZEN_CONTEXT` 越长 → 越容易截断

`PlannerPrompt` 会把 `snapshot` 里的 `mentorPrompt`、`publicWorldBook`、`authorWorldBook`、`characters`、`facts`、`materials`（每份 `excerpt(m.content, 2000)`）全部塞进去。内容越长、角色越多、资料越多，这个前缀就越长。

一旦撞上 8192 输出上限：

```kotlin
// ClassroomService.kt:386
if (call.finishReason is FinishReason.Length) return PlanResult.Failed("规划输出被截断")
```

→ 连 JSON 都不完整 → `StructuredPayload.extract` 返回 null → `规划输出里没有完整 JSON`。

真机 `attempts` 表里 5 次 `finishReason=Length`，`completionTokens` 全是 8192。

### 3.3 还有一处「静默吞掉」

`PlannedProjectParser.kt:38-40`：

```kotlin
val unitCount = specObj["unitCount"].asInt()
    ?: o["units"].asArray().size      // ← asArray 对缺失返回 emptyList()，size = 0，永远不是 null
    ?: fallbackUnitCount              // ← 死代码，永远走不到
```

`asArray()` 的实现是 `(this as? Json.Arr)?.items ?: emptyList()`（`Json.kt:31`），**永远不返回 null**。所以第二个 `?:` 是死代码。

后果：模型没写 `unitCount` 时，`unitCount` 变成 `units.size`——**规格里就记下了「本次只规划了几个」**。之后 `OutlineValidator` 的 `unit-count-mismatch` 检查（`:80`）拿 `spec.unitCount` 去比，永远相等，**这道防线形同虚设**。

---

## 4. 另外两个「看起来像缺 unit」的坑（已实测）

| 模型输出 | 实际结果 | 原因 |
|---|---|---|
| `{"spec":{...,"units":[...]}}`（units 嵌在 spec 里） | `总纲里没有 units` | `OutlineParser.kt:32` 只读根节点的 `units`，不往 `spec` 里找 |
| `以下是总纲 [JSON]：\n{...}` | `规划 JSON 无法解析` | `StructuredPayload.extractBalanced` 从第一个 `[` 开始配对，把 `[JSON]` 当成了 JSON 数组 |
| `dependsOn: ["unit-0","unit-1"]`（模型自编 id） | `依赖了不存在的单元：unit-0…` | `OutlineParser.kt:47-50` 只在能转成序号时映射，字符串 id 原样保留，然后被校验判成不存在 |
| `dependsOn: [11,12]`（序号越界） | **静默通过** | `byIndex[asIndex]` 返回 null，被 `mapNotNull` 丢掉，依赖直接消失——不会报错，但依赖关系没了 |

---

## 5. 修复方案

### 5.1 核心修复：把校验拆成「骨架校验」和「成品校验」

`OutlineValidator` 加一个 `strict` 参数（或在 `plan()` 里分两次调用）：

```kotlin
// 骨架阶段：只查 id 重复、序号重复、依赖环、依赖越界
// 成品阶段（分批细化合并之后）：才查 goal / completionCriteria 是否为空
```

`ClassroomService.plan()` 改成：

```kotlin
val parsed = PlannedProjectParser.parse(..., validate = ValidateMode.SKELETON)
if (parsed.spec == null || parsed.outline == null) return PlanResult.Invalid(...)   // 只挡结构性错误
var outline = parsed.outline
if (skeletonFirst) { ...分批补细节... }
val finalCheck = OutlineValidator.validate(outline, spec)     // ← 补完之后才做成品校验
if (finalCheck.problems.any { it.blocking }) return PlanResult.Invalid(...)
```

### 5.2 分批细化本身要能兜底

`ClassroomService.kt:418-429` 现在只在 `details.isEmpty()` 时报错，**部分单元补失败会被静默放过**：

```kotlin
val d = details[u.index] ?: return@map u    // ← 补不到就保持原样，然后被成品校验判死
```

改成：补不到就**按标题生成一条最小可用的 goal + criteria**（例如 `goal = title`、`criteria = ["本段写完"]`），并在通知里说明「有 N 个单元用了占位目标，建议手动调整」。

### 5.3 报错文案要说人话

`PlanResult.Invalid` 现在是 `problems.map { it.message }.joinToString("；")`，8 条一模一样的话。

改成：
- 同一 code 的问题合并成一条：`8 个单元缺少结束条件（第1、2、3…段）`
- 末尾附一句可执行的建议：`可以在「调整方向」里给这些单元补一句「这段写完的标志」，或直接重新规划。`

### 5.4 提示词去掉自相矛盾

`PlannerPrompt.kt:123` 的「如果内容写不完，就减少细节而不是截断 JSON」与 `:140` 的「每个单元都必须有非空 goal 和至少一条 completionCriteria」冲突。

改成明确分层：

```
[SIZE_BUDGET]
如果内容写不完：
- 先把 units 的 index / title / dependsOn 全部写完（这三个是骨架，绝不能省）；
- goal 和 completionCriteria 可以留空，程序会分批补；
- 但绝不能截断 JSON。
```

### 5.5 `unitCount` 的静默吞掉

```kotlin
val unitCount = specObj["unitCount"].asInt()
    ?: o["units"].asArray().size.takeIf { it > 0 }
    ?: fallbackUnitCount
```

并且 `unit-count-mismatch` 应该比 `desiredUnits`（8），而不是比模型自己报的数。

### 5.6 顺带修的三个解析坑

| 位置 | 改法 |
|---|---|
| `OutlineParser.kt:32` | `o["units"]` 为空时再试 `o["spec"]["units"]` |
| `StructuredPayload.extractBalanced` | 只把「后面跟着 `"` 或 `{`」的 `[` 当 JSON 起点，避免把 `[JSON]` 当数组 |
| `OutlineParser.kt:47-50` | 序号越界 / 字符串 id 映射不到时**记一条 problem**，而不是静默丢弃 |

---

## 6. 需要补的测试（当前零覆盖）

`PlannedProjectParserTest` / `OutlineValidatorTest` 都只测「单点校验」，**没有一条测 `plan()` 的判定顺序**：

```kotlin
@Test fun `骨架模式：模型只给 title 时不该整体作废，应进入分批细化`()
@Test fun `分批细化补完后才做 goal/criteria 成品校验`()
@Test fun `部分单元补不到细节时用标题兜底，不整体失败`()
@Test fun `unitCount 缺失时不应把 units.size 当成用户要求`()
@Test fun `8 个单元同时缺 criteria 时错误文案合并成一条`()
```

---

## 7. 一句话总结给哥哥

- **生成阶段的死锁**（上一份报告）：写超了 → 永久卡住。
- **规划阶段的报错**（这一份）：模型少写一个字段 → 整个总纲作废 → 分批补细节永远跑不到 → 每次点「生成总纲」都失败。

两个是**独立的 bug**，但根子都在同一个地方：**代码把「严格校验」放在了「容错补全」前面**。
