# Android Agent 提问与选择回答

工作台、气泡和系统助理共用时间线问答卡片。每张卡支持多题、题目说明、选项说明、单选、多选和自定义文本，所有题目填写完毕后可提交。单选时自定义文本替代选项，多选时可以附加文本。卡片沿用会话的账号、Host 和会话身份，审批仍按原有权限申请流程处理。

## Host 兼容范围

核对基线为 `ds-harness-remote` 的 `main@f5326bbc`（2026 年 12 月 2 日）与 `v0.6.9@f453609f`（2026 年 12 月 1 日发布）。这是当时的历史调查。当前仓库固定的发布版为 `v0.6.11@fe8a6017e4cc4ce6c44ed4c0dd57485d17490cbc`，核对的 main 为 `980e126f935d21ec1b5c456c24bbe0c40ddbd5a6`。下表的功能判断尚需在新固定版本逐项复核。 [上游分支快照](https://github.com/liguobao/ds-harness-remote/tree/f5326bbc7d6eefeaf086ce8258f36a2fc4178afe) · [v0.6.9 发布](https://github.com/liguobao/ds-harness-remote/releases/tag/v0.6.9)

| 后端 | 支持范围 |
| --- | --- |
| DSH Session V3 | 普通问题使用 `$events/result` 回答或取消。计时问题在 Host 的 `attachWait` 窗口内经原请求回答。超时后仍可回答的问题用 `userQuestions/answer` 入队，Host 接纳后续轮次消息时结算。迟答没有独立取消接口。 |
| Cursor ACP | `v0.6.6` 起可通过 `agent.acp.respond` 写回结构化问卷和纯文本提问的答案。`v0.6.8` 起 Host 能暂挂并在获授权的连接重开流时重发仍待答的请求，前提是 Host 和原 Agent 仍存活且暂挂未过期。较旧 Host 可能下发题目但拒绝结构化答复，此时卡片提示当前 Host 无法提交，保留 Host 支持的取消操作。 |
| Codex | App Server 原生的 `item/tool/requestUserInput` 在 Remote Host 被拒绝。`codex.app.respond` 当前仅接受审批决策。 |
| OpenCode、Claude、Hermes | Remote Host 未声明 ACP `elicitation` 能力，也未转发 `elicitation/create`。原生应用或 Agent 自带客户端的问答接口无法经当前 Remote 链路调用。 |
| Pi、Antigravity、其他 ACP | Pi 的二选确认走标准审批。当前 Remote Host 的反向请求白名单没有为这些后端提供结构化问答。 |

协议依据见 [DSH 计时问题](https://github.com/deepseek-ai/deepseek-harness/blob/66491b05/docs/subsystems/user-questions.zh.md)、[Cursor 回传](https://github.com/liguobao/ds-harness-remote/blob/v0.6.6/packages/plugin/src/acp/gateway.ts#L2001)、[断线暂挂及重发](https://github.com/liguobao/ds-harness-remote/blob/f453609f3112c216cab240a864339214573077f9/packages/plugin/src/acp/gateway.ts#L1483)、[ACP 反向请求](https://github.com/liguobao/ds-harness-remote/blob/f5326bbc7d6eefeaf086ce8258f36a2fc4178afe/packages/plugin/src/acp/gateway.ts#L1910)和 [Codex 请求过滤](https://github.com/liguobao/ds-harness-remote/blob/f5326bbc7d6eefeaf086ce8258f36a2fc4178afe/packages/plugin/src/codex/domain.ts#L1433)。

## 状态与恢复

- DSH 用 `session/follow` 快照与 `session/control` 投影同步计时题。同一连接上的会话共享 `$events` 和控制订阅。任一共享订阅中断时，工作台、气泡和系统助理均可在当前会话重试，正文流继续接收消息。控制流重开后，Host 的基线会恢复待答题并回填断流期间的已答结果。重开会话流时，首个快照也可按同会话的工具调用 ID 补全原卡。Host 的 `settled` 条目只有调用 ID 和答案，回填需要客户端已有题面。同一连接上重放原待处理事件会沿用原审批卡或问答卡。计时题原事件撤销后，新的活动快照仍可保留迟答题。
- Cursor 在收件箱订阅建立后打开会话流。接管被拒绝或会话流关闭后，可以在原连接上重试开流并接收 Host 重发的待答请求。`attention.follow` 移除会暂时撤下对应答复入口，Host 重发时可恢复。本机发起的轮次使用 `session/prompt` 受理回执中的 `turnId`，回执先到或终态先到均可结算。同一轮明确取消会更新卡片状态，已确认的答案会保留。接管后，即使先收到问卷而尚无正文，也能按 Host 的会话帧顺序关联终态。已处理的终态及其正文补帧会去重。
- DSH 普通题收到空回执后显示 Host 已接收提交。计时题仍等待 Host 的投影结算。收到结束通知但缺少最终答案时，卡片只显示「提问已结束」。Cursor 的明确答复回执与 DSH 投影带来的答案可用于显示简洁结果。
- 明确未送达的答复可继续编辑并重试。Host 可能丢弃已经入队的迟答，用户可主动再次提交，由 Host 按问题身份去重。超时或网络中断造成的送达未知需要等 Host 重新给出状态。问答草稿存于界面，切换到新连接时由 Host 恢复仍可回答的问题。历史正文和备份不会携带本地草稿或远端答复句柄。
- 系统助理重连后，精简帧可能省略草稿。有待同步编辑时，上滑交接会等当前会话的草稿回显或补发；已经回显的草稿仍可直接交接。

## 验证

单元测试使用固定协议样本验证解析、答复与取消、会话隔离、重新连接后的待答恢复和答复失败重试。真实 Host 上 Agent 收到回传后继续执行、跨设备状态同步，以及 Host 或 Agent 重启后的表现需要单独验收。
