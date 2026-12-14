# 手机控机与通知短信直发验收记录

## 2026-12-15 实测补充

本次使用 Android 提交 `284c9b2b`、构建 `17571`，DSH Web `0.3.0-rc.1` 与 Remote `0.6.11`。主动重新登录后，手机 Host 显示 `REGISTERED`、`ONLINE`。原生工具和独立 MCP Stdio 各取得 7 项能力，并分别通过独立任务获取界面树。现用 Web 未安装桥。

- 通知专用会话中，Harness 在线和离线补发各 1 次，Codex 和 ACP Antigravity 各 1 次，均已核对会话中的单个文本块与原文一致。白名单外、白名单内未命中关键词的对照通知均未进入测试会话。真实短信和本机点按拒绝仍待验证。
- 03:02 的用户真实对话首次出现 `REMOTE_DISCOVERY_FAILED`。独立测试按默认流程发现 6 次，其中 4 次报 `Active WebRTC channel closed`，2 次经 TURN 成功。
- 03:04:02 的手机 `ui.dump_tree` 原请求显示 `completed`、`succeeded`。原生 DSH 三次自行填写 `cursor={beforeSeq:0,throughSeq:0}` 均取回 0 条记录，省略后在 20 条记录内命中该结果。经 SHA-256 校验，原结果为 47,891 字节、102 个节点且被截断，文件内容为带范围限制的界面树。
- `preset` 传入空字符串触发 `too_small`，不需要配置该参数。当前分支 `b4a6106f` 已修正 Skill，用户目录实装同一份。仅修改 Skill 后，Terra Low 连续 21 次读取仍自行填写游标。
- 现用 DSH 适配器为 `@deepseek-ai/dsh-llm-pi-ai`，使用 `openai-responses`，原生工具参数可选。仅在现有 `providers` 已显式声明的 `models` 列表中，为 Terra 模型条目增加 `compat.supportsStrictMode: true`，同路由各档共用。
- 离线对照 20 次，普通函数工具从省略 `strict` 变为显式 `strict: false`。该选项限于本次验证的适配器和模型。未抓取线上网关请求，无法推断远端原因。
- 调整后，03:40 和 03:42 的两次现用原生聊天分别以单步和独立任务成功，均匹配一个指定控件节点且未填写游标，独立任务也省略 `preset`。

本组结果基于旧包，不证明后续手机并发连接修复。以下为 2026-12-14 的历史记录。

## 2026-12-14 历史记录

记录日期为 2026-12-14，时间均为北京时间。源码依据为 22:04 的提交 `2be4a4a9`，对照的 `dev` 为 `baa3af45`。**真机端到端验收尚未完成**。下列结果均为各自时间和范围内的阶段性快照，不能推断 CI、候选安装包及真实会话均已通过。

| 问题 | 已有证据 | 尚待验证 |
| --- | --- | --- |
| #339 双端定位 | 旧手机现场有 Host 注册拒绝、Client 上线和推送鉴权失败的日志。源码可定位推送错误的抛出点。 | 撤销的触发者、服务端原因和真实请求链每一跳尚未查明。 |
| #340 发现与能力 | 已核对 Remote 0.6.11 正式版与上游主线，隔离桥状态查询成功。 | 现用授权客户端仍未发现目标手机，也未取得该手机 `control-bus` 的完整能力目录。 |
| #341 独立任务与授权 | 隔离环境中真实 Stdio 可调用桥状态。 | 两个入口均未在目标真机完成独立任务、`ui.dump_tree`、本机授权、拒绝及断线回执验证。 |
| #342 三类后端 | 完成 ACP、Codex 的受控边界实验及 Harness 合成大请求实验。 | 三类后端均缺少目标真实会话历史核对，Harness 实际可投递上限未测出。 |
| #343 通知短信入队 | 已有授权、筛选、去重、加密恢复及相关测试。 | 真机通知和短信的正反例、保存重开与恢复尚未验收。 |
| #344 完整正文直发 | 代码按目标会话提交单条完整文本，区分未派发和结果未知。 | 三类后端的真机实际投递、离线恢复、结果未知后不重发及会话正文尚未验收。 |
| #345 旧协议退役 | 提交 `2be4a4a9` 的受跟踪文件中，五个完整旧标识经全仓检索无匹配。 | 真机直发闭环和受影响能力回归尚未完成。 |
| #346 最终验收 | 有定向自动化、快测、隔离桥及候选安装包证据。 | 双入口真机控机、真实通知短信和对应版本的完整门禁尚待完成。 |

旧现场为 Note20 Ultra、Android 13、应用 `0.3.1-dev` 构建 `17101`。02:05:07.042 手机日志出现 `OAI-Virtual-Host REGISTRATION DEVICE_REVOKED`，02:05:07.515 同进程出现 `OAI-Remote-Client CONTROL_ONLINE`。02:25:49.351 和 02:25:50.825 出现 `RemotePushClient REMOTE_PUSH_CHANNEL_FAILED:REMOTE_PUSH_HOST_AUTH_REQUIRED`。这些日志不足以说明是谁撤销了设备，也不能把推送错误认定为控机请求的唯一断点。

现用 Web Remote 曾从 0.6.5 升至 0.6.11 并重启，出现 Host 与 Client 上线日志。06:43:53，同一旧版手机的 Client 上线。07:11 手机连接和账号界面显示主动会话已连接、手机受控连接失败，无障碍、通知监听及 `READ_SMS` 已启用。07:08–07:09，现用已授权客户端加载 npm 0.6.11 官方 `ClientModeRuntime` 与原版 `remote_list_hosts`，三次均返回三台在线设备，唯一安卓条目属于其他型号，虽有 `harness/phone-capabilities`，不能认作目标手机，也没有对其继续操作。

21:57，以独立运行的现用授权 Client 调用官方 `remote_list_hosts` 仍未列出 Note20。现用 DSH 为 `0.3.0-rc.1`，仓内桥接代码已适配该版本的新路由接口。另在临时本地 Cordis/WebServer 与现用已授权 Client 组成的隔离环境启用仓库桥，真实 Stdio 调用 `android_bridge_status` 返回 `available: true`、`protocol: 1`、`phoneOnly: true`，临时监听已卸载。用户现用 Web 未安装手机 MCP 桥。隔离桥状态可用不能证明目标手机已被发现或控机成功。

提交 `2be4a4a9` 的 `Android APK Artifact` 工作流编号为 `49304350496`，候选包版本号为 `17561`。通过 `apksigner` 核对，签名证书与旧版本及元数据一致。22:12:37，Note20 Ultra 保留数据覆盖安装并拉起该包后，保留的旧会话再次出现 `REGISTRATION DEVICE_REVOKED`，22:12:37.827 出现 `CONTROL_ONLINE`。这仍是 Host 注册失败、Client 上线的现场，尚不能认定真机问题已解决。等待用户主动重新登录后，再核对手机 Host 的注册和发现情况。

源码可给出具体检查位置。`REMOTE_PUSH_HOST_AUTH_REQUIRED` 在 [RemotePushClientConnection.kt](../../apps/android/gateway-client/src/main/kotlin/com/openandroidintelligence/gateway/remote/runtime/RemotePushClientConnection.kt#L166) 的 `hostCredential` 读取不到本机 Host 凭据时抛出。旧现场是否恰好经过该条件仍须现场关联验证。[RemoteLoginCoordinator.registerRoles](../../apps/android/gateway-client/src/main/kotlin/com/openandroidintelligence/gateway/remote/auth/RemoteLoginCoordinator.kt#L65) 只在主动登录且 Host 注册返回 `DEVICE_REVOKED` 时尝试生成并登记新 Host，[RemoteInstallationIdentityStore.reauthorizeHost](../../apps/android/gateway-client/src/main/kotlin/com/openandroidintelligence/gateway/remote/authproduction/RemoteInstallationIdentityStore.kt#L68) 将替换绑定到当前登录，并保留 Client 身份和设备名。未主动重新登录时不能据此更换 Host 身份。角色登记失败后，[RemoteCredentialVault.activate](../../apps/android/gateway-client/src/main/kotlin/com/openandroidintelligence/gateway/remote/authproduction/RemoteCredentialVault.kt#L225) 清除该失败角色的旧票据，避免另一角色激活时恢复残留凭据。

推送发送时，[RemoteRpcSession](../../apps/android/gateway-client/src/main/kotlin/com/openandroidintelligence/gateway/remote/rpc/RemoteRpcSession.kt#L148) 在发送锁内复核当前目标和授权，撤权后尚未派发的请求不能继续发送。已经交付传输但结果未知的请求保留未知状态，不自动重发。这些是源码及受控测试范围，不能代替真机撤权和断线验证。

正式互通基准为 npm Remote 0.6.11，发布提交 `fe8a6017e4cc4ce6c44ed4c0dd57485d17490cbc`。核对的主线为 `266583c2c0d40cf26b303ad27ff0345630802d70`，仓内 108 份登记原文中 104 份与主线逐字节相同，其余 4 份及差异见 [Remote 来源说明](../../tools/remote/README.md)。

- ACP 与 Codex 的受控实验分别允许单个文本块达到 262144 个 UTF-16 码元，262145 个中文字符被拒并返回 `INVALID_MESSAGE`。应用对包含模板和换行的全文检查此边界，超限不截断或拆分。
- 官方 0.6.11 的 `HarnessRemoteBridge` 处理了 4680169 字节的合成请求，通过 9 个传输片最终一次提交一个完整文本块。实验仅将外部会话入口替换为受控替身，没有证明真实会话历史。
- `openTransfer` 接受 288 MiB 的长度声明，增加 1 字节后拒绝。该实验未实际发送 288 MiB。对 Harness `0.2.2-rc.1` 的 `session/prompt` 文本路径检查未发现更小限制，也不能据此认定端到端上限。
- Harness 正式收件箱对同一请求 ID 提交不同文本时再次返回 `accepted: true`，但只保留一次插入，因此该回执不能单独证明新正文进入真实历史。提交 `2be4a4a9` 的实现对 Harness 使用 `accepted: true`，Codex 要求有效轮次 ID，ACP 要求受理回执与匹配终态。
- 官方 ACP 网关在开流与不开流下各测试成功和失败，共四种受控情况，均观察到匹配的流 ID、请求 ID、受理轮次 ID 和可到达的终态。实验使用受控外部进程及工作区持久化替身，不能代替真实目标会话历史。
- 提交 `2be4a4a9` 的 v2 加密存储包含格式 7 到 8 的处理，先校验再保存配置、去重期限和短信游标，退役旧积压与旧协议尾部。此处仅记录源码行为，未作真机迁移验收。

自动化结果按发生时间分别记录。07:24 网关定向回归为 16 类 270 项通过，07:35 App 推送相关回归为 20 类 138 项通过。后续定向回归中，登录、撤销与退出 107 项，授权窗 21 项，真实资源 14 项及推送 76 项均通过。这些是各次定向结果，不应相加或推断为同一次全量测试。

08:02 的一次 `npm run test:pr` 在 App 测试阶段记录 1788 项中 4 项失败、3 项跳过。失败集中于日志子进程未就绪，保留 `JAVA_TOOL_OPTIONS` 时复现 10 项中 4 项失败，取消该变量后定向复测 10 项通过。另一次 PR 验证被中断，退出码为 143。上述定向复测没有把整次 PR 门禁变成通过。

22:02 的 `npm run test:fast -- --since baa3af45` 通过，包含插件工具 90 项、手机 MCP 单元 53 项、Remote 测试 43 项和固定服务端测试 1 项。Android 阶段仅执行 `noVpnSurfaceCheck`，不能据此宣称全部 Android 测试通过。该快测发生在 22:04 创建提交 `2be4a4a9` 之前，记录本身不单独证明其对应提交内容。已有 `npm run lint` 通过记录，提交 `2be4a4a9` 的 CI 和完整 PR 门禁仍应分别核验。候选安装包及真机覆盖安装的证据见上文。

目标真机验收仍需先确认同一手机 Host 在线且客户端选中该设备，再通过原生 Remote 和外部 MCP 分别核对能力、独立任务、界面树和授权，随后验证通知短信的完整正文、筛选、离线恢复及未知结果不重发，并保留同一候选版本的脱敏双端证据。
