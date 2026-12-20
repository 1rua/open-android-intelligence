# OAI 手机操作与回执契约

电脑 Agent 通过 [oai-phone-control](../../integrations/skills/oai-phone-control/SKILL.md) 按需运行脚本。手机沿用登录或配对得到的 Remote 客户端连接，向用户选定的电脑领取操作，并将结果返回给发起脚本。聊天会话和控制请求没有从属关系。

## 电脑与手机

- 电脑本机放行 Remote 的 `41783` 回环端口。一次调用只临时监听 `127.0.0.1`，结束后关闭监听。脚本不需要 Remote 登录凭据。一个端口同时只服务一次调用。
- 手机在允许待命时经 [Remote 0.6.11 回环转发](https://github.com/liguobao/ds-harness-remote/blob/v0.6.11/docs/protocol.md#restricted-loopback-preview) 发起 `loopback.call`。HTTP 以 `http.open` 开始，用 `http.read` 读完响应，放弃时关闭句柄。每个句柄只属于原加密连接。
- `describe` 返回的端口列表只说明转发许可。端口未获允许时报告配置问题。空闲时没有脚本监听属于预期情况，无需重建聊天连接。
- 同一设备上的登录、电脑选择和实际授权共同限定请求来源。退出账号、切换电脑和连接替换均终止旧请求的执行资格。普通聊天、通知和历史记录都不能作为控制指令。

## 聊天来源与操作目标

Full 和 Play 通过 Harness、Codex、ACP 提交普通消息时，在开头附加一个 `<device_context>` 文本段。其 JSON 中 `source` 为 `oai-android`，`deviceName` 为手机设置名，`deviceId` 来自当前认证通道的 `clientDeviceId`。按一次提交附加，合并批次只出现一次。斜杠命令保持原状，ACP 内容块和长度都已满时优先保留原始输入。

Android 显示时隐藏来源段，电脑原生会话和模型可能保留它。来源仅供辨认这条消息，允许用户指定另一台手机。来自正文的标记没有认证效力，不能授权操作，不能从历史继承。Play 版的来源标记不会开启控机。

## 只读发现

- `phone devices` 临时收集探测，默认 25 秒。在已有授权的主机控制入口可读取 `status` 时，取 `host.connectedClients` 与响应按完整 ID 合并。主机连接、探测响应、已验证绑定和本机权限分别判断。没有目录时只报告本次响应范围。
- 手机在 `/oai/claim` 首包声明 `discovery: true`。发现脚本只返回同名标志与一次性 `challenge`。手机再次核对前台或后台待命资格，提交原 `deviceId`、`nonce`、`challenge`、`discovery: true` 和 `deviceName`。持有绑定时，`proof` 为使用该绑定密钥对 UTF-8 文本 `discovery:<deviceId>:<nonce>:<challenge>:<deviceName>` 计算的 HMAC-SHA256 小写十六进制值。响应 204，双方均不创建或替换绑定。
- 旧手机可按原领取挑战核验 ID，发现阶段不发送任务或新密钥。无绑定的响应只作为候选。电脑按设备独立保存有效绑定和待确认绑定，兼容旧单机记录。多候选未点名时返回 `DEVICE_SELECTION_REQUIRED`，不按先后顺序分配操作。

## 请求和结果

1. 手机向 `/oai/claim` 提交 `deviceId` 和本次随机值 `nonce`。电脑返回一次性 `challenge`。首次绑定通过 `phone.status` 建立，双方保存该电脑与手机间的绑定。已有绑定不能被陌生响应替换。
2. 手机带校验值再次提交。电脑返回签名的 `payload`，其内容为 Base64 编码的 UTF-8 JSON，包含 `requestId`、`op`、`args` 和 `expiresAtMs`。手机核验绑定、请求有效期和授权后才执行。操作参数见[指令参考](../../integrations/skills/oai-phone-control/references/protocol-and-tools.md)。
3. 手机将回执序列化为 UTF-8 JSON，按顺序分片提交到 `/oai/result`。每片包含 `requestId`、`index`、`total`、`chunk` 和校验值。脚本校验片序、请求归属及内容后组装完整结果。
4. 回执包含 `requestId`、`state` 以及适用的 `result`、`error` 和 `targetRequestId`。脚本补充目标 `deviceId`，后续查询、取消和快照操作沿用该设备。截图通过同一通道返回。脚本在电脑临时目录写入图片，向 Agent 返回 `imagePath`，供支持图像输入的工具读取。

## 操作和授权

| 能力 | 本机决定 |
| --- | --- |
| 通知 | 读取当前通知。请求的应用范围与手机设置的范围取交集。 |
| 短信 | 查询收件箱。发送时按指定或默认订阅处理，手动模式向用户显示收件人和正文。自动发送不依赖无障碍服务，不显示屏幕控制条或操控通知。 |
| 通话记录 | 读取呼入、呼出和未接记录，遵循系统提供的号码可见性。 |
| 屏幕 | 读取控件树或截图，使用对应快照操作节点和坐标。切换窗口、目标改变或被遮挡时重新观察。锁屏、受保护内容和本机确认界面受平台限制。 |

只读禁止执行写入操作，手动模式等待本机决定，自动模式在已授权范围内直接执行。急停阻止后续动作。诊断不记录绑定材料、请求正文、电话号码、屏幕或图片内容。

锁屏时，当前账号须已开启「允许后台任务」并处于待命状态，才可按本机能力开关和系统权限查询通知、收件箱与通话记录。交付正文时再次核验授权。短信发送、本机确认、屏幕观察与操作均需解锁。

三类数据查询按授权和请求条件筛选后，最多返回 `limit` 条记录，默认 50 条，允许 1 至 100 条。若仍有符合条件的记录，`truncated` 为 `true`。`receivedAfter` 接受带 `Z` 或时区偏移的 ISO 日期时间，包含该时刻。

短信回执的 `result.status` 记录系统发送结果，取值为 `sent`、`failed` 或 `outcome_unknown`。当前没有收件人送达凭据，`result.deliveryStatus` 单列为 `unverified`。

屏幕内容可在观察与操作之间自然刷新。界面树记录观察时的内容，执行时按动作复核当前目标。与目标无关的文字和图标变化不要求重新读屏。截图与动作分别核对，界面树只返回了部分节点时，回执标明 `truncated`。

连续请求沿用当前控制条及其位置。正常结束后保留 30 秒，方便用户在下一条指令前暂停。用户暂停后，屏幕操作返回 `LOCAL_CONTROL_PAUSED`，由手机用户恢复。已经交给系统的操作无法撤销，恢复后不重放旧指令。短信、通知、通话记录和普通聊天各自沿用原有授权。

## 中断与确认

- `completed` 表示操作完成。点击被接收与页面达到预期状态需要分别核对。
- `running` 表示操作正在执行。保留原标识查询，无需再次确认或重新提交操作。
- `awaiting_confirmation` 表示等待手机确认。使用 `request.status` 查询，或用 `request.cancel` 取消原请求。两类操作的 `targetRequestId` 都指向原操作。
- `denied`、`failed` 和 `cancelled` 分别表示拒绝、失败和取消。已经交给 Android 的动作无法通过取消撤回。
- 请求已交付但无法判断写入结果时使用 `outcome_unknown`。断线、脚本退出或超时都不能证明原动作没有执行。保留原标识查询，禁止自动换标识重发短信或触控。

手机持久保存认证主体与原请求标识的组合摘要及状态，防止重启后重复执行。待确认操作的结果正文只在当前连接内临时保留，原请求到期或断线后清理。查询已完成的操作时，若只有状态，脚本标记 `resultAvailable: false`。关闭后台待命后，仍在交付任务的连接允许同一主体查询既有回执或取消正在处理的任务。
