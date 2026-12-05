# ACP 历史回放样例

`antigravity-history.json`、`pi-history.json` 和 `pi-history-assistant-first.json` 对应固定 Host `ds-harness-remote@eef232d2c43b0c9d04998a18db98cbc9e673e488`（v0.6.5）。Pi 样例来自 `pi-acp` 0.0.34 的隔离会话。

`antigravity-native-history.json` 和 `pi-truncated-history.json` 的事件由 `ds-harness-remote@f453609f3112c216cab240a864339214573077f9`（v0.6.9）`packages/plugin/src/acp/history-events.ts` 的 `AcpHistoryAccumulator` 生成。它接收合成的 `session/update` 通知，包括用户正文、助手思考、工具调用及完成更新、助手回复。Pi 样例额外输入一个早期轮次，使用 `maxEvents = 12`、`hardMaxEvents = 20` 触发同一截断分支。保留的用户消息 `id` 以 `:8` 结尾，事件 `seq` 为 `2`。`previousHistory` 是同一会话只输入早期轮次时的回包，用于验证截断后与本地已有历史合并的消息顺序。

两个 v0.6.9 样例的 `catalog` 按同提交 `packages/plugin/src/acp/gateway.ts` 的 `dsh/sessionList` 形状填充测试目录和原生会话 ID。`history` 放入上述生成器的 `events`，并按网关传回 `running: false`。样例用于通过 Android 的实际载体与仓储验证读取契约。
