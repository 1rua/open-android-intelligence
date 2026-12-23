# Open Android Intelligence 项目架构

OAI 是连接电脑 Agent 的 Android 客户端。手机可以接续电脑上的真实会话，电脑也可以通过 [oai-phone-control Skill](integrations/skills/oai-phone-control/SKILL.md) 在用户授权范围内读取信息和操作屏幕。两种用法共用 DSH Remote 的登录与传输，分别管理工作状态。

## 连接与角色

| 组件 | 职责 |
| --- | --- |
| Android App | 登录账号或扫码配对，选定电脑，保持 Remote 客户端连接，管理本机权限和手机操作 |
| 官方 DSH Remote | 设备发现、身份验证、信令、局域网与公网选路、端到端加密传输 |
| 电脑 DSH Host | 提供真实的会话和工作区，按电脑本机设置将回环请求转给 Skill |
| 电脑 Agent | 需要手机能力时加载 Skill，运行随附脚本，按结果决定下一步 |

协议互通以 [DSH Remote 0.6.11](https://github.com/liguobao/ds-harness-remote/tree/v0.6.11) 为基准。手机仅以 Client 身份参与连接。更换电脑或账号时，旧连接上的请求和授权确认失效。同一账号下的其他电脑不能接手正在执行的请求。

## 聊天和手机操作如何共存

聊天使用真实的 Harness、Codex 或 ACP 后端。工作区、原生会话、模型、消息、附件和审批由相应后端管理。Android 在本地保存按账号和会话隔离的加密记录。默认数字助理的圈屏提问和聊天完成提醒独立于手机控制。

手机普通消息携带当前客户端的设备名与 ID，供 Agent 识别本次来源。电脑可按需查询已连接的 Remote 客户端和本次回应探测的 OAI 手机。每台手机独立绑定，Agent 根据用户要求选择操作目标，来源提示无法替代手机授权。

手机操作由电脑发起。Agent 可以直接在电脑上工作，手机无需打开对话。调用期间，Skill 脚本在电脑回环地址等候手机领取指令。手机经已认证的 Remote 通道调用 [官方回环转发接口](https://github.com/liguobao/ds-harness-remote/blob/v0.6.11/docs/protocol.md#restricted-loopback-preview)，执行后返回结果。脚本完成或超时即退出，电脑端不需要独立的 OAI 常驻服务。

聊天、任务提醒和手机待命共用到当前电脑的已认证通道。只要前台或已获准的后台工作仍需要这条通道，就保持连接。正常返回前台和刷新会话列表沿用原连接。断线后恢复原会话订阅、核对任务提醒，并同步恢复手机请求领取。账号授权、待命资格和具体操作权限仍分别检查。

用户打开「允许后台任务」后，应用通过前台服务维持已选电脑的连接。「允许后台运行」用于向系统申请忽略电池优化。允许探测时，手机在空闲状态每两秒检查一次请求，刚完成操作的三十秒内每秒检查一次。空闲时电脑没有脚本监听属于正常情况。控机请求不创建工作区、不选择模型，也不发送聊天消息。

系统仍可能暂停后台进程。此时电脑可以看到已连接的手机，但本轮状态查询尚未收到回执。判断在线情况时分别核对主机连接和手机回应，不能仅凭已保存的绑定推断在线，也不能因一次查询超时就断开聊天。

## Android 模块

| 模块 | 职责 |
| --- | --- |
| `:app` | 工作台、账号与设置、手机能力执行和系统服务装配 |
| `:gateway-client` | Remote 账号、客户端连接、身份核验、Noise 加密、WebRTC 和 Relay |
| `:conversation-domain`、`:conversation-data`、`:conversation-ui` | 会话模型、原生协议转换、历史恢复、附件与界面 |
| `:assistant-holder` | 系统默认数字助理、圈屏提问和交接 |
| `:encrypted-store`、`:core-model` | 加密存储和跨模块共享模型 |
| `:design-system`、`:ui-resources` | 主题、共享组件和多语言资源 |

## 如何扩展手机能力

所有手机操作集中在 [mobile/phone](apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/phone/)。新增能力时，先在该目录创建对应的功能子目录，编写原生执行逻辑和同结构测试，然后将操作接入 `PhoneActions` 和本机授权。跨端参数、结果和异常同步更新[手机控制契约](docs/contracts/oai-control-rpc-v1.md)与 [Skill 指令参考](integrations/skills/oai-phone-control/references/protocol-and-tools.md)。普通设备操作无需调整 Remote 的认证和选路。

## 手机授权

通知、短信、通话记录和屏幕由 Android 本机开关及系统权限共同决定。通知查询还受应用范围限制。短信发送和屏幕操作按只读、手动或自动模式执行。新通知和短信不会自动进入电脑会话。

锁屏时，只有当前账号已开启「允许后台任务」且正在待命，才能在上述授权范围内读取通知、收件箱和通话记录。

发送短信需要解锁。本机确认、观察与操控屏幕还需要亮屏。熄屏但未锁定时，自动发送短信仍按原授权执行，无需开启无障碍服务。系统发送结果和送达情况分开报告。

屏幕操作期间，手机提供可拖动、收起和展开的控制条，与通知同步显示正在操作或已暂停。用户可以在两次指令之间暂停，再从手机恢复。急停沿用本机停用逻辑。

当连接在点击或短信提交后中断，调用方通过原请求标识查询结果。无法证明执行结果时保留未知状态，避免重复操作。诊断日志仅保留状态和必要的脱敏关联信息。

具体请求和回执见[手机控制契约](docs/contracts/oai-control-rpc-v1.md)。开发和验证入口见 [Android 工程说明](apps/android/README.md) 与[测试说明](TEST_INFRA.md)。
