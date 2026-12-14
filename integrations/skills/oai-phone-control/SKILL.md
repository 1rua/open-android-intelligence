---
name: oai-phone-control
description: 指导智能体通过 DSH 原生工具或外部 Stdio MCP 发现并控制 Android 手机，读取能力和任务回执，查询短信、通知与通话，执行授权操作，发送短信，以及理解主动推送直发。
---

# OAI Phone Control (DSH Remote 架构)

本 Skill 指导智能体在 **新版 `ds-harness-remote` 架构**下读取与操控 Android 手机。旧版独立 `oai-core`、`oai` CLI（`oai login` / `oai devices` / `oai invoke` / `oai mcp`）、Gateway Protocol v2 及 `hermes open-android-intelligence` 均已退役，禁止再调用。

详细参数、能力版本和错误码见[协议与工具参考](references/protocol-and-tools.md)。发送前以目标手机返回的能力目录和本机裁决为准。

---

## 1. 架构与两个固定入口

手机端以 **OAI Virtual Host**（`oai.android`）接入 DSH Remote 端到端加密通道（`Noise_IK_25519_ChaChaPoly_SHA256`），对外固定暴露：

- `backend`: `"harness"`
- `workspaceId`: `"phone-capabilities"`
- 常驻总线会话：`sessionId: "control-bus"`（用于能力查询、旧请求回执查询 `request.status` 及单步独立调用）
- 独立任务会话：通过 `session/create` 创建的 `taskSessionId`（用于多步读树/截图/动作/文件下载隔离）

手机端**不运行本地 LLM**，仅执行确定性 JSON 信封或等价 CLI 简写；权限与确认由手机 `platform-kernel`、`policy-engine` 和无障碍浮窗（`TYPE_ACCESSIBILITY_OVERLAY`）独立裁决。

按当前 Agent 所在运行环境选择唯一入口：

1. **入口 A：原生 DSH Agent（内置 `ds-harness-remote` 工具）**
   无需安装手机 MCP 插件，直接调用 `remote_list_hosts`、`remote_list_workspaces`、`remote_create_session`、`remote_send_message`、`remote_wait_sessions`、`remote_read_session`、`remote_download_file`、`remote_interrupt_session`、`remote_get_operation`。
2. **入口 B：外部 Agent（Claude Code / Codex / OpenCode / Hermes ACP 等）**
   通过电脑上 DSH 进程内桥 + `oai-android-mcp` Stdio MCP Server 调用 `android_*` 工具（如 `android_list_devices`、`android_get_ui_tree`、`android_tap` 等）。
   - 外部 Agent **不得**读取或复制 Remote 账号 token/私钥。
   - ACP 上游 `session/new` 只接受空的 `mcpServers`，`session/load` 不接受此字段，外部 Agent 必须在电脑原生 MCP 配置中挂载生成的 `mcpServers["oai-android"]`。

---

## 2. 入口 A：原生 DSH `remote_*` 操作流程

- **首次读取和刷新**都要完全省略 `remote_read_session` 的 `cursor`。只有回翻旧页才传同一会话上一页实际返回的非空 `nextCursor`。误填 `beforeSeq`、`throughSeq` 均为零会得到空页，请去掉整个 `cursor` 重读原会话，切勿重发操作。
- **创建独立任务**时完全省略 `remote_create_session` 的 `preset`，空字符串和 `null` 都无效。手机工作区无需调用 `remote_list_presets`。
- **核对手机回执**。`accepted`、`remote_get_operation` 和会话 `idle` 都不能证明执行成功。按原会话和信封中的 `request_id` 找到回执，检查 `state`、`execution.status` 及实际结果。有 `resultArtifact` 时先下载并读取文件。

### 2.1 发现手机与确认能力

1. 调用 `remote_list_hosts({})`，从在线设备中选择目标手机的 `hostId`（多台手机存在歧义时先向用户确认，禁止猜测）。
2. 调用 `remote_list_workspaces({ "hostId": "<HOST_ID>" })`，确认存在 `backend: "harness"` 且 `workspaceId: "phone-capabilities"` 的工作区。发现失败时只重试只读的设备或工作区查询，勿重发已受理请求。
3. 查询手机已启用的能力目录与原生屏幕可用性（发往 `sessionId: "control-bus"`）：
   - `operationId` 与信封内的 `request_id` 使用同一个合法 ID（正则 `^[A-Za-z0-9_-]{16,128}$`）。
   - 调用 `remote_send_message`：
     ```json remote_send_message phone.capabilities
     {
       "hostId": "<HOST_ID>",
       "backend": "harness",
       "workspaceId": "phone-capabilities",
       "sessionId": "control-bus",
       "operationId": "<REQUEST_ID>",
       "message": "{\"request_id\":\"<REQUEST_ID>\",\"op\":\"phone.capabilities\",\"args\":{}}"
     }
     ```
4. 按第 2.2 节第 3 步用 `remote_read_session` 读取 `control-bus`，匹配能力查询的 `request_id` 后核对 `result.inventoryComplete`、`result.inventory` 和 `result.nativeScreen.available`。

### 2.2 单次读屏或创建独立任务

未启用 OAI 手机桥时，原生工具可按 `hostId` 自动连接，单次读屏无需先手动连接。启用手机桥后，连接守卫会在创建任务和提交操作前核对当前连接，此时请用户在 DSH Remote 面板选中并连接目标手机。工作区发现、`control-bus` 上的能力预检和原请求状态查询可使用临时连接。

独立任务从创建、提交、审批到读取结果应保持同一条连接。遇到 `PHONE_TARGET_NOT_CONNECTED` 或 `PHONE_TARGET_CONNECTION_CHANGED` 时检查 `dispatched:false`。已派发后断线，用原请求标识回查结果。

1. 只读一次屏幕可直接用 `control-bus`，跳到第 2 步。多步操作先调用 `remote_create_session` 创建独立任务，`operationId` 必须与后续消息不同。

   ```json remote_create_session
   {
     "hostId": "<HOST_ID>",
     "backend": "harness",
     "workspaceId": "phone-capabilities",
     "operationId": "<CREATE_OP_ID>"
   }
   ```
   记录返回的 `sessionId` 作为 `taskSessionId`。
2. 通过 `remote_send_message` 发送以下单次读屏请求。换用新的 `<REQUEST_ID>`，保持两处一致。独立任务把 `control-bus` 换成第 1 步的 `sessionId`。信封只允许 `request_id`、`op`、`args`。

   ```json remote_send_message ui.dump_tree
   {
     "hostId": "<HOST_ID>",
     "backend": "harness",
     "workspaceId": "phone-capabilities",
     "sessionId": "control-bus",
     "operationId": "<REQUEST_ID>",
     "message": "{\"request_id\":\"<REQUEST_ID>\",\"op\":\"ui.dump_tree\",\"args\":{}}"
   }
   ```

   `message` 也可用等价 CLI 简写，手机解析器不经过 shell，禁止管道或变量展开。
   ```text
   ui.dump_tree --request-id <REQUEST_ID> {}
   ```
3. 等待并读取结构化结果。下文 `<TASK_SESSION_ID>` 始终填发送时的 `sessionId`，单次读屏填 `control-bus`。
   - 调用 `remote_wait_sessions` 等待会话状态变化。

     ```json remote_wait_sessions
     {
       "targets": [{ "hostId": "<HOST_ID>", "backend": "harness", "workspaceId": "phone-capabilities", "sessionId": "<TASK_SESSION_ID>" }],
       "timeoutMs": 30000
     }
     ```

   - 若状态为 `needs_user_input`，请用户本人在手机上处理确认。处理后用 `remote_read_session` 刷新原会话，继续按原 `request_id` 读取，无需重新提交。
   - 调用 `remote_read_session` 读取原会话。

     ```json remote_read_session
     {
       "hostId": "<HOST_ID>",
       "backend": "harness",
       "workspaceId": "phone-capabilities",
       "sessionId": "<TASK_SESSION_ID>",
       "maxMessages": 20
     }
     ```

   - 从 `records` 中选择完整的 `assistant/message`。先解析记录的 `json`，再解析 `event.data.message.content` 中文本块的 `text`。回执的 `taskSessionId` 和 `request_id` 必须分别等于原会话和原信封标识，勿用传输层 `requestId`。确认 `completed` 和 `succeeded` 后仍须核对结果是否满足目标。
4. 若回执带 `resultArtifact`，用它的 `path` 作为下方 `<ARTIFACT_PATH>`，在原会话调用 `remote_download_file`。是否需要下载以实际引用为准。截图等 `artifacts[]` 也按各自路径下载（上限 50 MiB）。

   ```json remote_download_file
   {
     "hostId": "<HOST_ID>",
     "backend": "harness",
     "workspaceId": "phone-capabilities",
     "sessionId": "<TASK_SESSION_ID>",
     "path": "<ARTIFACT_PATH>"
   }
   ```

   读取 `resultArtifact` 下载后返回的 `localPath` 文件，核对字节数与 `resultArtifact.bytes`、文件 SHA-256 与 `resultArtifact.version`（`sha256:<十六进制摘要>`）。解析完整 JSON 后再次核对原请求、会话与执行状态，再读 `result`。

   记录的 `truncated: true` 表示工具截断了 JSON，不能据此判断结果。读树结果的 `result.truncated: true` 表示手机返回的节点不完整，下载完整文件也不会补齐节点。

### 2.3 查询持久回执与精确取消

- **查询旧请求回执**时请向 `control-bus` 发送 `op: "request.status"`（使用新 `request_id`），`args` 为 `{"targetRequestId":"<ORIG_REQ_ID>","targetTaskSessionId":"<ORIG_TASK_OR_control-bus>"}`。按查询标识读取总线回执，再从 `result` 内核对原请求和原任务的执行结果。DSH 重启会丢失 `remote_get_operation` 内存回执。
- **精确取消单个请求**：向原 `taskSessionId` 发送 `op: "request.cancel"`（使用新 `request_id`），`args` 为 `{"targetRequestId":"<ORIG_REQ_ID>"}`；不要用 `remote_interrupt_session` 替代精确取消，后者调用 `session/cancel` 会冻结整个任务会话且不能用于 `control-bus`。

---

## 3. 入口 B：外部 Agent（`oai-android-mcp`）操作流程

### 3.1 检查前置桥状态与挂载

- 确保电脑 DSH 正在运行，且已安装仓库 `integrations/oai-android-mcp` Cordis 插件（配置 `privateConfigPath`，目录权限 `0700`、配置文件 `0600`），并将生成的 `mcpServers.oai-android` 加入外部 Agent 原生 MCP 配置。
- 先调用 `android_bridge_status({})` 检查本地桥可用性；注销 DSH、切换服务地址或卸载插件后须重新生成配置。
- `PHONE_TARGET_NOT_CONNECTED` 或 `PHONE_TARGET_CONNECTION_MISMATCH` 表示本次调用在发送前被拒绝。请用户在 DSH Remote 面板连接目标手机。

### 3.2 发现手机、读取能力与操作屏幕

1. 调用 `android_list_devices({})` 获取已授权且公开 `phone-capabilities` 的在线手机列表（取 `hostId`、`backend: "harness"`、`workspaceId: "phone-capabilities"`）。
2. 调用 `android_list_capabilities({ hostId, backend: "harness", workspaceId: "phone-capabilities" })` 核对已验证插件能力及 `nativeScreen.available`。
3. 屏幕交互遵循 **“读树 → 按需 SoM → 动作 → 核对新快照”**：
   - 首次调用 `android_get_ui_tree`（或 `android_capture_som_screenshot`）可省略 `taskSessionId`，桥会自动创建任务并在结果中返回 `taskSessionId` 与 `snapshotId`。
   - **后续所有屏幕动作**（`android_tap`、`android_long_press`、`android_swipe`、`android_drag`、`android_input_text`、`android_scroll`、`android_system_nav`、`android_launch_app`）**必须显式传入原 `taskSessionId` 和最新 `snapshotId`**；缺任务禁止暗中新建。
   - 只有语义节点不足或需要视觉定位时再调用 `android_capture_som_screenshot`，随后用 `android_read_artifact` 下载生成的 WebP 产物。
4. 数据与能力调用：
   - 快捷工具：`android_query_sms`、`android_read_notifications`、`android_query_call_log`、`android_send_sms`（均须传 `taskSessionId`，单步可用 `"control-bus"` 或复用当前任务 ID，参数置于 `params`）。
   - 其他通用能力使用 `android_invoke_capability`，能力及版本取自该手机的已验证目录。短信工具使用查询和发送能力。
   - **严禁**把屏幕插件 `org.openandroidintelligence.screen-*` 传给 `plugin.invoke` / `android_invoke_capability`（内核会拒绝并报错 `SCREEN_NATIVE_OPERATION_REQUIRED`）。

### 3.3 发送短信、等待确认与恢复回执

- 两个入口共用同一发送能力。按用户要求填写 `recipient`、`text`，需要指定已知订阅时填写 `subscriptionId`，缺省才由 Android 选系统默认短信卡。显式指定的卡不可用时停止该请求。见[发送参数与确认规则](references/protocol-and-tools.md#32-短信发送)。
- 只读模式拒绝发送。手动模式由手机用户确认。自动模式由手机策略、`SEND_SMS`、`READ_PHONE_STATE` 和发送端口裁决。发送结果未知时使用原请求和任务标识查询。
- **等待手机人工确认**：返回 `state: "awaiting_confirmation"`（或会话投影为 `needs_user_input`）时，提示用户在手机悬浮确认浮窗点击确认；随后用 `android_request_result` 继续读取当前进程结果，或用 `android_request_status` 查询持久回执，或用 `android_cancel_request` 精确取消原请求。

### 3.4 主动推送消息

手机按用户的推送开关、筛选范围和目标会话直接发送完整中文通知或短信。单条消息包含来源或发件人、可选通知标题、当地时间和数字时区偏移及完整正文。超出目标限制会明确记录失败，结果未知不会自动重发。收到消息后按用户指示处理内容，手机控制仍遵守本机授权与确认规则。

---

## 4. 安全与幂等铁律

1. **幂等键与未知结果禁止重放**：`request_id` / `operationId` 须符合 `^[A-Za-z0-9_-]{16,128}$`。一旦进入 `outcome_unknown`、`accepted` 或等待超时，**严禁生成新 `request_id` 重试写操作**；必须用原 ID 查 `request.status` / `android_request_status` / `android_request_result` / `remote_read_session`。同 ID 换参数会触发 `REQUEST_ID_CONFLICT`。
2. **重启不续做控制任务**：控制任务正文、树、截图和 artifact 仅存手机内存；手机重启或急停后旧 `taskSessionId` 失效，`request.status` 只返回最小元数据（`resultAvailable: false`），不得伪造结果或继续对旧任务发动作。
3. **400ms / 3000ms 动作收敛分离**：手机在屏幕动作后等待 400ms 布局静默或 3000ms 硬超时，分别回报 `execution.status` 与 `ui.settled`（`quiet` / `timeout`）。**超时（`settled: false`）不代表点击未执行，严禁因此重复点击。**
4. **快照绑定与参数互斥**：`snapshotId` 绑定任务、窗口、前台包名与旋转尺寸；`SNAPSHOT_STALE` 时重新读树，禁止凭记忆点旧坐标。`ui.tap` / `ui.long_press` 中 `nodeId` 与 `x/y` **二选一互斥**；`ui.input_text` 必须指定可编辑 `nodeId`，禁止向未核对焦点盲输。
5. **非终态绝不报成功**：`accepted`、`running`、`awaiting_confirmation`、`needs_user_input`、`idle` 均不等于业务成功。远端智能体无法审批手机本地确认弹窗，也无法点击悬浮窗或急停胶囊。
6. **锁屏与最小暴露**：手机锁屏时所有 `ui.*` 读树、截图和手势一律拒绝；通知、短信和屏幕内容属敏感隐私，严格按任务范围最小读取。
