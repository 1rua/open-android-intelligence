# 修复 Android 原生会话的历史回放

关联 Issue #292。诊断基线为 `bcf6f1ea`，对照 DS Harness Remote Host `v0.6.5@eef232d2`。

- Codex 的 `dsh/sessionHistory` 返回持久事件，消息外层有角色和来源，正文块只含类型和文本。Android 的逐块来源校验丢掉了用户提示词与助手回答，工具仍能投影。对照 Host 的 `packages/plugin/src/codex/virtual-history.ts` 与 Android 的 `RemoteTimelineProjection.kt`。
- Antigravity 的 `dsh/sessionHistory` 直读宿主存档，归档用户 ID 为 `user:<步骤号>`，助手 ID 为 `<请求的会话 ID>:<步骤号>`，且助手省略来源。通用 ACP 投影未识别该格式。Host 的 `packages/plugin/src/acp/adapters/antigravity/transcript-loader.ts` 还会在存档缺失、不可读或无可投影内容时给出空事件列表。
- Pi 宿主允许已通过目录授权的连接独立读取历史。实时订阅受会话归属限制。Android 先等待订阅，导致 `CURSOR_SESSION_OWNED` 提前截断历史请求。固定版本的 Pi 归档 ID 后缀与事件序号使用同一个计数器。对照 Host 的 `packages/plugin/src/acp/gateway.ts` 和 `history-events.ts`。

在客户端的对应历史读入口适配归档，沿用会话身份、可见性、正文清洗和合并规则。Antigravity 的历史空包显示可重试的历史提示。Pi 的读旁路只允许宿主确认的归属冲突，并按来源区分历史格式与连接错误。

先用真实载体和仓储加远端回包夹具复现，再验证工作台显示与镜像恢复。覆盖重复读取、分片、工具结果、Diff、既有缓存与实时事件。真实 Host 与真机的验证结果单独记录。
