# 在 LAN 观看 Codex 输出

查看一段持续回复，或打开有缓存回放和分片的会话。短时绘制卡顿后，应在同一条已认证连接上继续收取按序输出。

## Sub-features

- `A1` 首次打开会话、正常生成与缓存回放。
- `A2` 大回复的分片读取、关闭和界面消费阻塞。
- `A3` 原连接可用、超量时隔离慢订阅者和历史补读。

## How to get to it (user POV)

从登录后的主机列表选择测试电脑，进入 Codex 工作区。通过会话浏览器打开已有对话或从新会话发送第一条合成请求。检查标题下方显示 LAN。对照 `chat-workbench-root`、`chat-timeline` 和 `chat-composer-input` 确认仍在原工作台。

## Driving it with Android 工作台和双端日志

Preconditions:

- 预备已授权测试设备、带持续回复的 Codex Host 和含有大回复的列表。不具备大回复时将 A2 真机项记为未验证。
- **自动回放**。运行如下命令，检查各批次均完整且不重复、阻塞期间的探测和恢复后的新查询走同一连接。第二轮用 32 KiB 合成正文强制执行。确认 XML 测试数大于零，无失败和跳过。

```bash
./apps/android/gradlew -p apps/android :conversation-data:testDebugUnitTest \
  --tests RemoteReplayLoadTest --tests RemoteCarrierStreamOrderingTest --tests RemoteRepositoryEventCommitTest
OAI_REMOTE_REPLAY_TEXT_BYTES=32768 ./apps/android/gradlew -p apps/android \
  :conversation-data:testDebugUnitTest --rerun --tests RemoteReplayLoadTest
./apps/android/gradlew -p apps/android :gateway-client:testDebugUnitTest --tests RemoteRpcTraceTest
```

- **复现一分钟**。启动[短采集](../SKILL.md#drive)，持续查看 Codex 输出或等待回复。记录请求发起、首次输出、停止更新、弱提示、恢复和结束的时刻。不要主动刷新、切换或退出。
- **连续浸泡**。在测试工作台首次连接之前启动[连续采集](../SKILL.md#drive)，先取得 `TUNNEL_READY` 与 `HOST_AUTHENTICATED` 的共同匿名连接及 LAN 路由。从此刻连续观察至少一小时。前 20 分钟反复完成普通回复，随后 20 分钟生成大回复并滚动查看历史，最后 20 分钟混合等待和持续显示。每段至少完成一轮。收尾再次在原会话发送合成探测并确认到达，保留各段轮数、首尾编号和缺漏数。对照 Host 与手机上同一轮结果，只记录计数。
- **通过门槛**。没有物理中断时，原数据代次只有一个，工作台路由保持 LAN，意外通道关闭、重复重连、`CONNECTION_REPLACED` 互踢、缺失及重复交付均为 0。能用原连接发出最后一轮查询。每段都有手机事件和实际业务证据，满足[共用归因规则](README.md#归因和通过门槛)。

## Gotchas

- 自动回放从认证后的字节通道到仓储的界面订阅者。需要另验真实绘制、无线链路和原生 WebRTC。
- `RPC_QUEUE` 的字节数是线格式队列预算，不能直接当成进程内存。结合 `STREAM_TRANSFER_READ`、`STREAM_BACKPRESSURE` 的阶段、`transferClose` 和 `peakDepth` 核对先后。
- 中途才开始采集，Host 可能没有新增符合条件的日志。显式报告缺失，保留现场并重新安排独立窗口。在窗口内切换工作区或主动重连会破坏稳态基线。
