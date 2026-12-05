# 修复 Android 原生会话的历史回放

关联 Issue #292。诊断基线为 `bcf6f1ea`，对照 DS Harness Remote Host `v0.6.5@eef232d2`。

- Codex 的 `dsh/sessionHistory` 返回持久事件，消息外层有角色和来源，正文块只含类型和文本。Android 的逐块来源校验丢掉了用户提示词与助手回答，工具仍能投影。对照 Host 的 `packages/plugin/src/codex/virtual-history.ts` 与 Android 的 `RemoteTimelineProjection.kt`。
- Antigravity 的 `dsh/sessionHistory` 直读宿主存档，归档用户 ID 为 `user:<步骤号>`，助手 ID 为 `<请求的会话 ID>:<步骤号>`，且助手省略来源。通用 ACP 投影未识别该格式。Host 的 `packages/plugin/src/acp/adapters/antigravity/transcript-loader.ts` 还会在存档缺失、不可读或无可投影内容时给出空事件列表。
- Pi 宿主允许已通过目录授权的连接独立读取历史。实时订阅受会话归属限制。Android 先等待订阅，导致 `CURSOR_SESSION_OWNED` 提前截断历史请求。固定版本的 Pi 归档 ID 后缀与事件序号使用同一个计数器。对照 Host 的 `packages/plugin/src/acp/gateway.ts` 和 `history-events.ts`。

Codex 从旧归档补齐正文来源。归档可补齐仅含附件的镜像行，以及已结束轮次中可匹配的流式正文前缀。跨页补齐使用同一快照游标链上的完成记录。已确认正文沿用原有的可见性版本，工作台可合并同修订的可见附件。通知对账保留已读取的撤回，即使该消息已移出宿主首页。单条镜像损坏时隔离对应条目，完整远端历史中已核验的内容仍可只读展示，原镜像记录保留。

Antigravity 历史空包在已有会话中显示可重试提示。相同认证身份重连后可继续使用本机的新建回执。带图提示词在宿主接受分块提交前过期时，回执仍有效。Antigravity 与 Pi 在宿主确认实时会话归属冲突后可请求独立的只读历史。Pi 校验当前会话的归档消息身份和整数时间，按错误来源区分历史格式、连接和拒绝，并保留游标重试。

先用真实载体和仓储加远端回包夹具复现，再验证工作台显示与镜像恢复。覆盖重复读取、分片、工具结果、Diff、既有缓存与实时事件。真实 Host 与真机的验证结果单独记录。
