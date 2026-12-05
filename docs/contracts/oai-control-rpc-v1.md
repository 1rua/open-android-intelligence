---
status: accepted
date: 2026-11-13
updated: 2026-12-04
implementation_status: in_progress
acceptance_status: pending
issue: 185
upstream_commit: ea1c0925f8be825a5f5afac32ad2d0b2c699f7f7
---

# OAI 手机控制 RPC v1

本契约是[架构重构规格](../specs/2026-11-13-dsh-remote-architecture-refactor.md)的目标接口，
供原生 DSH 工具、电脑本机 Bridge、Stdio MCP 和 Android 实现共用。
`accepted` 表示设计已经确认；仓内已有运行时实现，最终同提交互操作、权限门禁和真机验收仍待完成。
当前实现与验收证据见[验收索引](../reviews/2026-11-14-dsh-remote-acceptance-index.zh-CN.md)。
上游接口事实与证据见[固定基线](../architecture/2026-11-13-dsh-remote-baseline.zh-CN.md)。

## 1. 权威与会话边界

- 手机只运行一个确定性控制路由器，不运行本地 LLM。各入口的手机操作最终进入同一
  `platform-kernel` 身份校验、`policy-engine` 裁决和原生/WASM 执行端口。
- 单一活动 Remote 账号拥有独立 Client 与 Virtual Host 两套设备身份、密钥和凭据；
  后者默认仅被控，不能因主动聊天客户端休眠而丢失待命连接。
- Virtual Host 固定暴露工作区 `phone-capabilities` 和常驻会话 `control-bus`。
  每个独立任务创建新的任务 Session；后续步骤使用该任务的 Session，不能把不同任务的
  消息、审批、节点引用和结果合并到全局 `control-bus`。
- `control-bus` 用于发现控制能力、单步快速调用与建立任务关联。新建独立任务必须走真实
  `session/create`，返回独立 Session ID；不把每次创建请求伪装成同一个 `control-bus`。
  总线中的请求按可信拥有者与 request_id 隔离，不隐式继承前一次请求的审批、快照或任务上下文。
  总线单步屏幕动作仍须显式提供绑定同一可信拥有者与 control-bus 的有效 snapshotId；
  可以复用当前进程尚有效的显式快照引用，禁止用全局“最近快照”自动补齐。快照失效照常拒绝。
  多步操作推荐创建独立任务，任务快照不得转用于总线或另一任务。
- 控制任务的消息、Prompt、轮次、语义树、截图与结果正文只保存在当前进程内存，不写入
  聊天历史或持久执行队列；进程重启后不恢复旧任务、不回放、不自动续做。正常聊天镜像、
  主动推送队列与仍受支持的通用插件任务各自加密持久。
- 持久化的旧任务拥有者关联和失效标记仅用于最小回执查询及防止旧 ID 被冒用，不恢复
  旧任务 Session 的可执行状态。旧 taskSessionId 不接受后续业务 Prompt；新工作建立新任务。
- 任务拥有者来自已认证 Remote 对端的身份与本机授权，不能来自 Prompt 中自报的
  `account`、`principal` 或设备 ID。任务建立时绑定 Remote Server origin、双方设备身份、
  本机授权代际和任务 Session。执行、取消、查询和文件读取都重新核对这一绑定。
- `connectionId` 是临时通道标识；重连后的同一受信任拥有者可重新核验后查询原任务，
  不能把旧连接审批句柄转移给新连接，也不能让其他同账号设备接管任务。
  持久去重以逻辑拥有者和 request_id 为键，不以 connectionId 为键；连接代际只负责活跃
  请求与审批有效性，不能借重连把同一指令当作新请求执行。
- 屏幕变更动作按手机全局互斥执行；其他任务可收到等待状态，但只有持有本次执行权的
  动作可以注入手势。离散数据读取按既有端口规则运行，不因共享 Session 而获得屏幕权限。

## 2. 唯一请求格式与操作映射

业务载荷是 UTF-8 JSON 对象，最小形式如下。字段名称固定，`args` 必须匹配 `op` 的类型。

```json
{
  "request_id": "f4b76bb2-d134-419f-a948-65059486660b",
  "op": "ui.tap",
  "args": {"snapshotId": "snapshot-a", "nodeId": "12"}
}
```

`request_id` 由发起端在首次发送前生成并保存；使用上游 operationId 允许的
`[A-Za-z0-9_-]{16,128}`，使本契约请求与上游发送回执可以保持同一个标识。
创建任务、发送指令和取消任务是不同操作，各自有自己的 operationId；不能把创建回执
的 ID 复用作发送 ID。未知字段、未知操作、冲突的定位参数和不符合类型的值必须在执行前拒绝。
账号、连接及风险等级不能由载荷覆盖，也不接受任意方法名、Shell 或动态代码。

CLI 简写只是同一解析器的另一种输入，语法为
`<op> --request-id <request_id> <JSON args对象>`，例如：

```text
ui.tap --request-id f4b76bb2-d134-419f-a948-65059486660b {"snapshotId":"snapshot-a","nodeId":"12"}
```

解析后必须生成完全相同的规范化信封，再做相同的参数、身份、幂等和权限校验。
不使用 `sh`、`eval`、环境变量展开、命令替换或管道；正文不是受支持语法时返回错误，
不能转交 LLM 猜测意图。JSON 的字符串转义是文本表示，不是 Shell 转义。

| 控制操作 | 必需参数与结果 | MCP 工具 |
| --- | --- | --- |
| `ui.dump_tree` | 读取当前语义快照，返回 `snapshotId`、窗口、显示几何和节点列表；可保留现有原生查找/状态读取参数 | `android_get_ui_tree` |
| `ui.capture_som` | 按需采集并标注当前快照，返回同一 `snapshotId` 的节点映射和受限 WebP artifact | `android_capture_som_screenshot` |
| `ui.tap` | `snapshotId`；`nodeId` 或完整 `x/y` 坐标，二者互斥 | `android_tap` |
| `ui.long_press` | 同点击；可传原生端口接受的 `durationMs` | `android_long_press` |
| `ui.swipe` | `snapshotId`、`x/y/endX/endY`；可传 `durationMs` | `android_swipe` |
| `ui.input_text` | `snapshotId`、可编辑 `nodeId`、`text`；不得向未经核对的当前焦点盲输 | `android_input_text` |
| `ui.global_action` | `snapshotId`、`globalAction`；沿用 `back/home/recents/notifications/quickSettings` | `android_system_nav` |
| `ui.scroll` | `snapshotId`、可滚动 `nodeId`、原生支持的 `direction` | `android_scroll` |
| `ui.drag` | `snapshotId`、`x/y/endX/endY`；可传 `durationMs` | `android_drag` |
| `ui.launch_app` | `snapshotId`、`packageName`，由原生端口校验目标 | `android_launch_app` |
| `plugin.invoke` | `pluginId`、版本化 `capabilityId`、`method`、`params`；按已验证 `.alp` 声明与内核端口执行 | 以下数据工具及通用已授权插件调用 |
| `request.status` | `targetRequestId`、`targetTaskSessionId`；经当前 control-bus 查询该可信拥有者的原最小回执，不恢复旧任务 | `android_request_status` |
| `request.cancel` | `targetRequestId`；仅取消同一任务内该可信拥有者的指定请求，返回原请求的真实状态 | `android_cancel_request` |
| `push.read_delivery` | `deliveryId`、`eventId`、`payloadDigest`；首次本机确认绑定实际收件主体与精确目标，读取不等于消费 | `android_read_delivery` |
| `push.ack_delivery` | 相同三个引用；仅已读取的同一可信主体确认，原子清理该端点正文 | `android_ack_delivery` |

主动推送精确寻址当前账号中已选的 Host、Agent、工作区与会话，工作台当前选择保持原样。设置保存稳定身份，按用户展开动作读目录。每类推送内每个 Agent 绑定一个目标会话。见[目标选择规格](../specs/2026-12-04-device-capability-authorization-ui-and-sms-send.md#推送目标)。

主动推送的普通 `session/prompt` 只携带非秘密事件引用，不携带 bearer、正文或可转授凭证。
引用和摘要是定位/完整性信息，本身不授权；接口拒绝 token、自报账号、收件人及目标身份字段。
首次 `push.read_delivery` 经手机既有 `TYPE_ACCESSIBILITY_OVERLAY` 展示认证通道的实际来访
Client ID/公钥指纹，以及手机已保存的目标 Host/pin、backend、workspaceId 和 sessionId。
用户本机明确授权“此设备读取这个目标的推送”后，原子加密保存完整目标到该主体的绑定。
此确认建立授权关系，不声称证明来访 Client 来自目标 Host 或目标会话；同账号、手机自己的
Client 身份、公开引用及首次来访均不产生授权。已有绑定不能由另一主体抢占或静默替换。

后续同目标按现有独立推送开关、范围、白名单和系统权限自动取件；授权前后和正文/历史/流出队
都复核账号代次、Host/pin、当前认证连接、本机配置授权代次与急停。推送配置、账号或身份变化
以及急停使旧许可失效；正常手动切换当前聊天不撤销已选目标，也不把旧队列改投新会话。
ACK 必须来自已实际读取原事件的同一主体，精确匹配事件与摘要；ACK 与正文清理同一加密提交，
重复 ACK 只返回原元数据。prompt 受理、turn 结束和模型回复均不是消费确认；未知结果不自动重发通知。


本机收件绑定采用两阶段持久提交：候选`pending`不授信，保存候选后复核原认证连接和本机授权代次；
随后与本机撤销/配置/账号变更同锁串行的`active`加密提交，是批准生效点。候选后崩溃、写失败或
复核失败，重启仍拒绝取件并允许重新本机确认，不依赖后续回滚写入恢复安全。成功提交的许可可在
正常重启后保留；提交后的外部断连由每次访问的当前连接检查拒绝，不宣称与网络断连跨系统原子。
短信与通知分别允许32个目标，持久收件绑定按合法并集最多64个读取和写入，不缩小用户配置。

滚动、拖动、启动应用和时长参数来自现有
[屏幕端口](../../apps/android/control-ports/src/main/kotlin/com/openandroidintelligence/control/ScreenContracts.kt)，
用于保留已有能力；本契约不另设动作时长、节点数量、任务数量或文件大小的产品默认值。
平台与上游既有限制仍须校验并显式返回，不能静默截断或由客户端擅自加大。

数据工具只是 `plugin.invoke` 的有类型薄封装：

| MCP 工具 | 插件能力与边界 |
| --- | --- |
| `android_query_sms` | `org.openandroidintelligence.sms.query`。`READ_SMS` 就绪后按请求级筛选读取收件箱，结果包含正文 |
| `android_read_notifications` | `org.openandroidintelligence.notifications.query`。须有系统通知使用权，请求范围与本机读取白名单取交集，结果包含标题和正文 |
| `android_query_call_log` | 现有 `org.openandroidintelligence.call-log.query`；不伪造缺失号码或权限数据 |
| `android_send_sms` | `org.openandroidintelligence.sms.send`，经 `kernel.sms.send` 执行。参数、订阅和结果见下文 |

能力版本取自手机实际暴露且已验证的目录。目录及请求均以真实插件声明和端口为准。短信专用定时、状态与取消工具退役，通用 `request.cancel` 仍可精确取消原手机控制请求。WASM 不持有网络身份、不管理 Noise，也不执行屏幕高频遍历与手势。

### 短信发送

`plugin.invoke` 使用 `pluginId: "org.openandroidintelligence.sms"`、手机目录返回的版本化 `capabilityId` 及 `method: "send"`。MCP 的 `android_send_sms` 复用同一调用、任务归属和回执。`params` 仅接受必选字符串 `recipient`、`text` 和可选非负整数 `subscriptionId`。边界由[发送 Schema](../../plugins/schemas/sms-send.json)和[短信插件声明](../../plugins/sms/manifest.json)定义。

显式提供 `subscriptionId` 时，Android 只使用该活动订阅。无效值、不可用或绑定变化均在派发前拒绝，只有字段缺省才解析系统默认短信卡。系统默认卡必须有效且活动。实际选中的订阅绑定到请求，并在系统调用前复核。同一显式订阅不受系统默认卡切换影响。只读拒绝发送，手动在系统发送前取得本机确认，自动在本机策略允许且 `SEND_SMS`、`READ_PHONE_STATE` 和提供者就绪时执行。手动和自动均须核验实际调用身份、任务会话、授权代次、权限及最终系统发送栅栏。适用的后台和锁屏门禁仍独立生效。见[短信发送规格](../specs/2026-12-04-device-capability-authorization-ui-and-sms-send.md#短信发送)。

Android 在消费持久派发许可后，将本机授权终检与短信系统提交串行于安装策略写入。系统回执在锁外按分段汇总，`sent` 表示所有分段均收到系统发送成功回调。提交后切换本机模式，仍向原请求的有效连接交付已确认的原生分段统计。账本记录执行栅栏后，`not_started` 需要可信发送端口提供未派发证据。进入系统发送后，回执缺失、取消或中断且无法确定副作用时使用 `SMS_SEND_OUTCOME_UNKNOWN`，持久账本记录 `outcome_unknown/unknown`。调用者用原请求与任务引用查询回执，同一请求的重放仅返回已有状态，未知结果禁止自动重发。

## 3. 受理、持久回执与结果

在调用任何有副作用的端口前，手机必须原子记录请求标识、可信拥有者、任务 Session、
操作种类、规范化参数摘要、execution/state 和取消关联。账本只保存上述最小元数据，不能保存
Prompt、输入文本、短信/通知正文、完整树、截图或结果正文。上游工具的内存 operation ledger
不是手机的持久执行账本。请求进入副作用端口前先持久记录执行栅栏；该记录之后崩溃而无法
证明是否已进入端口时保守记为未知，不能通过重放取得确定结果。
同一拥有者与 request_id 重复提交相同任务和参数时只返回已有回执；改任务或参数返回
`REQUEST_ID_CONFLICT`，不能重新执行。

最小受理回执为：

```json
{
  "request_id": "f4b76bb2-d134-419f-a948-65059486660b",
  "taskSessionId": "task-a",
  "state": "awaiting_confirmation",
  "execution": {"status": "not_started"}
}
```

`state` 取 `accepted`、`awaiting_confirmation`、`running`、`completed`、`failed`、
`denied`、`cancelled` 或 `outcome_unknown`。`execution.status` 独立取
`not_started`、`succeeded`、`failed` 或 `unknown`。执行已经成功但界面未收敛的结果例如：

```json
{
  "request_id": "f4b76bb2-d134-419f-a948-65059486660b",
  "taskSessionId": "task-a",
  "state": "completed",
  "execution": {"status": "succeeded"},
  "result": {},
  "ui": {
    "settled": false,
    "reason": "timeout",
    "packageName": "com.example.app",
    "snapshotId": "snapshot-b",
    "nodes": []
  },
  "artifacts": []
}
```

`ui` 仅用于屏幕动作后的观测；读取操作在 `result` 中返回相应快照。无法取得新树时
`snapshotId` 为空且附带观测错误，不能把旧树冒充新快照。无 artifact 时返回空数组。
端口确认动作完成后，首次交付或历史回读失去观察许可时，仍保留 `performed`、空 `snapshotId`、
`observationError` 和空 `artifacts`。撤权后不再交付观察正文及产物。
`completed` 与 Session 的 `idle` 均不证明 Agent 的业务目标已经达成；调用者必须读取
匹配 request_id 的结构化结果。拒绝、失效、取消和失败使用 `error:{code,message}`；
错误文案不泄露输入文本、短信正文、凭据或内部异常。

- 手动审批前不得进入执行。执行前再次核验授权代际、锁屏状态、快照及 task owner；
  审批期间参数或界面失效必须重新拒绝或重新发起本机确认，不能沿用旧批准。
  本机等待确认超时返回 `LOCAL_CONFIRMATION_TIMEOUT` 和 `not_started`。主动点按拒绝
  返回 `LOCAL_USER_REJECTED`，并发布带原请求标识的 `approval/decided`。
- 执行前已确定没有进入端口的请求可回报 `not_started`。若进程崩溃、断线或端口超时后
  不能证明副作用是否发生，回执为 `outcome_unknown/unknown`，不能当作失败自动重发。
- 重启恢复时保留最小回执与未知事实，不恢复结果正文或执行队列。尚未进入执行栅栏的
  待执行/待确认请求结束为未执行；进入栅栏后无法证明副作用结果的请求记为
  `outcome_unknown/unknown`。已经持久确定的原终态保持原事实，不能因正文丢失改成执行失败。
  原生屏幕端口在等待动作后的观测前持久记录系统已确认的动作。此后若发生断线、取消或重启，
  回执保留 `completed/succeeded` 的执行事实，观测正文不可用。
  不通过新的 request_id 或重新创建任务绕过去重。账本不可用时拒绝新的副作用操作。
- 当前进程仍保有结果正文时 `resultAvailable:true`；正文未保留时为 `false`。后者不代表
  没有执行，不能返回伪造空结果、旧树或占位截图；读取正文应明确报告不可用。
- 只读 `request.status` 使用新的查询 request_id，其 `args.targetRequestId` 和
  `args.targetTaskSessionId` 指向原请求与原任务。查询只能从当前 `control-bus` 发起，
  以当前可信拥有者查账本并核对原任务；传入 ID 不授予访问权。原请求属于总线时原任务为
  `control-bus`。查询自己的回执与原回执不混用，原最小回执置于本次查询的 `result` 内：

  ```json
  {
    "request_id": "status-query-0001",
    "taskSessionId": "control-bus",
    "state": "completed",
    "execution": {"status": "succeeded"},
    "result": {
      "request_id": "original-request-0001",
      "taskSessionId": "original-task",
      "state": "completed",
      "execution": {"status": "succeeded"},
      "resultAvailable": false
    }
  }
  ```

  查询不恢复原 Session、审批、快照或正文，也不重新执行原操作。查询关联只存在当前进程，
  不递归产生新的持久任务历史。未找到不能被解释为从未执行；拒绝或查不到不得泄露他人任务。
  `session/follow/page` 与电脑内存中的 `remote_get_operation` 不能替代该手机账本查询。
- 按请求取消使用 `request.cancel`，取消信封有独立 request_id，`args.targetRequestId` 指向
  原请求。路由器在普通动作排队前处理该受限管理操作，并在同一原子状态转换中核对拥有者、
  任务及目标请求，标记取消并阻止其待执行步骤；不能把取消排在正在等待本机确认的动作之后。
  迟到取消只返回原请求终态或未知事实，不能取消同任务中已开始的下一请求，也不能转为 session/cancel。
  取消记录和回执同样持久化并去重；未知目标不猜测为当前请求。管理取消只减少执行权，
  不授予业务能力，不得要求先批准仍在等待确认的原动作才能取消它。
- 取消只阻止尚未开始的执行或请求原生端口停止后续步骤，不撤销已经完成的点击、发送
  或文件导出；无法确认停止时保留未知状态。原生 session/cancel 则明确取消整个任务 Session，
  冻结该任务后续请求，不关闭 control-bus 或影响其他任务。关闭等待或 MCP 进程退出不等于取消任务。
- 每个结果在当前进程中作为该任务会话的真实 Assistant 记录发布，并保留 request_id；
  这些记录不作为持久历史，重启后不恢复。活动执行、待人工处理和终态通过真实 Session
  投影同步，不能只来回切换 running/idle。
  任务等待本机确认时必须可观察为 `needs_user_input`，不能伪装成完成。
  为兼容现有工具的状态识别，实际轮次发出 `turn/start`、`turn/end`，本机待确认发出带唯一
  ID 的 `approval/asked`，本机决定后发出对应 `approval/decided`。这些记录仅展示本机门禁
  事实，不签发可由远端回答的设备授权句柄；远端审批回复不能代替手机点击确认。

## 4. 快照、动作等待与本机门禁

`snapshotId` 是一次观测的修订标识，不是节点的永久身份。每次快照绑定任务拥有者、
任务 Session、屏幕/窗口代际、前台包名、显示尺寸与旋转方向；节点索引、SoM 标号和坐标
只在该绑定内有效。同一快照重复读取使用相同映射，布局或显示代际变化后旧引用失效。
屏幕动作获得全局执行权后还要在实际注入前核对绑定，过期返回 `SNAPSHOT_STALE`，
不得自动在新界面重定位同名文本并点击。

语义树是扁平可交互节点列表，保留 `nodeId`、类型、可见文本/描述、必要状态、
`centerX/centerY` 和可定位几何。仅剪去无语义布局容器，不能丢失可访问名称或可执行目标。
密码、敏感输入和被策略遮蔽内容不能以节点正文或截图明文绕过脱敏。截断与未连接状态显式标记。

默认先读取精简树；节点不足或调用者明确请求时采集 SoM。标注由 Kotlin Canvas 本地绘制，
输出 WebP，并返回标号到 nodeId 的映射。截图、标号、节点和坐标必须来自同一有效屏幕代际；
采集期间变更则报告失效，不能拼接两次观测。坐标使用快照显示平面的像素，限定在其可用区域；
旋转、缩放、截图裁剪信息必须可对应，不能将压缩图坐标直接当作原屏坐标。
标号只能绘制在可证明的真实节点边界上；游戏或图像界面没有有效节点时，不推测控件框。
结果报告语义节点数、实际标记数与无节点/部分覆盖状态，仍可返回已获截图授权的真实图像，
供电脑 Agent 进行视觉判断并使用绑定该 snapshotId 的坐标。手机不新增本地 LLM 或图像识别服务。

点击、长按、滑动、滚动、拖动、输入、导航或启动应用执行后，控制端口从实际动作完成开始
监听 `TYPE_WINDOW_CONTENT_CHANGED` 与 `TYPE_WINDOW_STATE_CHANGED`：连续 400ms 没有相关布局
变化时返回 `settled:true/reason:quiet`；达到 3000ms 硬超时则返回
`settled:false/reason:timeout`，仍附带能获取的最新前台包名与语义树摘要。
持续动画、无障碍事件缺失或截图失败不能改写动作执行结果，超时不能触发动作重试。
无障碍与可选 Shizuku 引擎必须共用该状态机、执行互斥和门禁，不能以更换引擎绕过拒绝。

屏幕读取与截图按本机只读范围裁决。屏幕控制和短信发送仅在手动、自动模式启用，手动的批准权属于手机用户，自动以本机策略和系统权限为前提。通知与通话仅提供只读。聊天中的 Agent Approval 仍属于 Agent 后端的工具审批，手机设备能力的人工确认只能由本机用户完成。
屏幕请求使用同一安装授权快照裁决允许范围与模式，手动确认和待执行请求绑定该版本。系统动作提交与最后一次版本复核串行于本机策略写入。切档先提交且尚未开始系统动作时，回复 `LOCAL_AUTHORIZATION_CHANGED/not_started`。
插件后台调用另需该能力声明、连接后台授权和本机对该插件的独立许可。缺失时在请求派发前返回
`BACKGROUND_PERMISSION_REQUIRED/not_started`。前台查询已经执行成功时，锁屏后的正文交付仍须重新核对权限。

确认、执行状态和 Kill Switch 通过无障碍服务的 `TYPE_ACCESSIBILITY_OVERLAY` 呈现，
不得拉起主 Activity 抢走第三方应用焦点。胶囊及其文本、按钮不进入远端语义树、SoM 或截图；
捕获路径不能可靠排除时拒绝本次捕获。远端坐标、手势轨迹和节点点击均受胶囊区域保护。
语义滚动直达 Android 应用节点。列表与胶囊区域相交时，手机须在系统调用前重新核对当前唯一活动且有焦点的应用窗、节点与包名。
已验证的被动状态栏内容刷新不使已核对前台应用的操作失效。此时须验证完整前台子树、窗口组成、焦点与本机权限。整屏修订已变化且前台证明仍匹配时，返回、桌面、最近任务、通知栏和快捷设置还须在最后一次授权复核后重新读取系统窗口，确认同一应用仍是唯一活动且获焦的窗口，随后在派发前确认租约仍有效。出现外部无障碍浮层、焦点冲突或输入法可见时的返回请求，继续校验整屏修订。观测回执和截图仍跟踪状态栏变化。
浮窗自身的允许、拒绝和 Kill Switch 只接受本机用户操作。
Kill Switch 在手机本地立即使屏幕执行授权失效、停止后续注入并拒绝待执行动作；
正在发生且不可撤销的副作用据实记录，不把紧急停止描述成回滚成功。

语义读取、图像采集与屏幕控制分别裁决权限。节点不足时自动转 SoM 仍必须具备图像采集
许可；只有树权限不能顺带获取截图，控制许可也不能隐含授予新的图像读取范围。

锁屏时 Virtual Host 可保持出站信令。只有另有明确后台授权且系统允许的数据能力可执行；
语义树读取、截图、手势和屏幕输入一律拒绝，不能通过 Shizuku 或唤起 Activity 绕开。
没有能力、系统权限、有效任务授权或可用执行端口时默认拒绝，不能返回伪造空成功。

## 5. Session V3 与文件载体

`remote_*` 是电脑本机工具名称，不是手机收到的网络 RPC。Virtual Host 必须提供与固定
上游工具真实调用路径互操作的最小 Session V3 门面，不增加旧 Gateway RPC：

| 上游载体/端点 | Virtual Host 目标行为 |
| --- | --- |
| `harness.transport.describe` | 仅声明实际实现的 Session V3 与控制工作区能力，不宣告虚构 Harness 运行时或未实现后端 |
| `harness.remote.call/stream.*` | 传递受限 Typert carrier；调用、stream 与关闭按 connectionId 隔离 |
| `workspace/follow` | 输出真实 baseline，包含 `phone-capabilities`、私有根和可见任务 sessionIds |
| `session/list` | 返回 control-bus 与该可信拥有者可见的任务、运行状态及真实元数据 |
| `session/create` | 在该工作区建立独立空任务，持久记录拥有者，返回新 Session ID |
| `session/prompt` | 接收 `mode:queue` 的文本块，解析 JSON/CLI 控制信封；不执行自然语言或调用 LLM |
| `session/follow`、`session/page`、`session/control` | 提供 Session V3 真实基线、游标、记录、执行与待输入投影；按请求读结果 |
| `session/cancel` | 只接收 sessionId，取消整个所属任务并冻结其后续请求；返回受理而非伪造已停止，不能充当按 request_id 取消 |
| `workspaceFiles/stat/readBytes` | 按任务 Session scope 读取本任务 artifact，返回并校验文件版本、大小、块偏移和结束标记 |

现有 `remote_send_message` 实际转为 `session/prompt`，其 operationId 对应信封 request_id；
Typert 外层 requestId、Remote message ID 和 connectionId 保留各自传输语义，不能混为幂等键。
`remote_wait_sessions` 只观察状态；必须再 `remote_read_session` 按 request_id 取回结果。
官方工具的 `remote_get_operation` 回执仅在电脑当前 runtime 内存中存在，手机持久回执才负责
防止跨重启重复执行。工具原生的发送大小、等待期限等限制是上游要求，不在本契约另设一套值。
门面使用真正的 Session V3 header、seq/cursor、`assistant-stream` 与最终
`assistant/message.data.stream`，不以自定义 running 布尔代替这些载体。

截图或导出文件写入手机应用私有的临时虚拟工作区根，并关联任务和请求。文件只属于当前
进程的任务生命周期，不作为控制历史持久回放；重启后旧 artifact 引用失效且不能被恢复为可读。
临时存储残留不授予访问权。正常聊天媒体镜像与用户显式导出遵循其独立保留语义。
结果仅给出 artifactId、
工作区相对 path、mimeType、bytes 与版本；只允许合法任务拥有者通过 scoped 文件面读取。
拒绝父目录跳转、绝对手机路径、跨任务引用和符号链接越界；不开放手机任意文件系统。
`remote_download_file` 调用 `workspaceFiles/stat/readBytes`，不是凭一个 URL 下载。
查询结果和文件存活状态必须真实；文件已不可用时明确返回，不用旧截图占位。
上游 `remote_read_session` 读取的是有界历史摘录，长单条记录会标记 `truncated`。
完整树或其他结构化结果超过其既有可读预算时，将完整 JSON 写为同任务的受限 artifact，
Assistant 记录保留可完整读取的 request_id、执行结论和文件引用；不能截断 JSON 后仍声称
已返回完整树。MCP 与原生入口都能继续按 artifact scope 取得完整结果。

## 6. 本机 Bridge 与手机 MCP

Bridge 是安装在电脑 DSH 进程内的 OAI 适配插件。Stdio MCP 由各 Agent 启动，
只调用 Bridge；不读出 Remote 私钥/token 或 DSH Cookie，不另建账号、穿透、Relay 或手机执行器。
复用 DSH 既有 WebServer 注册 loopback 专用 `/oai-android-mcp/v1` 命名空间，并明确区分两类本地路由的鉴权归属：

- **OAI 专用回环路由（`/oai-android-mcp/v1/*`）**：面向本机 Stdio MCP 客户端，由 OAI 桥自身在 `WebServer`
  上执行严格回环准入校验，**不再复用**要求 DSH Cookie / API Peer 身份的 `Connection.requestRejection`。
  准入规则固定包含：仅限 `http:` 回环地址与有效端口（含默认端口 `80`，拒绝 `:0` 与非法端口）、精确 `Host` 校验、
  拒绝 `Origin` 与 `Sec-Fetch-Site` 浏览器跨站头、精确原始路径匹配（拒绝多余斜杠、查询串与片段以防路径走私），
  以及常数时间校验当前 Bridge 专属的运行期随机 bearer。
- **DSH 通用路由（非 `/oai-android-mcp/v1/*`）**：继续完全由 DSH 既有 `Connection.requestRejection`
  （Cookie / API Peer 本地请求校验）保护；OAI 桥绝不修改、放宽或绕过 DSH 通用路由的本地鉴权。

Bridge 专属 bearer 通过 `0700` 目录、`0600` 权限的用户私有配置交给 Stdio 客户端，不进入 URL、浏览器、Prompt 或日志。
签发桥凭据时即绑定当前登录身份代次、Remote Server origin 与活动账号；退出登录、切换 Server 或卸载插件时旧凭据立即永久失效，
同一设备重新授权也会开始新的登录代次。HTTP `Host` 与浏览器跨站头校验适用于所有本机请求。

固定本机操作为 `status`、`list_endpoints`、`start`、`request_status`、`cancel`、
`read_artifact`，分别用于版本/可用性、已授权目标、受理有类型请求、查询原回执、请求取消、
读取本任务产物。`start` 在发送前返回或持久保存调用者可查询的 request_id 与任务关联；
RPC 等待中断后仍能用同一标识查状态。已受理的建会话回执会保留任务关联，即使随后换线阻止了业务请求。
固定上游连接校验明确拦截的请求以 `denied/not_started` 返回。桥在当前进程和授权代次内保留这份裁决，
同一 ID 再调用或按同一手机及任务回查时返回原裁决。手机已经受理的请求由手机账本裁决，发送结果未知时仅查询。
查询手机回执时，`request_status` 通过当前 control-bus 的 `session/prompt` 发送 `request.status`，原 task ID 核对原回执归属。
`android_request_result` 遇到已退出目录的任务时，也经同一手机的控制总线回查。回查未完成时，查询自身的状态记录在 `query` 中，原请求状态留空。
长回执在内存中按任务范围读取并核验。显式 `read_artifact` 只下载相同任务的产物。
接口只接受本契约的手机操作，不提供任意 namespace/method 代理，也不定义
`remote_agent_delegate` 或其他后台 Agent 委派操作。非手机操作按未知/不支持操作拒绝，
这项通用边界不构成后台委派功能或验收要求。
所有 MCP Android 工具映射到上述操作；另暴露 `android_request_status` 和
`android_cancel_request`，保证审批等待、长任务和未知结果可以继续查询与停止。
Android 的 Bridge `cancel` 根据原回执确定任务与 `targetRequestId`，通过同一任务的
session/prompt 发送 `request.cancel` 信封；原生 remote_interrupt_session 仍采用整任务语义。
两者不能混用，也不能通过“先查请求再 session/cancel”的客户端竞态模拟精确取消。
MCP 只暴露 `android_*`，发现与选择的目标仅为 OAI Virtual Host 的 `phone-capabilities`；
Bridge 不保存或派发后台跨 workspace 的 Agent 任务。手机账本仍是手机请求执行、防重和取消的权威。
MCP 子进程不持有执行权威状态，进程重启后经 Bridge 查询最小回执；未知写入不得自动重发。

跨 workspace 后台调度属于上游，不作为本客户端 P0/P4 或发布的前置条件；本项目的需求、
实现和发布门禁中不包含 `remote_agent_delegate`。正常聊天中用户可随时手动切换 Host、
DSH/Codex/ACP workspace 与对话。
客户端对每个选择建立独立连接或连接代际，切换时取消并排空旧 stream/pending-open，
拒绝旧结果更新新目标；已发送而结果未明的写入保持未知，不能重放、改投或自动抢回选择。
这类手动切换的本地保护必须由客户端实际实现与回归证明，不由历史后台委派探针替代。

各 Agent 通过电脑端原生配置挂载 Stdio MCP。上游 Remote ACP 的 `session/new/load`
固定使用 `mcpServers:[]`，不能声称可从手机会话参数注入 MCP。
不同后端的 Prompt、图片、模型、effort、审批和中断以真实 capability 与确认结果为准。
模型/effort 目录可能属于 Session，不能用 Endpoint 缓存替代当前会话确认状态。

MCP 首次 `android_get_ui_tree` 或截图调用可以真实创建任务，并返回 `taskSessionId` 与
`snapshotId`；后续读取、截图和动作显式携带原 `taskSessionId`，动作同时携带对应
`snapshotId`。动作缺少任务时不得暗中新建任务。并发任务分别 create，不以 MCP 进程中
全局“最近任务”选路。截图生成新快照时返回其新 ID 和对应节点映射。旧任务在重启后只可
查询最小回执，不可继续动作。`control-bus` 单步调用不隐式选择前一次快照；调用者可显式
引用仍有效且绑定同一可信拥有者/control-bus 的 snapshotId，所有快照与执行门禁保持不变。

## 7. 必须通过的验收

以下均为待验收条件，不是本次文档提交已运行的测试：

- 两种电脑入口对同一任务发出相同信封，命中同一 kernel 执行器和持久回执；JSON/CLI
  对未知字段、Shell 片段和冲突参数同样拒绝，长按与现有滚动/拖动/启动应用不丢失。
- 使用未修改上游原生工具完成工作区发现、真实任务创建、发送、等待、按 request_id
  读取结果及 `stat/readBytes` 下载；并发 stream、关闭、任务 owner 与文件 scope 不串线。
- 同任务 A 已完成、B 正在执行时迟到取消 A，只返回 A 的原终态；等待本机确认的 A 可按 ID 取消，
  取消不能被动作队列阻塞。原生整任务取消冻结后续请求，MCP 精确取消不误停 B。
- 内存历史不落盘，重启不回放/续做；旧 task 仅能从新总线查询最小回执，正文未保留不伪造结果。
- MCP 树→截图→动作复用显式 task/snapshot，并发任务不串线；动作缺失任务或使用重启前快照拒绝。
- 相同 request_id 重复、参数冲突、任务冲突、发送回执丢失、执行前/后崩溃、进程恢复、
  账本失败、取消竞态均不重复副作用；unknown 查询不被当作“尚未执行”。
- 屏幕和短信的只读、手动、自动分别走真实授权路径。核对系统权限撤销、锁屏、授权代次变化和本机确认胶囊的远端操作隔离。
- 短信显式有效 SIM、指定卡失效（默认卡可用）、缺省使用有效默认卡、默认卡缺失或派发前切换，均检查实际系统调用次数和原任务回执。
- 主动推送只抵达已选的可信会话。首次取件、同主体精确 ACK、重复 ACK、离线保留和未知投递结果按原目标核验。
- 控制胶囊不抢焦点、不进入树/截图；无法排除的捕获显式失败。Kill Switch 可阻止后续
  注入，原生与 Shizuku 共用门禁；原生运行、前后台和锁屏真机分别验收。
- 快照跨任务、布局变化、旋转、缩放和 SoM 编号重用均拒绝旧引用；400ms 静默、3000ms
  超时、持续动画及读树失败保留动作真实结果，超时不触发重试。
- Bridge 错误 bearer、非本地/跨源请求、登出、Server 切换与旧进程凭据失效均拒绝；
  外部 Agent 的 MCP 实际加载经过各后端验证，不以空 mcpServers 创建成功代替挂载验收。
- MCP 工具白名单仅含 android_*，拒绝非手机 Host、手机能力范围外的 workspace 和任意 Agent 调用；
  正常聊天的 Host/workspace/对话手动切换核对独立连接、代际、旧流取消排空及迟到结果拒绝。
