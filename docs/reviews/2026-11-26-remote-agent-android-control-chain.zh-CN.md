# 远程 Agent 控制 Android 手机链路审查

外部 Agent 调用 `android_*` 时，标准 Stdio 配置会在电脑本机遇到 DSH 身份校验，手机收不到请求。原生 DSH Agent 调用 `remote_*` 时，手机可能已经受理指令。如果工具使用临时连接，调用返回就会关闭连接，手机随即取消仍在排队或等待本机确认的动作。两者在用户侧都可能表现为“控机失败”，所需日志分别来自电脑本机入口和手机请求回执。[桥入口](../../integrations/oai-android-mcp/src/bridge.mjs#L141) · [手机断线裁决](../../apps/android/gateway-client/src/main/kotlin/com/openandroidintelligence/gateway/remote/facade/PhoneControlBus.kt#L322)

2026-11-26 审查的 OAI 基线为 `dev@b6cce9c16cd1047fa812d7b5b7ad307660209022`。上游从本地 `../ds-harness-remote` 的 Git 对象读取，生产协议固定在 `ea1c0925f8be825a5f5afac32ad2d0b2c699f7f7`。克隆当时检出 `main@d2101fe8`，发布标签 `v0.6.5` 指向 `eef232d2`。下文的上游行号均指生产协议固定提交。审查范围为源码，现场安装版本、服务部署和本次失败阶段待核实。[生产协议常量](../../apps/android/gateway-client/src/main/kotlin/com/openandroidintelligence/gateway/remote/protocol/RemoteProtocol.kt#L8) · [发布标签对照](../../tools/remote-interop/release-fixtures/source.json#L3)

## 外部 Agent 首次调用即失败

1. **安装阶段。** 若把 `integrations/oai-android-mcp` 作为本地目录交给 `@deepseek-ai/dsh-plugin-manager@0.2.2-rc.1`，包清单只声明 Stdio 命令 `bin`，缺少 `dsh.bundle`。管理器在 `lib/index.js:2340` 返回 `not-a-bundle`。通过 Cordis 显式加载 `index.mjs` 的部署会继续进入桥配置生成阶段。[包清单](../../integrations/oai-android-mcp/package.json) · [Cordis 入口](../../integrations/oai-android-mcp/index.mjs#L9)
2. **鉴权阶段。** `android_*` 在 Stdio 进程本地注册，所以列出工具可以成功。首次调用 `android_bridge_status` 时，Stdio 向电脑回环地址发送 `POST /oai-android-mcp/v1/status`，只附桥自己的 bearer。固定桌面组件 `@deepseek-ai/dsh-client-connection@0.2.2-rc.1` 的 `lib/index.js:559` 从 Cookie 读取 DSH 会话身份，`:737` 的 `requestRejection` 在 Host/Origin 检查通过后仍会因缺少该身份返回 **HTTP 401**。桥原样返回该状态，Stdio 将非 2xx 统一显示为 `BRIDGE_AUTHORIZATION_REJECTED`。现有 Stdio 单测中的 `requestRejection` 直接放行。这项断点只影响经过本机 HTTP 桥的外部工具。[Stdio 请求](../../integrations/oai-android-mcp/src/stdio.mjs#L16) · [桥准入](../../integrations/oai-android-mcp/src/bridge.mjs#L141) · [桌面组件版本](../../tools/remote-interop/harness-fixtures/source.json#L7) · [单测替身](../../integrations/oai-android-mcp/test/stdio.test.mjs#L24)

## 手机发现与工作区打开

| 表现 | 源码行为与现场判据 |
| --- | --- |
| 手机能连接电脑，电脑找不到手机 | **设备扫码配对**导入时会清除该账号旧的手机 Host 凭据，把 Host 置为 `STOPPED`，只启动 Client。固定上游 `docs/device-pairing-v1.md:20` 也规定了新设备的角色。辨认目标时应核对手机 Host 的 `deviceId` 和 `role=host`，同名 Client 只能证明相反方向已经登记。[配对导入](../../apps/android/gateway-client/src/main/kotlin/com/openandroidintelligence/gateway/remote/runtime/RemoteAccountRuntime.kt#L140) |
| 邮箱或 OAuth 登录成功，手机持续离线 | 两个角色独立注册。Client 成功、Host 遇到断网或限流时，账号仍会激活，Host 注册错误被保存。网络恢复入口只唤醒已有 Host 任务，本分支尚未创建该任务。冷启动待机读取到注册错误也会退出。对应手机日志为 `REGISTRATION CONNECTION_FAILED` 或 `REGISTRATION RATE_LIMITED`。[注册与启动](../../apps/android/gateway-client/src/main/kotlin/com/openandroidintelligence/gateway/remote/runtime/RemoteAccountRuntime.kt#L89) · [待机恢复](../../apps/android/gateway-client/src/main/kotlin/com/openandroidintelligence/gateway/remote/runtime/RemoteAccountRuntime.kt#L213) · [网络恢复](../../apps/android/gateway-client/src/main/kotlin/com/openandroidintelligence/gateway/remote/runtime/RemoteAccountRuntime.kt#L526) |
| 电脑能列出 `phone-capabilities`，双击却打不开 | 列表读取 `workspace/follow`，手机会返回已有工作区。固定上游桌面在 `packages/plugin/src/client/workspaces.ts:1527` 处理双击，`:1028` 发出 `workspace.open`，`packages/plugin/src/client-runtime.ts:587` 将其转换为 `workspace/create`。手机路由没有该方法，会返回 `METHOD_NOT_FOUND`。若已取得工作区列表，故障已越过加密握手。原生 `remote_create_session` 使用单独的 `session/create` 路径。[上游列表读取](../../tools/remote-interop/fixtures/packages/plugin/src/client-workspace-queries.ts#L13) · [手机路由](../../apps/android/gateway-client/src/main/kotlin/com/openandroidintelligence/gateway/remote/facade/PhoneVirtualHostRouter.kt#L37) |

即使手机 Host 已注册，空列表也有两种来源。上游 `packages/plugin/src/client-runtime.ts:346` 将单台设备的 `/presence` 查询异常当作 `online=false`，`remote_list_hosts` 随后过滤离线行。外部桥若已通过本机鉴权，还会在逐台探测工作区时吞掉异常，最终可返回 `devices: []`。目录是否包含 Host、它的 presence 查询结果以及工作区探测结果需要分别记录。[原生在线过滤](../../tools/remote-interop/fixtures/packages/plugin/src/remote-tools.ts#L59) · [外部桥的发现逻辑](../../integrations/oai-android-mcp/src/bridge.mjs#L46)

## 指令受理、执行与回执

**受理后断开。** `remote_send_message` 在电脑端转换为 `session/prompt`。上游 `packages/plugin/src/client-runtime.ts:559` 只在当前连接目标与手机相同时复用连接，否则创建临时连接，并在 `:579` 关闭。手机先登记 `request_id`、启动异步执行并返回 `accepted`。断线时仍在排队或等确认的动作会留下 `cancelled / not_started / REMOTE_CONNECTION_CLOSED`。若已进入可能产生系统副作用的阶段且结果尚未确定，则留下 `outcome_unknown / unknown`。后续 `wait`、`read` 可以查询旧请求，旧连接的确认不会转移到新连接。仓库此前的隔离环境审查记录过第一种回执。[上游发送工具](../../integrations/oai-android-mcp/test/fixtures/dsh-remote/remote-session-tools.ts#L217) · [手机排队](../../apps/android/gateway-client/src/main/kotlin/com/openandroidintelligence/gateway/remote/facade/PhoneControlBus.kt#L110) · [断线落账](../../apps/android/gateway-client/src/main/kotlin/com/openandroidintelligence/gateway/remote/facade/PhoneControlBus.kt#L322) · [历史记录](2026-11-22-phone-host-recovery.zh-CN.md#控机验证入口)

**动作已完成，但完整回执读不出。** 手机在回执正文本身超过 12,000 字符时才生成结果文件。较短的正文会同时写入消息内容、增量块和结束块。固定上游按整条序列化记录截到 16,000 字符，因此可能出现正文尚未转文件、记录已经 `truncated: true` 的情况。MCP 桥跳过截断记录，翻页只会读到更早的事件。如果始终找不到同一 `request_id` 的结果，已空闲的会话也可能被返回为 `accepted / resultAvailable: false`。原生 `idle` 表示会话当前空闲，动作结果以原请求的手机回执为准。[手机结果封装](../../apps/android/gateway-client/src/main/kotlin/com/openandroidintelligence/gateway/remote/facade/PhoneControlBus.kt#L501) · [上游历史截断](../../integrations/oai-android-mcp/test/fixtures/dsh-remote/remote-session-tools.ts#L330) · [桥回读](../../integrations/oai-android-mcp/src/bridge.mjs#L115)

## 需要运行时证据的两个时序问题

- **握手超时或重复。** `OAI-Virtual-Host ONLINE` 表示服务器确认了手机的 Host 控制连接。`PEER_AUTHENTICATED` 出现在手机生成 Noise 握手第二步之后、发回电脑之前。固定桌面等待第二步 10 秒，手机收到第一步后可先等待数据通道就绪 20 秒。若已认证的同一连接又收到第一步，固定上游 `packages/plugin/src/server-connection.ts:743` 会忽略重复帧，Android 则关闭该隧道。现场需用同一 `connectionId` 的选路和两步握手时间确认实际分支。[Host 上线条件](../../apps/android/gateway-client/src/main/kotlin/com/openandroidintelligence/gateway/remote/runtime/RemoteHostControl.kt#L66) · [手机握手](../../apps/android/gateway-client/src/main/kotlin/com/openandroidintelligence/gateway/remote/network/RemoteSignalService.kt#L364) · [桌面时限](../../tools/remote-interop/fixtures/packages/plugin/src/client-secure-transport.ts#L125)
- **流已打开却一直等第一帧。** 手机转发事件的共享流不重放旧事件。转发监听与 `stream.open` 的发送任务分别启动，二者之间没有等待监听就绪的步骤。若 `baseline`（工作区列表）或 `snapshot`（会话快照）先于监听登记发出，桌面可能一直等首帧。需要对齐同一 `streamId` 的打开响应和第一条 `harness.remote.frame` 才能归因。[共享流与监听](../../apps/android/gateway-client/src/main/kotlin/com/openandroidintelligence/gateway/remote/facade/PhoneRemoteRpcHostHandler.kt#L23) · [发送任务](../../apps/android/gateway-client/src/main/kotlin/com/openandroidintelligence/gateway/remote/facade/PhoneRemoteRpcHostHandler.kt#L78)

## 同一次失败所需的最小日志

| 最后到达的位置 | 需要对齐的证据 |
| --- | --- |
| 外部 Agent 的首次调用 | **电脑端**记录工具名、DSH 与插件版本、桥加载结果、`POST /oai-android-mcp/v1/status` 的原始 HTTP 状态。请求头只保留 `Authorization` 与 `Cookie` 是否存在。 |
| 设备发现或握手 | **手机端**保留登录方式、App 版本、故障时间及 `OAI-Virtual-Host` 的 `REGISTERED`、`ONLINE`、`PEER_AUTHORIZATION`、`PEER_AUTHENTICATED`、`PEER_DISCONNECTED` 或错误码。**电脑端**记录目标 Host ID、目录项、`/presence` 的 HTTP 状态及 `online`。握手超时时补同一 `connectionId` 的 `connect.accepted`、`transport.selected`、Noise 两步时间。若有服务端记录，补 `ws_hello_authenticated` 的角色及 `ws_peer_disconnected` 的错误码。[固定服务端认证日志](../../tools/remote-server/fixtures/apps/server/src/gateway.ts#L433) |
| 工作区可见或请求已受理 | **电脑端**保留最后成功与首个失败的方法、`connectedTargetDeviceId`、`sessionId`、工具 `operationId`、外层 `requestId` 和信封内 `request_id`。**手机端**以信封内的 ID 查询原回执，核对 `state`、`execution.status`、`error.code`、`resultAvailable` 及本机确认是否出现。若已完成却读不出结果，再补历史记录的 `seq`、`truncated`。状态为 `outcome_unknown` 时只查原回执，避免重复执行动作。[手机回执查询](../../apps/android/gateway-client/src/main/kotlin/com/openandroidintelligence/gateway/remote/facade/PhoneControlBus.kt#L249) |

两端使用一致的代号替换设备和请求标识，保留时间与事件顺序。取证只需要字段、状态和错误码，请省略 Cookie 值、令牌、私钥、Relay 票据、屏幕内容及指令正文。
