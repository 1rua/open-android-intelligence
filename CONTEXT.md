# open-android-intelligence 领域词汇

本词汇表描述已确认的 DSH Remote 目标架构，全局架构与模块边界参见 [PROJECT.md](PROJECT.md)。

## Android 设备能力

**Android 客户端（OAI）**
手机上用于远程聊天、数字助理和本机设备授权的应用。手机通过已连接的电脑收取操作请求，实际操作由 Android 执行。

**本机能力策略（Local Capability Policy）**:
由 Android 用户控制、限定本机能力是否可用以及可访问范围的策略；它独立于 Remote 登录身份和 Agent 会话。
_Avoid_: Remote 账号授权、设备发现、Agent 请求同意

**能力授权模式（Capability Authorization Mode）**:
本机用户为能力选择的只读、手动或自动规则。屏幕控制和短信发送在只读下关闭，手动需本机确认，自动由本机策略与实际系统权限裁决。
_Avoid_: Android 系统权限、自动扩大许可

**能力生效状态（Capability Readiness）**:
安装级能力开关已开启，且当前模式需要的能力提供者与系统授权均就绪的事实。手动发送还需本机确认窗口就绪。
_Avoid_: 一级入口开关状态、系统权限就绪状态、通知应用白名单数量

**设备发现（Device Discovery）**:
Remote 账号识别同一账号下可联系设备的过程；发现设备本身不代表该设备授予了任何能力。
_Avoid_: 能力授权、登录凭据、同账号设备许可

**紧急停用（Kill Switch）**:
用户立即停止本机受控能力执行并撤销相关活动许可的安全动作。
_Avoid_: 普通断开连接、服务端账号停用

## Remote 与 Agent 身份

**Remote 服务（RemoteServer）**:
提供账号、设备目录、连接协调和密文转发的服务；它可以由官方或兼容自托管部署提供，不拥有手机能力许可。
_Avoid_: Android 客户端、AgentBackend、旧协议服务

**Remote 账号（Remote Account）**:
用户在一个 Remote 服务上的身份；Android 同一时刻以一个 Remote 账号作为活动远程身份。
_Avoid_: Host 身份、AgentEndpoint、设备能力许可

**设备身份（DeviceIdentity）**:
Remote 用来验证客户端或主机的身份。授予手机能力由用户在 Android 上单独决定。
_Avoid_: Android 安装配置、用户账号、Agent 身份

**主机（Host）**:
运行原版 DSH Remote 插件的电脑，提供真实会话与用户在本机允许的回环服务。
_Avoid_: Android 客户端、Remote 服务、AgentBackend

**Agent 后端（AgentBackend）**:
由 DSH 主机提供的 Agent 执行环境；不同后端可以拥有不同的会话、模型与工作区能力。
_Avoid_: Remote 服务、手机能力、模型名称

**Agent 端点（AgentEndpoint）**:
用户可选择的扁平 Agent 调用目标，用于把请求路由到一个可用的 Agent 后端及其工作区；目标之间不隐含父子关系。
_Avoid_: 嵌套后端层级、设备身份、会话 ID

**客户端身份（RemoteClient）**
手机登录或扫码配对后持有的设备身份，用于访问电脑。聊天与手机待命共享同一电脑的已认证通道。

## 会话与消息

**会话（Session）**:
归属于一个端点、承载连续输入与结果的 Agent 对话。不同端点的同名会话各自独立。
_Avoid_: Remote 登录、全局会话 ID、本地缓存

**原生会话（NativeSession）**:
由 Agent 后端拥有的真实会话；会话内容和生成状态以该后端为权威，模型与思考强度选项取决于该会话实际提供的能力。
_Avoid_: Remote 登录会话、Android 本地历史副本、服务端会话线程

**消息（Message）**:
属于一个会话的用户输入、Agent 回复或确定性执行结果；后端差异不改变消息的会话归属。
_Avoid_: 独立设备请求、附件本体、Agent 账号

**会话投影（SessionProjection）**:
为呈现和操作后端原生会话而形成的适配视图；它不产生另一份原生会话权威。
_Avoid_: 第二会话、独立聊天历史、RemoteClient

**加密离线镜像（Encrypted Conversation Mirror）**:
Android 为已访问或提前保存的会话保留的本地加密记录。记录按账号与端点隔离，提供离线阅读，后端继续作为会话权威。
_Avoid_: 内存投影、第二个 Agent 会话库、跨端点共享历史

**会话轮次（Conversation Turn）**:
由用户发起的一次问答，包含同轮思考、工具调用、助手回复及其当前状态。
_Avoid_: 网络分页、单条消息

**历史覆盖（History Coverage）**:
本地已核验保存的历史范围。从会话起点连续保存到最新部分时，历史覆盖完整。
_Avoid_: 首屏就绪、预缓存完成

**近期会话预缓存（Recent Conversation Prefetch）**:
手机在合格 Wi-Fi 与充电条件下提前保存当前主机和助手的近期会话的最近部分，以便随后快速打开或离线阅读。
_Avoid_: 后台执行 Agent、已读记录

**发送原子（Send Atom）**:
用户一次明确发送产生的独立内容与身份；即使被合并提交，也保留其来源和发送结果。
_Avoid_: 网络重试、服务端轮次、合并后丢失来源的文本

**消息合并批次（Send Batch）**:
Android 按用户偏好把连续发送原子组成的一次提交；批次不替代各原子的身份，也不隐式跨越附件与命令边界。
_Avoid_: 服务端消息合并、多个会话共用队列、隐式重发

**附件草稿（Attachment Draft）**:
用户在消息发送前选定并仍可编辑的附件集合；草稿转入提交后，其内容和顺序固定。
_Avoid_: 已提交附件、后台收集内容、系统文件授权

**原子附件提交（Atomic Attachment Submission）**:
一次消息提交中，文本与选定附件作为一个整体被接受或拒绝；不得悄悄丢弃部分附件后仍报告完整成功。
_Avoid_: 部分发送、隐式重试、上传完成即发送

## 手机控制与屏幕语义

**手机控制 Skill（oai-phone-control）**
Agent 按需加载的说明和脚本。脚本在运行 DSH Remote 的电脑上临时接收手机请求，返回结果后退出。

**消息来源设备**
当前普通消息所附的 OAI 手机名称与 Remote 客户端 ID。名称可重复或变更，完整 ID 用于区分设备。消息的发送设备和用户指定的操作目标可以不同。

**后台待命**
手机退到后台时，按用户开关维持到选定电脑的连接并检查是否有待执行请求。电脑没有运行脚本时，手机不读取通知、短信、通话记录或屏幕来上报。

**手机操作请求**
一次有独立标识的查询或动作。调用方用标识查询和取消请求，聊天历史和普通消息不能触发操作。

**操作回执（OperationReceipt）**:
对一个已接收控制操作的结果记录，用于让调用方确认该操作已完成、被拒绝或仍无法判定。
_Avoid_: 聊天消息、授权凭据、执行日志正文

**结果未知（OutcomeUnknown）**:
操作可能已经产生外部影响，但当前没有足够证据确认结果的状态；它不能被当作成功，也不能据此盲目重做。
_Avoid_: 失败、成功、可安全重试

**工作区选择（WorkspaceSelection）**:
用户在某个 Host 的 DSH、Codex 或 ACP 后端中选择工作区及对话的行为；本客户端只支持这种用户主动选择，后台跨工作区调度（包括 `remote_agent_delegate`）属于上游能力，不是本项目的工具、接口或验收项。
_Avoid_: 手机能力授权、模型切换、Remote 账号切换

**屏幕观察（ScreenObservation）**:
在本机许可范围内取得的当前屏幕结构或图像事实；观察结果不授予后续操作权限。
_Avoid_: 屏幕控制、持久屏幕历史、授权回执

**语义节点（SemanticNode）**:
无障碍界面树中描述可见控件及其语义属性的节点。
_Avoid_: 像素区域、永久控件 ID、通用目标句柄

**快照绑定目标（SnapshotBoundTarget）**:
与一次屏幕观察及其界面状态相绑定的操作目标；界面状态改变后，旧目标不能直接沿用。
_Avoid_: 永久节点引用、跨页面定位、可盲目重放目标

**标记集（Set-of-Mark, SoM）**:
屏幕观察中用于明确指出候选目标及其语义的标注集合，供用户或 Agent 形成可核验的操作意图。
_Avoid_: 任意坐标集合、截图权限、自动点击

**界面稳定（UiSettled）**:
界面在一次操作后进入可继续观察或判断的稳定状态；尚未稳定时，后续动作不得假定上一动作已产生预期界面。
_Avoid_: 操作成功回执、固定等待时长、动作重试

**无障碍确认（AccessibilityConfirmation）**:
通过 Android 无障碍界面向用户呈现并取得的本机操作确认；远程请求不能伪造这项用户决定。
_Avoid_: Agent 同意、账号登录、系统权限授予

**锁屏边界（Lock-screen Boundary）**:
设备锁定时，只允许本机明确授予后台访问的数据能力；屏幕观察、截图和屏幕控制均不可用。
_Avoid_: 锁屏绕过、无障碍授权等同解锁、后台屏幕访问

## 默认助理

**默认助理入口（Default Assistant Entry）**:
用户通过 Android 系统选择的助理身份唤起 Android 宿主的入口；系统角色只决定唤起方式，不授予屏幕或插件能力。
_Avoid_: Remote 账号、默认 Agent、屏幕许可

**助理会话（Assistant Session）**:
由默认助理入口唤起、可承载临时对话草稿与附件的 Android 会话界面。
_Avoid_: NativeSession、常驻控制总线、系统 LLM

**助理交接（Assistant Handoff）**:
用户把助理会话中的当前对话意图、草稿和附件交给 Android 主会话界面的动作；交接结果必须明确，不得静默丢失草稿。
_Avoid_: 后台复制、隐式发送、第二份历史
