# 公网信令中断与授权撤销

同一局域网内继续接收电脑回复，同时验证失去授权后旧连接确实不能再用。获租约和未获租约两类服务端应当分别记录。

## Sub-features

- `B1` 固定服务端未协商续接时安全关闭，撤权即失效。
- `B2` 双方明确协商续接、取得票据、Noise 认证和首个确认后，控制面短断期间继续加密收发。
- `B3` 过期与撤权，已发出但应答丢失的写入不得重放。

## How to get to it (user POV)

在手机上选择电脑的 Codex 工作区，观察 LAN 输出。在同一电脑通过[手机 Skill](../../../integrations/skills/oai-phone-control/SKILL.md)执行已授权的只读请求，确认聊天不中断。真实撤销仅限可销毁的测试注册，不能撤销用户的日用设备。

## Driving it with 固定 Server 和上游客户端

Preconditions:

- [Doctor](../SKILL.md#doctor) 通过，本地允许绑定回环临时端口。以下自动化无需外部账号、线上网关或手机。
- **主验证**。运行 [Drive](../SKILL.md#drive) 的 Node 命令。核对 `control.tap` 的固定服务端 4 项和上游客户端 22 项均执行。固定服务端通过真实 HTTP 注册及 WebSocket 协商，分别断 Client 和 Host 的控制面，对端都应收到绑定原连接的 `CONNECTION_FAILED`。撤销独立测试设备时该设备控制连接关闭，Host 收到 `AUTH_INVALID`。
- **续流**。在支持租约的隔离信令对端上，控制面失联 1、3、5、30、299 秒，每秒一次加密查询，共 338 次均成功。每组恢复后只发生一次初始建链和一次 Noise 握手，密文计数连续。首确认缺失、无票、未协商或数据面失效时，旧通道均不得保留。
- **边界**。有效期从请求发出计。第 299999 毫秒仍可收发，第 300000 毫秒必须失效。迟到 30000 毫秒的确认不能授予独立存活资格。收到撤权、替换或要求重新发现网关时立即失效。丢弃已受理的 Codex 写入应答后，仍可查询且 Host 总共只执行一次写入。
- **Android 端协议测试**。运行 `./apps/android/gradlew -p apps/android :gateway-client:testDebugUnitTest --tests FixedRemoteServerTest --tests RemoteControlLeaseInteropTest`，核对无跳过及账号撤销、真实握手、双端加密 RPC 和原连接连续性。分开记录 Android 与 Node 结果。
- **真机**。使用获准的测试网关，仅断测试账号的控制连接，保持局域网和业务通道可通。以双端确认、加密请求结果和原路由为准，检查相同数据代次。分别验证短断与保持断开直至租约到期。恢复前明确撤销测试设备时，未收到通知的端点最迟于有效期限失效；收到撤权的一端立即失效。

## Gotchas

固定 v0.6.11 Server 不协商 `transport.webrtc.resume.v1`，只转发不透明的握手载荷。具备租约的对照使用真实上游客户端、Noise 和回环 WebSocket，替换信令对端、原生 RTC 和时间源。线上服务端实测必须核实 `CONTROL_READY.rtcResume`、首个有效确认与数据面存活。仅看到 LAN 路由、声明能力或心跳不能判定已有租约。
