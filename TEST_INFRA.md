# Open Android Intelligence (OAI) 全局测试与质量门禁体系

在仓库根目录执行命令。新工作树先用 `npm run agent:status` 查看分支、提交、变更数、提交钩子和当前测试入口选用的工具链。它只读本地状态，不访问 GitHub 或真机。

## 1. 三级验证体系

仓库通过根目录 [package.json](package.json) 统一封装三级命令，底层均调用 [tools/smart-test.py](tools/smart-test.py)：

| 验证级别 | 触发命令 | 核心定位与执行内容 | 适用时机 |
| --- | --- | --- | --- |
| **Fast** | `npm run test:fast` | 固定上游来源、硬编码文案和网络边界检查，按改动补充轻量测试 | 日常改动 |
| **PR** | `npm run test:pr` | 加入字符串资源完整性、Remote 互通、受影响模块和 App 分组回归 | 提交前 |
| **Full** | `npm run test:full` | 全部工具及 Android 模块、Full 与 Play 变体回归 | 发布前 |

手机功能先运行 `npm run test:phone-skill`。真机按[授权范围选择场景](tools/remote/README.md#真机抽查)，连接与待命按[验证指南](skills/verify-android-dsh-remote/SKILL.md)取证。模拟回执不能证明真机操作效果。

协议测试 `npm run test:remote` 使用 Node 24.18.0 或更高的 24.x 版本。系统版本不符时，Linux x64 会尝试复用已安装的仓库工具链，不自动下载。其他平台请先切换到兼容的 Node 版本。

本地和两条 CI 统一运行 `python3 -m tools.e2e.offline`。新自测放在 `tools/e2e/test_*.py`，需要设备的场景放在 `tools/e2e/scenarios/`。离线自测使用 Python 开发依赖（含 Pillow）和本机回环服务，首次准备需在 `tools/remote-server` 与 `tools/remote-interop` 分别运行 `npm ci`。它不访问手机或外部模型。

单独修改安装占用工具也会触发 `npm test`。修改分发脚本或签名校验时，本地另测脚本和包体边界，PR 的快速门禁使用 Java 21、Android SDK 和测试证书验证实际重压缩、对齐和重签名。未知变更和全量检查也包含这组验证。

> 支持附加 `-- --since <git-ref>` 指定增量比对基线（例如 `npm run test:pr -- --since origin/dev`）；未指定时自动探测 `origin/dev` merge-base 或 `HEAD~1` 并合并当前未跟踪与未提交变更。

---

## 2. 变更影响分析与 Android 任务规划

### 2.1 影响分类器：`tools/ci/impact.py`
`tools/ci/impact.py` 是本地 `smart-test.py` 与 GitHub Actions 工作流共享的唯一调度真相源，将新增、移除、重命名和未提交的文件映射到需要运行的测试组。组名与模块对应关系见 [Android 任务清单](tools/ci/android_tasks.py)。

- 日常 PR 的 `android-app-compile` 执行改动文件中已登记的 App 测试类。对话改动加测归档重开、流式存储、附件、草稿恢复和权限，手机改动覆盖整个手机组。Full 合并去重，涉及权限与引导、待命、备份或分发时另跑对应 Play 测试。没有匹配用例时只编译。
- 本地 PR、发布或全量检查保留各自的原有回归范围，同一变体按类去重。未知路径、缺少有效差异或构建契约改动会扩大范围。具体触发条件见[影响分析](tools/ci/impact.py)和[变体选测](tools/ci/impact_android.py)。

### 2.2 Android 定向回归

```sh
npm run test:android -- :app:testFullDebugUnitTest --tests=RemoteRuntimePhoneTest
npm run test:android -- :app:testPlayDebugUnitTest --tests=SettingsBackupAuthorizationRollbackTest
```

[本地入口](tools/run-smart-test.sh)优先使用显式配置的 JDK、SDK 和 `OAI_TOOLCHAINS_ROOT`。关联工作树缺少 Android SDK 时，会复用主仓库的工具链和 Gradle 锁，保留工作树已有的 JDK 21 和固定 Node。锁依赖 `flock`。直接运行 `./gradlew` 不经过这把锁。SDK 36 用例提示 `requires Java 21` 时检查 `JAVA_HOME`。强制重跑多个任务时，逐个任务添加 `--rerun`。

共享锁被占用时，终端会先提示等待，再提示开始。每个实际运行的单元测试任务会输出本次成功、失败和跳过数。`UP-TO-DATE` 和 `FROM-CACHE` 表示复用结果，单独记录。定向重跑会替换同一任务的 XML，汇总时请使用当次日志。

复现并发故障时，像 [RemoteRuntimePhoneTest](apps/android/app/src/test/kotlin/com/openandroidintelligence/mobile/phone/transport/RemoteRuntimePhoneTest.kt) 一样固定事件顺序。例如先让通道就绪，再延迟电脑选择通知，断言没有重复探测，并核实旧通道事件不会改变当前连接。

### 2.3 流式回复模拟器验收

在已启动、已解锁的专用 Android 模拟器上检查流式显示、滚动、光标和触觉请求。用实际模拟器编号替换示例中的 `emulator-5554`。需要 SDK 的 `platform-tools` 和 `cmdline-tools/latest`，录屏另需 `ffprobe`。

```sh
python3 tools/e2e/run.py --scenario streaming_reply --device emulator-5554
python3 tools/e2e/run.py --scenario streaming_reply --device emulator-5554 \
  --stream-test liveHapticPreferenceAndReducedMotionUseSimulatedHapticSink --record
```

入口先核验独立的 `.streamingacceptance` 调试包、测试包和运行器。切回较早分支时允许覆盖安装这两个调试包，保留数据和普通应用。Linux 和 macOS 上，共用工具链目录的工作树会按模拟器编号排队，从安装到测试和录屏结束都独占该模拟器。其他环境或不同工具链目录并行验收时，请分配不同的模拟器。

默认运行 `StreamingReplyInstrumentedTest`，当前工作树含 `ReplyContinuityInstrumentedTest` 时一并运行。缺项、跳过和失败都会返回非零。用 `--stream-test` 指定单个方法可缩短复测时间。

每轮在 `build/reports/e2e/streaming-*/` 单独生成报告和构建日志。用例上报的帧数、显示耗时和触觉请求次数会写入 `measurements.json`。仅显式加 `--record` 时录制模拟器整个屏幕，视频为同目录的 `screen.webm`。请使用不含私人内容的模拟器。样本来自本地，真实网络和马达手感需另行验证。

### 2.4 模拟器连接真实助手

先运行 `npm run agent:status` 检查本地依赖。它按照 [Python 项目声明](pyproject.toml)核对解释器版本，检查所选 SDK 内的 adb、录屏工具、Python 模块和 Host 路径。它不会连接手机、启动网关或显示密钥与本机路径。若未激活其他环境，检查优先使用本工作树的 `.venv/remote-e2e`。首次准备时可运行以下命令，后续终端只需重新激活。验收不依赖上次的报告目录。

```sh
python3 -m venv .venv/remote-e2e
source .venv/remote-e2e/bin/activate
python3 -m pip install uiautomator2 Pillow
```

使用专用、无私人内容、无锁屏密码的模拟器和已获准调用的测试模型。测试会创建真实会话并使用模型配额。先在专用 Python 环境安装 `uiautomator2` 与 Pillow，准备项目的 Node、Android SDK 和 `ffprobe`。在本机设置 `OAI_E2E_HOST_PLUGIN` 指向已安装的官方 Host 插件入口，`OAI_E2E_DSH_MANIFEST` 指向本机 DSH 的包清单。

```sh
npm run test:android -- :app:assembleFullDebug
adb -s emulator-5554 install -r apps/android/app/build/outputs/apk/full/debug/app-full-debug.apk
node tools/e2e/real_remote_host.mjs
```

该命令用回环服务和独立账号启动两个验收 Host，在系统临时目录注册独立项目。把它输出的 `OAI_E2E_REAL_CONFIG` 导出到另一个终端。使用已安装本次构建的设备编号，保留原数据。首次从引导页进入。关闭手机的「允许后台任务」后运行恢复用例。

```sh
python3 tools/e2e/run.py --auth-mode real-host --device emulator-5554 --record \
  --scenario agent_history_and_send --agent pi --rounds 5 --report-dir build/reports/e2e/pi
python3 tools/e2e/run.py --auth-mode real-host --device emulator-5554 --record \
  --scenario agent_message_identity --agent antigravity --rounds 20 --report-dir build/reports/e2e/agy
```

| 场景 | 实际操作及断言 |
| --- | --- |
| `agent_history_and_send` | Pi、OpenCode、Hermes 分别新建，展开原生菜单，检查备选项确实能点、强度与权限勾选和入口值相同，收起后保留默认值。专用验收环境需要提供可切换的选项。收发后离开，从历史重开并继续发送。默认两轮，指定 `--rounds` 时至少两轮。用 `--model` 指定含提供方的模型标识时只接受完全匹配，`OAI_E2E_EXPECT_MODEL` 用于核对 Pi、OpenCode 的初始模型全名。 |
| `agent_session_controls` | 在 Antigravity 切换模型、强度和权限，检查勾选、返回及首发。 |
| `agent_message_identity` | 连续多轮核对 Host 每次收到一个请求、原生终态、屏幕上本轮各一个问答气泡。 |
| `agent_foreground_recovery` | 先进入连接设置，核对当前账号的「允许后台任务」开关和关闭说明并截图。状态不符时停止，不代替用户改开关。每轮实际按 Home、锁屏和解锁，核对进程未变、原会话上轮回复唯一，然后续发。若进程退出，按原进程号报告系统原因码，不自动重发。 |
| `agent_switch_during_disconnect` | 临时暂停专用测试转发，检查断线时的选择入口，再恢复网络、换助手、切到第二台电脑收发并返回。 |
| `agent_send_failure` | 测试断线时的未发原文、气泡和重连不重发，再验证手动发送。 |

收发与去重用例完成后，可用独立的 Host 按重开时的会话编号只读查档，检查每个测试短句和对应回复各出现一次，结果保存在 `archive.json`。

```sh
node tools/e2e/verify_agent_history.mjs pi build/reports/e2e/pi
node tools/e2e/verify_agent_history.mjs antigravity build/reports/e2e/agy
```

每个场景使用独立报告目录。核对 `report.html`、`report.json`、`apk.sha256` 和截图。录屏按轮次单独保存，长轮次在采集界面时每约 120 秒换段并逐段检查视频帧。单次回复最长等 10 分钟，等待时不重复发送。测试服务中输入 `q` 正常退出。收到 `SIGINT` 或 `SIGTERM` 时停止后续派发，退出码分别为 130 和 143。设备恢复或服务关闭失败会附加脱敏诊断，保留最先发生的错误。报告可能含本机助手列表、工作区名称与模型配置，外发前应脱敏，账号配置文件不可公开。

#### 原生 Codex 命令菜单

使用同样的专用模拟器与 APK、支持 `codex.commands.v1` 的官方 Remote Host（已核对 0.7.0），并确保 `PATH` 上有与之配套的 Codex。启动时指定 `--codex-commands`。启动器使用临时配置和独立回环账号，新建一条隔离工作区的测试会话，并确认原生 Codex 已加载工作区内的验收技能。为使会话进入历史，预置首问会收到本机生成的固定终止响应，无需访问外部模型。

```sh
node tools/e2e/real_remote_host.mjs --codex-commands
```

在另一终端导出启动器输出的 `OAI_E2E_REAL_CONFIG` 后运行。保留测试应用数据，使用本轮 Host 对应的隔离账号。

```sh
python3 tools/e2e/run.py --auth-mode real-host --device emulator-5554 \
  --agent codex --scenario codex_commands --report-dir build/reports/e2e/codex-commands
```

验收会保留应用数据并冷启动测试应用，打开预置的原生 Codex 会话，先确认历史消息和分片传输回执。`codex.app.transfer.commit` 的外层日志没有内部方法名。打开历史时允许成功的分片传输，菜单操作期间出现此类传输则因用途无法确认而失败。

在输入框键入 `/` 和 `$` 后分别核对候选，再用前缀筛选技能和 `/skills`，确认点选只填入草稿。手动发送 `/skills` 后核对结果中的验收技能。报告记录 `dsh/skills` 的成功次数，核对测试期间的会话创建、普通生成与 ACP 调用均为零。缺少原生技能或无法读取 Host 回执会使验收失败。此场景仅记录脱敏断言与计数，关闭截图、语义树转储和录屏。测试结束后在启动器终端输入 `q`。

## 3. 核心专项质量门禁

### 3.1 固定上游完整性门禁：`npm run lock:check`
由 [tools/check-remote-sources.mjs](tools/check-remote-sources.mjs) 调用 [tools/remote-source-integrity.ts](tools/remote-source-integrity.ts) 执行，在 `fast`、`pr`、`full` 级别及每次 CI 中必跑。核验以下目录的 SHA-256、字节长度、Git blob 校验和与清单完备性（禁止存在未登记文件或符号链接）：
- `tools/remote/fixtures/dsh-remote/` 与 `tools/remote/fixtures/media-upstream/`
- `tools/remote-server/fixtures/`
- `tools/remote-interop/fixtures/`、`release-fixtures/`（`v0.6.11`，`fe8a6017e4cc4ce6c44ed4c0dd57485d17490cbc`；核对的 main 为 `266583c2c0d40cf26b303ad27ff0345630802d70`）、`harness-fixtures/`（`0.2.2-rc.1`）
- `tools/remote-interop/plugin-fixtures/dsh-remote/`
- `apps/android/gateway-client/src/test/resources/dsh-remote/`（`SHA256SUMS`）
- `apps/android/gateway-client/src/main/assets/licenses/remote/`（`sources.json`）

### 3.2 Android 禁用表面门禁：`noVpnSurfaceCheck`
定义于 [apps/android/gradle/mvp-forbidden-surfaces.gradle.kts](apps/android/gradle/mvp-forbidden-surfaces.gradle.kts)，挂载至根工程 `check` 生命周期及所有增量级别：
- **全局绝对禁止**：任何模块与源码（含 Owner）均禁止出现 `VpnService`、`BIND_VPN_SERVICE`、`TunInterface`、`TUN`、`addRoute`、`setHttpProxy`、`ProxyInfo`、`LocalAPI`、`Listen(`、`Dial(`。
- **出站网络归属控制**：禁止未登记模块或文件使用 `URLConnection`、`WebSocket`、`HttpClient`、`OkHttpClient`、`ServerSocket`、`DatagramSocket`、`Socket`、`openConnection(`、`createSocket(`。出站传输收口于 `gateway-client` 模块与显式登记的文件（如 `AppUpdateChecker.kt` 及极窄测试夹具/审计文件）。

### 3.3 Android 国际化双门禁
通过 [apps/android/gradle/i18n-quality-gates.gradle.kts](apps/android/gradle/i18n-quality-gates.gradle.kts) 注册为 Gradle 验证任务（`checkHardcodedChineseStrings`、`checkStringResourcesIntegrity`、`verifyLocaleConfigPrerequisites`），并集成至 `smart-test.py`：
1. **硬编码中文扫描器（[tools/check_hardcoded_chinese.py](tools/check_hardcoded_chinese.py)）**：在 Level 1（`fast`）起拦截生产源码中的未豁免中文字符，支持 4 级豁免体系（行内注释 `// i18n-ignore`、注解 `@Suppress("HardcodedChineseText")`、日志/断言/异常/弃用语法自动豁免、中央基线 `apps/android/ci/i18n-baseline.json`）。
2. **XML 资源完整性与引用校验器（[tools/check_string_resources_integrity.py](tools/check_string_resources_integrity.py)，兼容入口 [tools/test_string_resources_integrity.py](tools/test_string_resources_integrity.py)）**：在 Level 2（`pr`）起强制校验 5 条规则：
   - 多占位符（$\ge 2$）强制使用 `%1$s`、`%2$s` 显式位置索引；
   - 孤立未转义 `%`、未转义单引号 `'` 与 `&` 检查；
   - 模块内跨文件资源 ID 全局唯一性；
   - `<plurals>` 合法修饰词与必填 `other` 分支；
   - Kotlin 生产源码引用的 `R.string`/`R.plurals`/`R.array` 必须在默认 `values/` 中存在真实定义。
3. **多语言配置前置校验（`verifyLocaleConfigPrerequisites`）**：启用 `generateLocaleConfig = true` 时校验 `src/main/res/resources.properties` 存在 `unqualifiedResLocale`，并拦截缺失区域前缀 `r` 的非法 `localeFilters` 写法（如报错提示使用 `zh-rCN` 而非 `zh-CN`）。

### 3.4 源码质量门禁

全新环境使用 `make bootstrap`。依赖已就绪时，`make hooks` 仅为本仓库启用提交检查，影响同一仓库的关联工作树。已有自定义钩子时，保留原配置，在原提交钩子里调用 `.githooks/pre-commit`。缺检查工具时运行 `make quality-tools`。

`npm run lint` 检查工作区，提交钩子使用 `--staged`，CI 使用 `--base <提交>`。可执行权限以 Git 索引或相应提交为准。

`npm --silent run lint -- --all --json` 输出全仓诊断。新增规则采用 500 行文件、50 行函数、圈复杂度 10 和控制块嵌套 4 的限值，各工具按对应语言语法计数。增量检查拒绝新增诊断和既有超长文件或函数继续增长。历史超长函数只有在同一作用域内能唯一匹配声明时才可沿用长度基线。全仓模式报告所有现存诊断。退出码 `0` 表示通过，`1` 表示发现违规，`2` 表示工具或源码读取失败。

Kotlin、Java、Python、JavaScript/TypeScript 和 Shell 使用各自的检查器。Python 循环导入按仓库根解析包，再为有 `__main__` 入口、Python shebang 或只能按文件名执行的脚本检查可达导入。JavaScript/TypeScript 也检查可静态解析的循环。源码豁免逐文件核对锁定的路径及摘要，工作区、暂存区和提交范围使用各自的清单与内容。

---

## 4. App 分组回归清单与 JVM 隔离复用

- [App 回归清单](apps/android/ci/app-regression.txt)按功能组织测试。新增测试类要登记到对应的组，CI 规划测试检查缺少、重复或已退役的条目。
- **受控 JVM 复用（[apps/android/ci/app-jvm-reuse.txt](apps/android/ci/app-jvm-reuse.txt)）**：`:app` 测试默认 `forkEvery = 1` 保证进程隔离；仅经同源码、重复、乱序与并行审计通过的测试类才可登记至 `app-jvm-reuse.txt`，由 CI 指定参数开启复用组。

---

## 5. GitHub Actions 流水线协作关系

下表列出主要工作流。

| 工作流文件 | 触发时机 | 职责分工与核心步骤 |
| --- | --- | --- |
| [.github/workflows/remote-client.yml](.github/workflows/remote-client.yml) | 针对 `dev`/`main`/`release*` 的 PR（含全量标签 `labeled`/`unlabeled`）与推送、`workflow_dispatch` | 按影响范围选测。新提交替代同一 PR 的旧运行，普通标签不打断运行 |
| [.github/workflows/android-apk.yml](.github/workflows/android-apk.yml) | 仅 `push` → `main` 与 `workflow_dispatch` | **调试 APK 产物构建**：日常 `feature/*`/`fix/*` PR 分支推送不再自动触发整包 APK 编译，消除与 `remote-client.yml` 的重复编译与并发竞争；`dev` 推送由 `dev-release.yml` 承担预览发布，`main` 推送继续产出 `app-full-debug` 供 `tools/download-latest-apk` 下载 |
| [.github/workflows/ci.yml](.github/workflows/ci.yml) | 面向主分支和手动触发 | 完整检查 Remote 固定来源、工具回归、Android 测试与 APK 构建 |
