# Open Android Intelligence (OAI) 全局项目架构说明

Open Android Intelligence（OAI）将 Android 手机与电脑或服务器上的多种 AI Agent 安全连接起来：用户在手机端随时接续与各类 Agent 的原生会话，电脑端 Agent 亦可在手机本机显式授权后读取手机消息或操控屏幕，同时无需 Root 手机，也不在手机本地运行大模型。

---

## 1. DSH Remote 三端架构

当前仓库采用 **DSH Remote** 架构（上游固定参考 `liguobao/ds-harness-remote@fe8a6017e4cc4ce6c44ed4c0dd57485d17490cbc`，发布版 `0.6.11`），由三端协作组成：

```text
+-------------------------------------------------------------------+
|  1. Android 宿主（OAI Mobile App）                                 |
|  - Remote Client：发现电脑 Host / Backend / Workspace 并发起聊天   |
|  - OAI Virtual Host（oai.android）：暴露 harness/phone-capabilities |
|  - 平台内核（platform-kernel）与本机授权：唯一能力裁决权威            |
+-------------------------------------------------------------------+
                ^                                  ^
                |  Noise_IK_25519_ChaChaPoly_SHA256 |
                |  选路：LAN -> P2P -> TURN -> Relay |
                v                                  v
+-------------------------------------------------------------------+
|  2. DSH Remote 服务层（官方服务或兼容自托管地址）                   |
|  - 账号认证、同账号设备目录、在线状态、WebRTC 信令、TURN 与密文 Relay |
|  - 不授予手机设备能力，不保留 OAI 旧独立中心服务                      |
+-------------------------------------------------------------------+
                ^                                  ^
                |                                  |
                v                                  v
+-------------------------------------------------------------------+
|  3. 电脑端 Agent 后端（Host）                                      |
|  - 原生 DSH：通过内置 remote_* 工具直连 phone-capabilities 工作区   |
|  - 外部 Agent（Claude Code / Codex / OpenCode / Hermes ACP）：     |
|    经 DSH 进程内桥 + oai-android-mcp Stdio MCP 调用 android_* 工具 |
+-------------------------------------------------------------------+
```

### 三端职责划分

1. **Android 宿主客户端与虚拟主机门面**
   - **主动客户端（Remote Client）**：管理单一活动 Remote 账号下的桌面端发现、原生会话、流式输出、附件上传与离线加密历史缓存；应用退居后台且无待处理推送任务时可按系统条件休眠。
   - **被控虚拟主机（OAI Virtual Host）**：以被控身份注册至同账号设备目录，固定提供 `backend: "harness"`、`workspaceId: "phone-capabilities"`、常驻总线会话 `control-bus` 以及按任务创建的独立 `taskSessionId`。手机端不运行本地 LLM，仅解析确定性控制信封或等价 CLI 简写，并维护持久化 `request_id` 防重回执账本（契约见 [oai-control-rpc-v1.md](docs/contracts/oai-control-rpc-v1.md)）。
2. **DSH Remote 服务层**
   - 提供账号成员校验、设备目录发现、WebRTC 信令、TURN 凭据与加密流量中继。所有跨端业务载荷均运行在 `Noise_IK_25519_ChaChaPoly_SHA256` 端到端加密通道之上；服务端与同账号关系均不构成对手机端设备能力的自动授权。
3. **电脑端 Agent 后端**
   - 宿主拥有会话正文、历史、模型与工具执行的唯一权威。原生 DSH 直接通过内置 `remote_*` 工具与手机 `phone-capabilities` 通信；外部 Agent 通过电脑侧 DSH 进程内桥与 [手机 OAI MCP](integrations/oai-android-mcp/README.md) 暴露的 `android_*` Stdio 工具操控手机，不复制 Remote 凭据或私钥，也不支持跨工作区委派。

---

## 2. 仓库顶层目录与技术栈职责

```text
open-android-intelligence/
├── apps/android/              # Android 客户端与虚拟主机多模块工程（Kotlin / Compose / Gradle）
├── plugins/                   # 6 个官方 Rust WASM 手机能力插件、Rust SDK 与 JSON Schema
├── plugin-tooling/            # .alp 插件包构建与 Ed25519 数字签名工具（TypeScript）
├── integrations/              # 外部工具接入：oai-android-mcp 与 oai-phone-control Skill
├── tools/                     # 智能测试调度、CI 影响分析、固定上游完整性与 i18n/质量门禁
├── e2e/                       # 端到端真机/CLI 自动化验证脚本
├── assets/readme/             # README 可视化图片与可编辑 SVG 源文件
├── docs/                      # 跨端接口契约与开发指南（索引见 docs/README.md）
├── Makefile / .env.example    # 本地统一构建入口与环境变量模板
├── CONTEXT.md                 # 项目核心领域词汇表
├── AGENTS.md / CLAUDE.md      # 工程规范（AGENTS.md 为唯一权威）
├── PROJECT.md                 # 本文件：全局项目架构说明
└── TEST_INFRA.md              # 全局测试与质量门禁体系说明
```

### 2.1 `apps/android/` 多模块拓扑（26 个 Gradle 模块）

构建配置基于 **Gradle 9.6.0**、**AGP 9.5.3**、**Kotlin 2.2.10** 与 Jetpack Compose（Compose BOM `2026.12.00`；JDK 21 运行构建与 Robolectric 测试，产物目标字节码 Java 17，`compileSdk 37.1` / `targetSdk 35` / `minSdk 31`，未进入主 APK 的独立模块保留 `minSdk 34`）。按 [settings.gradle.kts](apps/android/settings.gradle.kts) 划分如下：

| 模块分类 | 模块列表 | 核心职责 |
| --- | --- | --- |
| 应用入口壳 | `:app`、`:assistant-holder` | `:app` 承载主界面、设置中心、会话工作台与 `full`/`play` 双构建变体（`full` 支持运行时插件，`play` 禁用）；`:assistant-holder` 承载系统默认数字助理与圈选截图入口 |
| 通信与协议门面 | `:gateway-client` | 承载 DSH Remote 客户端、Noise 通道、传输路由与 OAI Virtual Host 门面；唯一允许持有通用出站网络能力的业务模块 |
| 平台内核与安全基础设施 | `:platform-kernel`、`:plugin-package`、`:plugin-runtime-wasm`、`:plugin-ui`、`:policy-engine`、`:encrypted-store`、`:core-model` | `:platform-kernel` 负责插件生命周期、权限裁决与审计日志；`:plugin-package` 负责 `.alp` 解包与 Ed25519 验签；`:plugin-runtime-wasm` 运行受保护插件 WASM 沙箱；`:policy-engine` 评估风险与授权策略；`:encrypted-store` 提供端上加密存储 |
| 会话领域、设计系统与展示层 | `:conversation-domain`、`:conversation-data`、`:conversation-ui`、`:design-system`、`:ui-resources` | `:conversation-domain` 与 `:conversation-data` 管理 `AgentEndpoint`、会话状态、附件与加密历史镜像（零 UI 资源依赖）；`:conversation-ui` 提供时间线、思考卡片、斜杠命令等组件；`:design-system` 提供 MD3 主题、动效与公共原语；`:ui-resources`（出度为 0，包名 `com.openandroidintelligence.ui.resources`）托管全量国际化 XML 字符串资源 |
| 能力端口与设备采集/控制 | `:artifact-ports`、`:capability-ports`、`:capability-sync-runtime`、`:control-ports`、`:device-primitives`、`:screen-control`、`:notification-control`、`:notification-host`、`:notification-collector`、`:sms-collector`、`:call-log-collector` | 封闭的能力接口契约与底层执行模块。`:screen-control` 与 `:device-primitives` 负责原生 Kotlin 无障碍语义树读取、SoM 截图与无焦点悬浮确认/急停控制；其余采集模块分别负责通知、短信与通话记录的受控读取与主动推送 |

### 2.2 `plugins/`、`plugin-tooling/`、`integrations/` 与 `tools/`

- **`plugins/`（Rust → WASM）**：基于 Rust `1.90.0`（`wasm32-unknown-unknown`）与 `plugins/sdk-rust/` 开发，由 `plugins/schemas/` 约束输入输出契约，包含 `notifications`、`sms`、`call-log`、`screen-reader`、`screen-capture`、`screen-control` 共 6 个官方能力插件。屏幕高频感知与控制优先复用原生 Kotlin `:screen-control` 与 `:device-primitives`，离散数据能力运行于 WASM 沙箱；`full` 变体构建时可将已签名 `.alp` 资产打入 APK 并经 `AlpVerifier` 校验加载。
- **`plugin-tooling/`**：基于 TypeScript（Node.js `>=24.18.0 <25`）与 Vitest，负责将 WASM 与 `manifest.json` 打包为确定性 `.alp` 容器并完成 Ed25519 数字签名。
- **`integrations/`**：`integrations/oai-android-mcp/` 提供 DSH 进程内桥与 Stdio MCP Server（仅暴露 `android_*` 工具）；`integrations/skills/oai-phone-control/` 提供 AI Agent 手机控制标准 Skill。
- **`tools/`**：包含智能测试调度与 CI 影响分析（`smart-test.py`、`tools/ci/`）、固定上游完整性门禁（`check-remote-sources.mjs`）、Android 国际化双门禁（`check_hardcoded_chinese.py`、`check_string_resources_integrity.py`）与固定来源互通探针（`tools/remote*`）。

> 早期独立中心服务 `oai-core`、旧 Gateway 适配层及 `legacy/` 历史归档模块已在 DSH Remote 架构下退役并从主工程移除。

---

## 3. 本机安全边界原则

1. **Android 安装实例是本机授权唯一权威**：Remote 登录认证、同账号设备发现或端到端加密通道建立，均不自动赋予任何电脑或 Agent 访问手机数据的权限。
2. **按能力独立开关与三级模式**：每项设备能力均拥有独立开关与模式控制（默认「每次手动」，可选「允许只读」或「自动允许」）；切换账号、Remote 服务或后端不重置本机授权策略。
3. **敏感动作与悬浮急停保护**：发送短信、屏幕交互等敏感动作强制手机本机弹窗或通过无障碍无焦点悬浮窗（`TYPE_ACCESSIBILITY_OVERLAY`）确认，并全程保留紧急停止入口；穿透确认浮窗的手势请求一律拒绝。
4. **锁屏状态保护**：设备锁屏期间仅允许已明确授予后台权限的数据请求，严禁读屏、截图及任何屏幕操控行为，且不从锁屏拉起界面或自动解锁。
5. **插件信任模式隔离与网络收口**：受保护模式（WASM 沙箱）严格限制内存、CPU 与私有存储；开发者信任模式仅在用户显式启用且仅在 `full` 变体中可用。全仓由 `noVpnSurfaceCheck` 门禁拦截 VPN/TUN/路由/代理表面及未登记出站网络调用，除 `:gateway-client` 与显式登记的公开版本检查之外不存在隐蔽网络通道。
