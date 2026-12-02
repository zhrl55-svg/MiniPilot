# browser_run 接入探针（T-004，仅 debug/perf）

这个源码集回答一个问题：**把 `browser_run`（T-001，`D:\pocket-agent`）塞进
MiniPilot 现有浏览器的一个标签，会不会打断宿主网页。** 它不是产品功能，也不是
给模型的新工具——只有 debug/perf 编译，release 不带，调试 RPC 用反射进入。

## 组成

| 位置 | 作用 |
| --- | --- |
| `PocketBrowserRunProbe.kt` | 探针本体：接入、跑脚本、前后回归、宿主 client 计数、driver 可见性 |
| `app/build.gradle.kts` 的 `src/probe/kotlin` | 只挂到 `debug` 与 `perf` 两个 source set |
| `debug/BrowserProbeBridge.kt` | 从 RPC 分发器反射调用探针（main 里唯一新增的小文件） |
| `BrowserUseManager.hostPageFinishedCount` | 宿主 client 的 `onPageFinished` 计数器（只计数，无行为） |
| `libs/pocketagent/pocket-agent-*.jar` | T-001 产物，不入库，由 pocket-agent 构建 |

## 构建 JAR

```
cd D:\pocket-agent
gradlew jar
cp build\libs\pocket-agent-0.1.0-m1-p0.jar <minis>/src/android/app/libs/pocketagent/
```

## 调用

```
adb forward tcp:5321 tcp:5321
# params: {"mode":"run","script":"<browser_run JS>","regressionUrl":"https://example.com/"}
# method: debug.browser.runProbe
```

`mode=timeout` 用很小的 `timeoutMs` 验证超时兜底。返回值里逐项对应 T-004 的
六条验收数据（`regression`、`hostClientCounts`、`run`、`driver`、`settings`）。

## 如何移除

删掉 `src/probe/`、`BrowserProbeBridge.kt`、`DebugRPCHandler` 里的
`debug.browser.runProbe` 分发行、`DebugMethodRegistry` 里的 MethodSpec、
`build.gradle.kts` 的两处 source set 与 afterEvaluate 依赖、`.gitignore` 的
`src/android/app/libs/pocketagent/` 规则，以及 `BrowserUseManager` 的两处计数
改动即可。探针不碰 UI、不碰工具面、不改 `browser_use` 签名。
