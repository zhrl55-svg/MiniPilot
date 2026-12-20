# 健康数据（Health Connect）接入设计稿

日期：2026-12-20（v2，已按用户反馈放开范围——支持更多数据类型 + 写入能力）
状态：设计稿，待评审，未实现
定位：回答 `docs/PLAN-life-capabilities.md` §5 里悬而未决的一条——「`HealthManager.kt` 目前是 stub。要么真正接 Health Connect，要么删掉」。本稿选"真正接"，并且不再把自己锁死在"只读步数/睡眠"——用户明确要求放开数据类型范围、开放写入，按这个方向重新设计。

## 0. 修订记录

- **v1**：范围定在"只读步数/睡眠"，理由是沿用 `PLAN-life-capabilities.md` §5 的既定措辞，外加几条我自己加的顾虑（数据源可用性、用例还没有、心率解读风险）。
- **v1 → v2**：用户指出"现在要完善功能就要推翻前面不合适的调子"，明确要求：① 扩大数据类型（心率/血氧/体重等）；② 开放写入（不止只读）。v2 把这两条加回来，同时把"数据类型"做成可扩展的注册表而不是每加一种就重新设计一遍，把"写入"接入项目已有的风险分级确认模式（`docs/specs/hub-contract.md` 的分层审批思路），而不是无确认直接写——这条不是新的"调子"，是写错健康数据有真实后果的责任机制，和之前语义判断要限流、要首次确认是同一类考量，不是我想藏能力。

---

## 1. 结论

- **读写都做**，数据类型从"只做步数/睡眠"改成一张可扩展的类型清单（步数、睡眠、心率、血氧、体重，架构上支持以后再加新类型而不用重新设计）。
- **写入走确认，不是无脑开放**：参考项目里 `hub-contract.md` 已经用的风险分级模式——语义明确的写操作走"一次确认，之后可选`always`"，不是每次都问，也不是完全静默写入。这条是责任机制，不是能力限制。
- 真正不做的只剩两条，而且都是安全边界而不是"克制"：① 不代替用户做医疗诊断性表述（心率高了可以建议"要不要坐下歇会儿"，不能说"你可能有心律不齐"）；② 不做常驻实时监测（按需读，不是 7×24 盯着）。

---

## 2. 现状（`HealthManager.kt`）

同 v1：`isAvailable()` 写死 `Build.VERSION.SDK_INT >= 34`，会误伤 Android 8~13 上装了独立 Health Connect App 的设备；其余方法全是占位字符串。

---

## 3. 依赖与可用性判定（同 v1，不变）

加 `androidx.health.connect:connect-client` 依赖；用 `HealthConnectClient.getSdkStatus(context)` 判三种状态（`SDK_AVAILABLE` / `SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED` / `SDK_UNAVAILABLE`），替换现在错误的 SDK 版本判断。

---

## 4. 数据类型——可扩展的注册表，不是硬编码五个方法

不为每种数据类型写一个 `readXxx()`/`writeXxx()`，而是定义一张类型表，新增类型只需要加一行配置，不用动调用方代码：

```kotlin
enum class HealthMetric(
    val recordType: KClass<out Record>,
    val readPermission: String,
    val writePermission: String?,   // null = 本期不支持写
) {
    STEPS(StepsRecord::class, "android.permission.health.READ_STEPS", "android.permission.health.WRITE_STEPS"),
    SLEEP(SleepSessionRecord::class, "android.permission.health.READ_SLEEP", "android.permission.health.WRITE_SLEEP"),
    HEART_RATE(HeartRateRecord::class, "android.permission.health.READ_HEART_RATE", "android.permission.health.WRITE_HEART_RATE"),
    BLOOD_OXYGEN(OxygenSaturationRecord::class, "android.permission.health.READ_OXYGEN_SATURATION", "android.permission.health.WRITE_OXYGEN_SATURATION"),
    WEIGHT(WeightRecord::class, "android.permission.health.READ_WEIGHT", "android.permission.health.WRITE_WEIGHT"),
    // 以后再加类型，照着这个表加一行即可，不用重新设计读写路径。
}
```

- **步数 / 睡眠**：聚合口径同 v1（昨天 00:00–24:00 步数求和；昨晚睡眠总时长）。
- **心率**：读最近一次 `HeartRateRecord` 的瞬时值，以及可选的"过去 N 小时平均/静息心率"聚合——先做瞬时值，聚合逻辑留到有真实场景需要时再加，不提前过度设计。
- **血氧**：读最近一次 `OxygenSaturationRecord`。
- **体重**：读最近一次 `WeightRecord`。

每种类型各自独立的 `read()` 方法仍然需要写（Health Connect 的聚合 API 对每种 Record 类型的调用方式不完全一样，注册表统一的是"权限名、类型元数据、UI 展示"这一层，不是假装能用一个万能方法读完所有类型）。

---

## 5. 权限

- 每种类型独立声明 `READ_*` 权限；要写的类型额外声明对应的 `WRITE_*` 权限（见上表）。
- 仍然要声明 `ACTION_VIEW_PERMISSION_USAGE` 的说明页——这是 Health Connect 的硬前提，不随数据类型增减而变化。
- 后台读取权限（`READ_HEALTH_DATA_IN_BACKGROUND`）：同 v1 的评估，视场景决定要不要申请。

---

## 6. 写入能力（v2 新增）

### 6.1 触发方式
不是后台自动写，而是对话触发——用户说"记一下体重 70 公斤"，模型识别出这是一次健康数据写入意图，调用新的 `health` 工具（和 `NotificationsTool`/`LocationOffloadHandler` 这些现成的 offload 工具是同一个层级），工具内部构造对应的 `Record`（比如 `WeightRecord`）写进 Health Connect。

### 6.2 写入前的确认——参考 hub-contract 的分级审批，而不是无脑直接写
`docs/specs/hub-contract.md` 的 C3.0 已经把"风险可判定性决定审批档位"这个思路定下来了（L0 只读可以 `always`，L1 语义写需要 `once`/`always`，L2 盲操作每次都要人批）。健康数据写入套用同一个思路：

- **L1 语义写**：像"记体重 70kg"这种，参数含义清楚（写哪个类型、写什么值），首次写入前给一张确认卡片（"要把体重记为 70kg 到 Health Connect 吗"），用户可以选"仅这次"或"以后这类写入都直接执行"（`always`），不是每次都要点一次确认——这和之前语义判断"首次确认、可长期生效"的体验是一致的，不是重新发明一套新流程。
- 不做"盲写"（比如模型自己编一个数字写进去而不是从用户话里提取的）——这种情况本来就不该发生，如果发生了应该算工具调用参数提取错误，不是"写入功能"本身的问题。

### 6.3 不做的部分
- 不做"自动根据对话内容推断并静默写入"——写入永远是用户明确说了要记录的那一刻触发，不猜测、不在后台自作主张写数据。
- 本期只做前面注册表里列的几种类型的写入，不做覆盖 Health Connect 全部数据类型的通用写入工具（那是另一个量级的工程，且大部分类型用户也没有"手动记一下"的真实需求，比如血氧很少有人会口头报一个数字让手机记）。

---

## 7. 接入 `ContextAssembler`（哪些类型进常驻上下文，哪些走按需查询工具）

不是所有类型都应该塞进每次模型调用都会携带的 `<device-context>` 块——这不是限制能力，是"常驻上下文"和"按需查询"本来就是两种不同的信息获取方式，混在一起会把每次对话的 token 开销都推高，而大部分场景下心率/血氧/体重并不是每句话都用得上：

- **步数、睡眠**：保留在 `ContextAssembler` 的常驻上下文里（同 v1 设计），因为"今天走动少/昨晚睡得少"这类场景几乎每天都可能用到，适合常驻。
- **心率、血氧、体重**：做成一个新的 `health_query` 工具，模型需要时主动调用（比如用户提到"有点喘""胸闷"，模型可以主动查一下最近心率再给建议），而不是每次对话都携带。这样"充分利用模型能力"体现在模型可以主动决定什么时候该查这些数据，而不是不管用不用得上都先耗费 token 塞一遍。
- 这条是架构选择，不是数据类型限制——所有类型都能读到，只是读取方式按"高频/低频"分成了两条路径；如果你后续发现心率也该常驻（比如真做了"运动后自动提醒休息"这种高频场景），改成常驻只是挪一下代码位置，不是重新设计。

---

## 8. 明确不做（这次只剩安全边界，不是能力限制）

- **不做医疗诊断性表述**。心率、血氧这类数据可以用来给生活化建议（"心率有点高，要不要坐下歇会儿"），但不能说成诊断（"你可能有心律不齐/低血氧症"）——这不是克制功能，是避免把一个"读数据 + 给建议"的功能，滑向"用聊天机器人冒充医疗诊断"这种真正会伤害用户的使用方式。建议在喂给模型的 system 提示里加一句明确的边界说明。
- **不做常驻后台实时监测**。仍然是"要用的时候读一次，带缓存"，不是常驻盯着设备传感器。如果以后真有"血氧骤降报警"这种需要持续监测的场景，那是另一个量级的工程（涉及前台服务、更强的电量代价），这次不在范围内，但不是永久拒绝，只是现在没有这个真实需求。
- **写入仍然需要用户明确说过**，不做"模型猜你想记录就自动写"。

---

## 9. UI

- 设置页"健康数据"开关：默认关闭（这条保留——不是能力限制，是隐私默认值的选择，用户点开才会走 Health Connect 的授权流程，这和"允许读心率"本身能不能做是两件事）。
- 开关下面是具体类型的勾选（步数/睡眠/心率/血氧/体重），每种类型对应的权限分别走 Health Connect 的授权流程，用户可以只开部分类型。
- 写入发生时的确认卡片 UI 同第 6.2 节。

---

## 10. 验收标准

1. `HealthConnectClient.getSdkStatus()` 三种结果分支正确处理（同 v1）。
2. 每种已开启类型都能正确读到最新数据，和 Health Connect App 本身显示的一致。
3. 对话里说"记录体重 70kg"，首次触发确认卡片，确认后数据正确写入 Health Connect，且在 Health Connect App 里能看到这条记录。
4. 选"以后都直接执行"后，后续同类写入不再弹确认卡片。
5. 步数/睡眠在 `ContextAssembler` 的常驻上下文里出现；心率/血氧/体重通过 `health_query` 工具按需查询，不出现在每次请求的常驻上下文里。
6. 权限撤销后的降级行为同 v1（不崩溃，明确告知没有权限）。
7. 人工检查几轮"心率偏高"类对话，确认助手的措辞是建议性的，没有出现诊断性表述。

---

## 11. 实施顺序建议

1. 用 `HealthConnectClient.getSdkStatus()` 替换现有错误判断（同 v1 Step 1）。
2. 建立 `HealthMetric` 注册表 + 权限声明 + `ACTION_VIEW_PERMISSION_USAGE` 说明页。
3. 步数、睡眠的读取 + 接入 `ContextAssembler`（常驻路径，优先做，因为用例最明确）。
4. 心率、血氧、体重的读取 + 新建 `health_query` 工具（按需路径）。
5. 写入能力：先做体重（用例最直观："记一下体重"），验证"工具调用 → 确认卡片 → 写入 Health Connect"这条链路，再按需扩展到其它类型。
6. 单元测试：注册表的权限映射、确认卡片的 once/always 状态机、`health_query` 工具的参数解析。
7. （留到真有需求再做）常驻实时监测类场景。
