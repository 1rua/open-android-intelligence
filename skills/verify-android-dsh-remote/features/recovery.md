# 漫游和短时恢复期间发送

用户在原对话等待、打字或带附件发送时，短暂中断应保住内容。恢复后仅能自动提交在本机等待且从未交给传输的新请求。

## Sub-features

- `C1` 睡眠唤醒后应用心跳迟到，真实失联仍可检出。
- `D1` Wi-Fi 属性刷新、漫游、持续断网与真实切网。
- `E1` 并发唤醒时的原位恢复和五秒内本地发送。
- `E2` 超时、原会话改变、进程重启和结果未知。

## How to get to it (user POV)

保持已建立的工作台会话。用 `chat-composer-attach` 选取合成附件，在 `chat-composer-input` 编辑文字，经 `chat-composer-send` 提交。另验手机真实切网后自动恢复和用户主动重试。

## Driving it with 系统网络回调和工作台

Preconditions:

- 使用独立测试手机和可控制的测试网络。只对该测试链路施加故障。先确认正常收发，记录[双端证据和系统快照](README.md#双端取证)。
- **时序对照**。按模块独立运行，核对 XML 用例数量与失败项。休眠后匹配本轮应用心跳可保留原连接，错误回包不得延长有效期。正常调度下静默失联仍按原判定时间收束。

```bash
./apps/android/gradlew -p apps/android :gateway-client:testDebugUnitTest --tests RemoteSignalServiceHeartbeatTest
./apps/android/gradlew -p apps/android :app:testFullDebugUnitTest \
  --tests GatewayNetworkMonitorTest --tests RemoteNetworkContinuityTest --tests RemoteRuntimeRecoveryExperimentTest
./apps/android/gradlew -p apps/android :conversation-ui:testDebugUnitTest --tests WorkbenchLocalSendRecoveryTest --tests WorkbenchRecoveryDispatchTest
```

- **漫游**。在两台测试接入点间移动。原通道可回应时，属性刷新和瞬时丢失均不得导致重建。检查 `ANDROID_NETWORK_CALLBACK`、`NETWORK_CONFIRMATION` 和原连接代次。事件没发生时不能把原地等待当作漫游通过。
- **断网和切网**。在受控测试网分别制造持续中断和切换到另一条可用网络，记录恢复网络时刻、首次恢复收发时刻及新路由。新路径可能走 Relay。每次恢复保留原会话，套用[故障门槛](README.md#归因和通过门槛)。
- **未发新请求**。首次失联后 1～3 秒内完成接收端恢复。等待时点击发送一次，继续编辑下一条。只显示轻量状态，输入可用，Host 在恢复前收到 0 笔，恢复后收到唯一一笔且包含原文字和全部附件，下一条草稿不变。超过五秒仍未恢复时出现完整状态；原稿明确失败，恢复后仍为 0 笔，主动重试才增加 1 笔。
- **临近截止时间**。在第 4.9 秒恢复。分别让订阅、线程准备、分片、最终写入的发送锁等待至第 5.1 秒，检查正文与附件提交次数均为 0。只允许明确未发的原稿手动重试。
- **隔离旧请求**。分别复核切换会话和进程重启后不会自动提交。用[加密写入对照](control.md)丢弃对端接收后的确认，Host 的写入计数始终为 1。

## Gotchas

公网信令中断而数据通道仍可用时，消息可能直接成功。只有实际进入恢复窗口的操作才能证明短时排队。用首次失联时刻计时，重复网络回调不得延长五秒。不要对未知结果盲点重试。自动化虚拟时钟可以证明临界时刻，真实 Doze 须由系统旁证确认。
