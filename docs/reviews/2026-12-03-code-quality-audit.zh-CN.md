# 源码与测试质量审查

审查以 `dev` 的 `aa6473e047ef0525b5293e65d5501e788de2551e` 为基线。使用同一规则扫描基线和任务分支的自有源码、构建脚本和测试。上游固定夹具及 KaTeX 发行产物由其来源检查覆盖。

## 统计

| 检查结果 | 基线 | 首批修复后 |
| --- | ---: | ---: |
| 扫描诊断 | 2,730 | 2,261 |
| 有诊断的文件 | 536 | 467 |
| 超过 500 行的文件 | 118 | 105 |
| 未使用导入（Detekt、Ruff） | 232 | 0 |
| 空捕获或没有失败反馈的分支（Detekt `EmptyCatchBlock`、Ruff `S110`、ESLint 对应规则） | 38 | 2 |
| 可静态解析的 Python 和 JS/TS 导入循环 | 2 | 0 |

一个位置可能同时违反多条规则。运行 `npm --silent run lint -- --all --json` 可生成当前全仓清单；`npm run lint -- --base <基线>` 检查提交引入的诊断及超长文件是否继续增长。

## 已验证的修复

- 独立拆出工作台消息去重、审批卡按钮和工具卡摘要。上下文过滤器将词表、消息分类、正文和偏移映射分为独立职责，保留公开签名。定向 Android 测试覆盖本地占位与已确认消息合并、相同正文的独立消息、卡片交互以及协议正文偏移。
- 将手机 MCP 的请求结构和 HTTP 路由移出桥接服务。固定服务和仿真 Host 分开依赖查找、密钥初始化、会话和传输。原有固定来源检查通过，手机 MCP 套件执行 50 项，另有 4 项跳过。
- 缩小 Remote ID 编解码异常范围。RTC 和屏幕资源清理保留后续清理步骤，诊断使用固定错误码。Rust SDK 拆开分配器、WASM 入口和内核调用，使用编译后的插件验证短信请求走到契约约定的原语。
- Journey 和 E2E 测试报告反映实际执行结果。缺少设备、步骤无法验证、清理失败或报告无法写入均不会产生通过结论。专项回归覆盖暂存区规则变更、跨文件导入、控制块嵌套、Journey 设备命令反馈和 E2E 报告状态。Journey 自动选择唯一在线设备，多台在线时用 `ANDROID_SERIAL` 指定目标，后续操作绑定所选设备。断网场景会恢复运行前的网络状态。

## 待治理范围

| 入口 | 当前规模 | 需要保留的回归 |
| --- | ---: | --- |
| `apps/android/conversation-ui/src/main/kotlin/com/openandroidintelligence/conversation/state/WorkbenchController.kt` | 7,333 行 | 发送、历史恢复、事件代次和 Agent 问题归属 |
| `apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/RemoteRuntime.kt` | 3,691 行 | 账号和 Host 切换、探测取消、恢复顺序 |
| `apps/android/conversation-data/src/main/kotlin/com/openandroidintelligence/conversation/data/remote/RemoteTimelineProjection.kt` | 3,357 行 | 原生事件顺序、各 Agent 的正文和执行步骤投影 |
| `apps/android/conversation-domain/src/main/kotlin/com/openandroidintelligence/conversation/sanitizer/ContextInjectionFilter.kt` | 1,863 行 | 消息来源、保护区间、分段拼接及原始偏移 |

余下超长文件包括 Android 的 97 个 Kotlin 文件、5 个 Python 文件和 3 个 JavaScript 文件。大量历史 Kotlin 捕获仍需按网络、磁盘、系统 API 等实际失败边界逐处收窄。部分 `runCatching` 和不带类型信息的回调需要人工核实取消传播。仓库内 Python 和 JS/TS 的静态导入支持循环检查，其余语言的动态依赖及测试质量需要持续复核。

老版 `e2e/android-cli` 用例仍依赖独立 Hermes 插件检出和旧的网关一致性命令。仍有两个空捕获，分别在 `e2e/android-cli/run-e2e-orchestrator.py` 的布局读取与模拟工作树清理分支。现行 E2E 框架的本地固定服务与仿真 Host 回归通过。真机、真实 Host 和 APK 按各自验收结果另行确认。
