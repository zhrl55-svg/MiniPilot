# 条件触发器（CONDITIONAL Trigger）设计稿

日期：2026-12-20（v4，已按用户反馈三轮修订）
状态：设计稿，待评审，未实现
定位：给「主动性」加的第一块砖——日常助理场景②③（情境式提醒、待办聚合的数据源之一）
参照：`docs/PLAN-life-capabilities.md` 的红线与既有基础；本文只做「把已有架构做深」，不新增通用引擎。

## 0. 修订记录

- **v1 → v2**：放开定位权限（地理围栏）、通知判断交给模型做语义判断，不再局限于字符串匹配。
- **v2 → v3**：地理围栏从"接 Google Play Services 的 `GeofencingClient`"改为"用项目已经在接的高德定位 SDK 的 `GeoFenceClient`"，不新增 GMS 依赖。
- **v3 → v4**：用户明确要求推翻"条件之间不开放 AND/OR 组合"这条限制。v4 加入结构化的条件组合能力——**开放的是组合逻辑，不是自由文本表达式 DSL**，这两者是不同量级的工程（见第 3.2 节的具体解释），不是我换个说法继续限制。

---

## 1. 结论

不做通用规则引擎——`PLAN-life-capabilities.md` §5 的红线仍然成立：条件的声明方式依然是强类型的、可枚举的结构，不开放任意文本解析的表达式语言。但**结构化的多条件组合（AND/OR）现在是支持的**——这和"不做自由表达式 DSL"并不矛盾：前者是"允许把几个强类型条件用 AND/OR 拼起来"（选项仍然是有限、已知的），后者是"允许用户写一段自由文本让系统解析成逻辑"（输入空间无穷，需要解析器，有注入和维护成本）。v4 要开放的是前者。

做法仍然是给 `ScheduledTask` 加第五种 `triggerKind`：`CONDITIONAL`，复用事件驱动架构（`ScheduledCompletionTriggers.kt`）、原子一次性触发（`claimOneShotFire`）、投递可靠性状态机（P0-3）、高德定位 SDK（地理围栏）、任务已绑定的模型（语义判断）。

---

## 2. 数据模型改动（`ScheduledTask.kt`）

同 v3，不变：`ScheduledTriggerKind` 新增 `CONDITIONAL`；新字段 `conditionSpec` / `conditionCooldownSec` / `lastConditionMetAt` / `conditionJudgeBudgetPerHour`；`nextTriggerMs()` 对 `CONDITIONAL` 返回 `null`；`isOneShot` 默认 `true`。

---

## 3. 条件声明格式——叶子条件 + 结构化组合

### 3.1 叶子条件（同 v3，不变）

```kotlin
sealed class ConditionSpec {
    data class BatteryBelow(val percent: Int) : ConditionSpec()
    data class WifiSsidChanged(val toSsid: String?) : ConditionSpec()
    data class GeoFence(val lat: Double, val lon: Double, val radiusMeters: Int, val transition: GeoTransition) : ConditionSpec()
    data class NotificationKeyword(val appPackage: String?, val keyword: String) : ConditionSpec()
    data class NotificationSemantic(val appPackage: String?, val criterion: String) : ConditionSpec()

    // v4 新增：结构化组合节点，叶子是上面五种，组合节点可以嵌套组合节点。
    data class AllOf(val children: List<ConditionSpec>) : ConditionSpec()   // AND
    data class AnyOf(val children: List<ConditionSpec>) : ConditionSpec()   // OR

    fun encode(): String = ...   // 递归编码，组合节点把子节点的 encode() 结果拼接
    companion object { fun decode(raw: String?): ConditionSpec? = ... }    // 递归解码
}
```

### 3.2 为什么这不是"重新引入 DSL"——两者的区别要讲清楚

`AllOf`/`AnyOf` 的 `children` 只能是这五种已知的叶子类型（或者嵌套的 `AllOf`/`AnyOf`），用户在 UI 上是"勾选/添加"已有的条件行，不是在一个文本框里敲"battery < 20 AND wifi == home"这种语法。两者的工程代价完全不是一个量级：
- **结构化组合**（这次要做的）：有限的、已知的节点类型，解析就是走 JSON/序列化，没有注入风险，单测覆盖所有组合是可枚举的。
- **自由文本表达式 DSL**（仍然不做）：需要写一个真正的解析器/词法分析器，任意文本输入意味着要做输入校验和沙箱化，维护成本和这次要做的东西不是一回事。

所以"开放 AND/OR"和"不做自由表达式"两条可以同时成立，不矛盾——不是我把限制换个名字继续挂着。

### 3.3 组合语义的一个关键细节：持续状态 vs 瞬时事件

这是实现时最容易出歧义 bug 的地方，必须讲清楚：

- `BatteryBelow`、`WifiSsidChanged`、`GeoFence` 是**持续状态型**条件——在阈值被跨越之后，只要状态没恢复（电量没充回去、没离开 Wi-Fi/围栏），就应该一直被视为"当前满足"，不是只在跨越那一瞬间为真。
- `NotificationKeyword`、`NotificationSemantic` 是**瞬时事件型**条件——它们天然只在"收到那条通知"的那一刻为真，不存在"持续满足"的概念。

组合判定规则：
- `AnyOf`：只要任意一个子条件在评估时刻为真就算满足，持续型和事件型可以自由混合，没有歧义。
- `AllOf` 混合两种类型时，以**事件型条件触发的那一刻**为准，检查同一时刻其余（持续型）条件的状态快照是否也满足。例如"收到含『银行』的通知 AND 电量低于 20%"，语义是"收到那条通知的瞬间，电量恰好也低于 20%"，而不是"电量曾经低于 20% 过，且之后任意时刻收到了通知"。
- `AllOf` 如果全部由持续型条件组成（比如"电量低于 20% AND 连接家里 Wi-Fi"），语义就是两个状态同时为真的那一刻触发——需要维护每个叶子的"当前状态"快照，任意一个状态变化时重新评估整棵树。

`ScheduledConditionTriggers` 因此需要给每个持续型叶子维护一个"当前状态"（布尔值，随对应信号源更新），给每个事件型叶子只在事件发生时做一次"快照检查"，而不是只处理触发/不触发这一个二元事件。

---

## 4. 监听与触发架构（`ScheduledConditionTriggers.kt`）

叶子条件的信号源同 v3：电量广播、`ConnectivityManager.NetworkCallback`、高德 `GeoFenceClient`、通知事件 + 可选模型判别。

v4 新增组合评估层：

```kotlin
object ScheduledConditionEvaluator {
    /** 持续型叶子的最新状态快照，key 是叶子的稳定标识（序列化后的 spec 或单独分配的 leafId）。*/
    private val leafState = ConcurrentHashMap<String, Boolean>()

    /** 持续型叶子状态变化时调用：更新快照，重新评估所有引用了它的任务。*/
    fun onContinuousLeafChanged(leafId: String, isTrue: Boolean) { ... }

    /** 事件型叶子触发时调用：不查快照存储，直接对该任务的整棵树做一次快照求值。*/
    fun onEventLeafFired(task: ScheduledTask) { ... }

    /** 纯函数：给定条件树和当前的持续型状态快照，求值整棵树。对单测友好。*/
    fun evaluate(spec: ConditionSpec, snapshot: Map<String, Boolean>, firedEventLeafId: String?): Boolean = ...
}
```

命中后仍然调用 `ScheduledTaskManager.claimOneShotFire(taskId)` → `ScheduledAgentRunner.run(...)`，执行路径不变。

---

## 5. 成本与限流（同 v3，不变）

`NotificationSemantic` 的限流/首次确认、`GeoFence` 的隐私说明——这些保留，不在这次"推翻限制"的范围内，因为它们保护的是用户自己的成本和知情权，不是我在藏能力。v4 唯一要补充的一点：组合条件里如果包含 `NotificationSemantic`，限流额度按**叶子**计算，不因为它现在处于一棵组合树里就有特殊折扣或加成。

---

## 6. UI

- 编辑器现在允许添加多行条件（电量阈值 / Wi-Fi 网络 / 地理围栏 / 通知关键词 / 通知语义判别 之一），行与行之间选"满足全部"或"满足任一"；支持嵌套（一个组内再套一个子组），但建议 UI 先只做一层嵌套，够用的场景基本不需要更深。
- 任务列表人话描述示例：
  - 单条件（同 v3）："进入『家』附近 200 米时"
  - 组合条件（v4 新增）："电量低于 20% 且 连接『家』Wi-Fi 时"、"收到的通知像银行扣款超过 500 元 或 进入『公司』时"

---

## 7. 明确不做（红线，v4 更新）

- **不做自由文本表达式 DSL**——这条和"开放 AND/OR"不冲突，见第 3.2 节的区分。用户在 UI 上拼的是有限的已知节点，不是自己写一段逻辑脚本。
- **地理围栏不新增 Google Play Services 依赖**；语义判断不新增模型供应商接入点（同 v3）。
- **判别调用不进聊天历史、不挂工具**（同 v3）。
- **限流和首次确认是硬要求**（同 v3）——组合条件不改变这一点。

---

## 8. 验收标准

1-5 同 v3（各叶子条件的验收标准不变）。新增：
6. 组合条件 `AllOf([BatteryBelow(20), WifiSsidChanged("家")])`：先后以不同顺序达到两个子条件（先接 Wi-Fi 再掉电量、先掉电量再接 Wi-Fi），两种顺序都应该在"两个条件同时成立"的那一刻触发，且仅触发一次。
7. 组合条件 `AllOf` 混合事件型和持续型（"收到含『银行』的通知 AND 电量低于 20%"）：在电量高于 20% 时收到匹配通知不触发；电量低于 20% 之后收到匹配通知才触发。
8. 单元测试覆盖 `ScheduledConditionEvaluator.evaluate()` 的纯函数逻辑——持续型全真、持续型部分真、事件型+持续型混合的各种快照组合。

---

## 9. 实施顺序建议

1-6 同 v3（数据模型 → `BatteryBelow` → `NotificationKeyword` → `NotificationSemantic` → `WifiSsidChanged` → `GeoFence`）。
7. **（v4 新增）组合逻辑**——放在所有叶子条件都实现之后：`ConditionSpec.AllOf`/`AnyOf` 的序列化、`ScheduledConditionEvaluator` 的持续状态快照机制、事件型叶子的"快照检查"逻辑。放最后是因为组合要依赖至少两种叶子条件已经有"持续状态读取接口"（不只是"触发一次"的事件接口），这个接口本身是 v4 才新增的概念，需要回头给已实现的叶子补上。
8. 任务编辑器 UI：多行条件 + AND/OR 选择器 + 组合描述渲染。
