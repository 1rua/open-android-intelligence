# OAI 手机操作与回执契约

电脑 Agent 通过 [oai-phone-control](../../integrations/skills/oai-phone-control/SKILL.md) 按需运行脚本。手机沿用登录或配对得到的 Remote 客户端连接，向用户选定的电脑领取操作，并将结果返回给发起脚本。聊天会话和控制请求没有从属关系。

## 电脑与手机

- 电脑本机放行 Remote 的 `41783` 回环端口。一次调用只临时监听 `127.0.0.1`，结束后关闭监听。脚本不需要 Remote 登录凭据。一个端口同时只服务一次调用。
- 手机在允许待命时经 [Remote 0.6.11 回环转发](https://github.com/liguobao/ds-harness-remote/blob/v0.6.11/docs/protocol.md#restricted-loopback-preview) 发起 `loopback.call`。HTTP 以 `http.open` 开始，用 `http.read` 读完响应，放弃时关闭句柄。每个句柄只属于原加密连接。
- `describe` 返回的端口列表只说明转发许可。端口未获允许时报告配置问题。空闲时没有脚本监听属于预期情况，无需重建聊天连接。
- 同一设备上的登录、电脑选择和实际授权共同限定请求来源。退出账号、切换电脑和连接替换均终止旧请求的执行资格。普通聊天、通知和历史记录都不能作为控制指令。

## 请求和结果

1. 手机向 `/oai/claim` 提交 `deviceId` 和本次随机值 `nonce`。电脑返回一次性 `challenge`。首次绑定通过 `phone.status` 建立，双方保存该电脑与手机间的绑定。已有绑定不能被陌生响应替换。
2. 手机带校验值再次提交。电脑返回签名的 `payload`，其内容为 Base64 编码的 UTF-8 JSON，包含 `requestId`、`op`、`args` 和 `expiresAtMs`。手机核验绑定、请求有效期和授权后才执行。操作参数见[指令参考](../../integrations/skills/oai-phone-control/references/protocol-and-tools.md)。
3. 手机将回执序列化为 UTF-8 JSON，按顺序分片提交到 `/oai/result`。每片包含 `requestId`、`index`、`total`、`chunk` 和校验值。脚本校验片序、请求归属及内容后组装完整结果。
4. 回执包含 `requestId`、`state` 以及适用的 `result`、`error` 和 `targetRequestId`。截图通过同一通道返回。脚本在电脑临时目录写入图片，向 Agent 返回 `imagePath`，供支持图像输入的工具读取。

## 操作和授权

| 能力 | 本机决定 |
| --- | --- |
| 通知 | 读取当前通知。请求的应用范围与手机设置的范围取交集。 |
| 短信 | 查询收件箱。发送时按指定或默认订阅处理，手动模式向用户显示收件人和正文。系统发送结果与收件人收到短信分开判断。 |
| 通话记录 | 读取呼入、呼出和未接记录，遵循系统提供的号码可见性。 |
| 屏幕 | 读取控件树或截图，使用对应快照操作节点和坐标。画面变化后重新观察，锁屏、受保护内容和本机确认界面受平台限制。 |

只读禁止执行写入操作，手动模式等待本机决定，自动模式在已授权范围内直接执行。急停阻止后续动作。诊断不记录绑定材料、请求正文、电话号码、屏幕或图片内容。

屏幕观察和操控共用一段可见的控制时间。连续请求沿用当前控制条及其位置。正常结束后保留 30 秒，方便用户在下一条指令前暂停。用户暂停后，屏幕操作返回 `LOCAL_CONTROL_PAUSED`，由手机用户恢复。已经交给系统的操作无法撤销，恢复后不重放旧指令。短信、通知、通话记录和普通聊天各自沿用原有授权。

## 中断与确认

- `completed` 表示操作完成。点击被接收与页面达到预期状态需要分别核对。
- `awaiting_confirmation` 表示等待手机确认。使用 `request.status` 查询，或用 `request.cancel` 取消原请求。两类操作的 `targetRequestId` 都指向原操作。
- `denied`、`failed` 和 `cancelled` 分别表示拒绝、失败和取消。已经交给 Android 的动作无法通过取消撤回。
- 请求已交付但无法判断写入结果时使用 `outcome_unknown`。断线、脚本退出或超时都不能证明原动作没有执行。保留原标识查询，禁止自动换标识重发短信或触控。
