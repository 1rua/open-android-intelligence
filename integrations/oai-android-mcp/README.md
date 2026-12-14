# 手机 OAI MCP

DSH 原生 Agent 可直接使用 `remote_*` 工具控机，无需安装此插件。外部 Agent 使用本插件接入手机能力。

该插件只暴露 `android_*` 手机能力，经已安装 DSH Remote 的公开 `runSessionTool` 连接
`harness / phone-capabilities`。不会选择电脑工作区，不提供跨 Agent 委派或任意 RPC。
协议基准为 `liguobao/ds-harness-remote@fe8a6017e4cc4ce6c44ed4c0dd57485d17490cbc`（发布版 `0.6.11`，核对的 main 为 `266583c2c0d40cf26b303ad27ff0345630802d70`）。

## 安装

将该目录作为 DSH Bundle 安装，或在插件管理中选择“从本地目录安装”。Bundle 内的宿主条目默认
`disabled: true`，安装本身不会启用手机桥；需要用户在自己的隔离 profile 的
`cordis.patch.yml` 中为条目 `oai-android-mcp` 填写**非空且绝对**的
`privateConfigPath`，并把 `disabled` 改为 `false`。模板中的空字符串只是必填槽位，不包含
仓库路径或任何用户绝对路径。启用后，插件通过 DSH 注入的 `dsHarnessRemoteClient`、`connection`、`webServer` 在登录身份就绪并绑定当前登录代次后，
签发桥专属随机 bearer、注册已有本机服务的 `/oai-android-mcp/v1` 回环路由，并原子写入私有配置（目录 `0700`、文件 `0600`）。
OAI 专用回环路由由桥自身执行回环地址、`http:` 有效端口（含默认端口 `80`）、精确 `Host`、跨站头拦截与 bearer 校验；
在 DSH `0.3.0-rc.1` 上，仅此桥前缀声明 `auth: 'anonymous'`，由 Connection 检查来源，再由桥验证专属令牌。
DSH 通用受保护路由仍由 WebServer 校验 DSH 登录身份，旧版沿用 `Connection.requestRejection`。
桥令牌不能登录 DSH，单独的 DSH Cookie 也不能调用手机桥。

把生成的 `mcpServers.oai-android` 放入外部 Agent 的原生 MCP 配置。Stdio 只访问该桥，
不用复制 Remote token 或私钥。注销、切服务及卸载后旧配置（含尚未首次使用的配置）会立即失效，需要重新生成配置。
`android_request_result` 读取超长结果时直接在内存中校验字节长度、SHA-256 与内层身份，不会在 `Downloads` 留存副本；
长期保留下载文件仅由显式 `android_read_artifact` 触发。
面向智能体的调用工作流与参数约束见 [OAI Phone Control Skill](../skills/oai-phone-control/SKILL.md)。

调用 `android_list_devices` 确认手机。先在 DSH Remote 面板选中手机，然后在创建任务、审批和取回结果期间保持同一条连接。启用本插件后，DSH 原生创建会话或提交手机请求时也会核对选中的目标和连接。目标未选中或连接换代时，未派发的操作会明确返回 `PHONE_TARGET_NOT_CONNECTED` 或 `PHONE_TARGET_CONNECTION_CHANGED`。DSH 原生工具可按原 `operationId` 回查。桥已确认任务 ID 时会保留 `denied/not_started`，同进程、同授权代次可按原 `request_id` 和任务查询。工作区发现、`control-bus` 上的能力预检和原请求状态查询仍支持临时连接。

插件启用时为两种入口安装连接检查。写入适配不可用时返回 `DSH_PHONE_CONNECTION_GUARD_UNAVAILABLE`，能力预检和回执查询继续通过各自入口。

首次读树或截图可省略 taskSessionId 并返回新任务。后续必须传同一 taskSessionId，动作同时传
snapshotId。等待手机批准时返回
`awaiting_confirmation`，通过 `android_request_result` 继续读取当前任务正文，
通过 `android_request_status` 查询最小持久回执，或 `android_cancel_request` 精确取消原请求。
停止观察、Stdio 退出和本机 HTTP 超时均不代表手机请求已取消。

手机主动推送直接向用户已选的 Agent 会话提交完整中文通知或短信，包含来源或发件人、可选通知标题、当地时间及数字时区偏移和完整正文。消息为一个文本块，超限时逐目标报告失败，结果未知不自动重发。该路径无需本 MCP 插件。控机请求仍按手机既有本机策略、系统权限和必要的人工确认裁决。

短信发送及 SoM 仅在手机真实提供者、授权和本机确认落实后可用；当前缺少的能力返回明确错误。
在项目根目录执行 `npm run test:phone-mcp:unit`，使用真实 MCP SDK Stdio 客户端检验列工具与调用；
它只覆盖 Node 单元回归。完整准入执行 `npm run test:phone-mcp`，同时覆盖下述 Kotlin 原工具互通。
平台数据使用隔离替身，不能作为真机验收。

原生手机屏幕工具直接进入 Kotlin 内核目录，保留独立的读树、截图和控制权限。确认与急停
通过 `TYPE_ACCESSIBILITY_OVERLAY` 显示，所有远端节点、坐标与穿越胶囊的手势均拒绝。
动作完成后保持手机全局执行权，等待 400ms 布局静默或 3000ms 硬期限后返回最新观测；
动作执行结果与界面是否稳定分别报告，超时不会重试动作。自动观测仍要求独立的只读许可。
SoM 使用 Android 34 起的窗口截图排除胶囊。较低系统版本仅在能核对安全浮层几何、位置和
截图时序时使用整屏遮蔽，否则安全拒绝。标记与 WebP 编码均在手机端完成。

固定上游互通探针由项目根目录的完整命令准备当前源码的 Android JVM 类再运行：

```bash
npm run test:phone-mcp:interop
```

命令需要 JDK 21、Android SDK 和已安装的 MCP 依赖，复用 `GRADLE_USER_HOME`（未设置时使用 Gradle 默认缓存）。
先执行 `:gateway-client:compileDebugUnitTestKotlin`，由 Gradle 核对当前源码与依赖；编译失败不运行旧产物，
缺类、缺运行依赖、Java 提前退出或 RPC 超时均失败。随后加载有 SHA-256 和许可证记录的未修改上游源码。
探针覆盖真实手机门面和控制总线；系统采集器与账号只使用隔离数据，不连接日常 Host 或账号。
