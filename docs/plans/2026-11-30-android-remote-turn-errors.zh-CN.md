# Android 与 Remote Host 会话错误透传

关联 Android issue #268。基线 `b595afb1cf0a` 已复现两处问题。RPC 和载体收到错误后只保留分类码，轮次结算又归并成 `AGENT_REQUEST_FAILED`。明确拒绝的回放中，消息已进入 `FAILED`，轮次仍是 `QUEUED`。

- Host 在已授权会话的 ACP `prompt_failed` 和 Codex `rpc.error.details.upstream` 提供可公开的上游诊断。Android 同时处理 Typert 结果、Session V3 终态、ACP 失败和 Codex 终态。
- 错误归属取自接收边界。时间线每轮呈现一份可完整阅读和复制的详情，客户端连接提示只由本地传输证据触发。
- 轮次结束按已验证的会话、请求和轮次身份收尾，保留已有正文和工具结果。发送后缺少权威回执保留结果未知，等待对账。
- 验收覆盖 Host 出站帧、Android 载体及轮次结算、加密历史恢复和完整工作台的实际展示。使用合成 429、401、上下文超限、工具异常、明确拒绝、迟到帧和本地断线验证。

`conversation-data` 的 `remote-error-wire` 夹具取自上游 PR #688 的 Host 出站测试。回放将事件 ID、请求 ID 和时间归一为测试值，经过 Android RPC、实际载体和仓储断言失败终态及错误字段。工作台测试单独验证显示、复制及思考气泡收尾。
