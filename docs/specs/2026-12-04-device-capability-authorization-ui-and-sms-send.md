# 设备能力与授权页面及短信发送闭环规格

2026-12-04 · 2026-12-05 按真机录屏修订 · 运行验收待完成 · issue #296 · PR #297

## 目标

本规格覆盖「设备能力与授权」一级页、屏幕/短信/通知/通话四个详情页及其直接关联的本机策略、主动推送和短信发送链路。Android 安装实例是设备能力授权的唯一权威，真实运行状态由本机策略、能力提供者和 Android 系统权限共同决定。远程参数和回执遵循 [OAI 手机控制 RPC v1](../contracts/oai-control-rpc-v1.md)。

## 一级页

一级页只显示以下四个能力入口。

- 屏幕
- 短信
- 通知
- 通话

插件管理位于四项能力下方，使用原有入口。四项能力沿用对应的 MD3 图标和配色，屏幕使用原屏幕读取图标。一级入口只显示总开关的「已开启」「已关闭」，沿用现有状态样式。

## 详情页骨架

顶部标题栏只保留返回按钮与页面标题。内容区以同一个圆角菜单承载下列区块。

1. 能力首行左侧是标题与实际生效状态，右侧是总开关。当前档位的能力均生效时显示绿色「已开启」，关闭、失败或未就绪时显示红色「未开启」。
2. 授权等级使用会话抽屉的 Agent 切换卡片和原地展开动效。默认收起，仅显示当前模式。触发卡片的按压区域与圆角边界贴合，展开前后同宽，下方内容顺势下移并遵循减少动态效果设置。屏幕和短信提供「只读」「手动」「自动」，通知和通话只提供「只读」。各选项附一句简短说明。
3. 通知和短信放置各自的专属配置。通知先显示读取应用入口，再显示主动推送。短信直接显示主动推送入口。
4. 页面底部嵌入独立圆角的 Android 系统权限菜单。每项显示权限名、绿色「已就绪」或红色「未开启」，以及当前可用的权限动作。

运行时权限可申请时用 Android 原生授权弹窗。引导与详情页共用短信读取及通话记录的授权状态。两个入口都允许在取消后重试，也都会在确认不可再次申请时进入应用设置。详情页已授权的权限也可打开应用设置。无障碍服务和通知使用权分别进入对应的专属设置。授权结果返回及重新进入页面时重新查询系统权限和能力生效状态。

所有卡片复用客户端现有圆角和 MD3 Dynamic Color 主题 Token。界面只展示用户可读文案。开关、选择项、筛选和目标即时生效。

## 策略矩阵

| 页面 | 只读 | 手动 | 自动 |
| --- | --- | --- | --- |
| 屏幕 | 开启屏幕读取与截图，关闭屏幕控制 | 开启读取、截图和控制，控制请求等待本机确认 | 开启读取、截图和控制，控制请求自动执行 |
| 短信 | 允许读取，禁止发送 | 允许读取，发送前本机确认 | 允许读取，权限就绪时自动发送 |
| 通知 | 允许读取 | 不提供 | 不提供 |
| 通话 | 允许读取 | 不提供 | 不提供 |

总开关关闭时一次关闭页面对应的底层能力，并保留所选模式。重新开启时恢复该模式。屏幕读取和截图固定走只读策略，控制按页面模式单独裁决。短信查询固定走只读策略，发送按页面模式单独裁决。安装实例一次提交同页的策略映射。

原生屏幕请求以同一份安装授权快照裁决模式、允许范围和版本。手动确认绑定发起确认时的版本。操控在写入派发记录和复核系统目标后，将最后一次授权复核与 Android 动作提交放在同一安装授权锁内。切档先提交时，旧请求以未执行结束。系统结果回调与动作后观察在锁外完成。

| 页面 | 顶部「已开启」条件 | 底部权限入口 |
| --- | --- | --- |
| 屏幕 | 总开关开启，无障碍服务及读屏、截图提供者就绪。手动和自动再检查控制提供者。 | 无障碍服务 |
| 短信 | 总开关开启。只读检查 `READ_SMS` 和短信读取提供者。手动和自动再检查 `SEND_SMS`、`READ_PHONE_STATE` 和短信发送提供者。手动还要求无障碍服务已连接并注册本机确认窗口。 | 只读显示「读取短信」。手动和自动增加「发送短信」与「读取电话状态」。本机确认窗口是手动发送的生效条件，短信页的系统权限菜单只展示短信相关权限。 |
| 通知 | 总开关开启，通知能力及系统通知使用权就绪。读取应用白名单的数量独立于顶部状态。 | 通知使用权 |
| 通话 | 总开关开启，通话记录提供者及 `READ_CALL_LOG` 就绪。 | 读取通话记录 |

## 内建总开关与提供者选择

用户在内建详情页将总开关从关切到开时，宿主先保存本组策略，再为当前档位内已验签且启用的内建操作选择提供者。选择按安装实例内的能力 ID 和版本生效。同键有多个提供者时，这次明确开启可以选回内建实现，即使此前明确选过第三方。只读只选择读取操作。手动或自动开启时也选择本档需要的写操作。

关闭总开关、单独切换档位、系统权限同步和备份恢复沿用现有提供者选择。切档后若新纳入的操作遇到提供者竞争，可按目标档位关闭再开启。其他能力键的选择和第三方插件的独立权限各自生效。选择后的实际就绪状态继续检查本机授权、系统权限和提供者可用性。

策略和提供者选择依次提交，与同一宿主里的显式选择按顺序执行。策略保存失败时保留原提供者选择，顶部总开关的无障碍语义报告「失败」（Failed）。标题下仍显示实际生效状态。开关与档位读取宿主当前策略，过期的页面操作可刷新后重试。策略沿用安装授权存储。提供者选择沿用现有宿主生命周期，在同一进程重新加载插件时保留。新进程按已验证目录重新判定，同键竞争时可通过总开关再次明确选择。

## 通知读取

通知详情用「选择应用」及已选数量显示读取范围，具体应用仅在选择列表中展示。选择器沿用应用目录、搜索和正反选，勾选即时保存。保存基于最新版本应用本次选择涉及的增删，保留其他应用和权限状态的并发更新。若保存失败，原选择器显示「失败」（Failed），勾选和计数仍显示已保存的值。

`kernel.notifications.read` 先检查系统通知使用权和本机读取授权，再将显式请求的包名与独立的读取白名单取交集。未指定包名时读取范围为整份白名单。交集为空或白名单为空时返回成功的空列表，不访问采集源。其他请求级条件在同一范围内继续筛选。授权范围内的记录始终包含通知标题和正文。

设置备份的授权部分导入通知读取白名单和已安装能力的授权模式。导入失败时，仅撤回本次成功写入的白名单和能力策略项。回滚以各次写入返回的提交版本为条件。版本已被更新时，保留当前授权并报告该项未回滚。

共享通知采集器按已授权的读取提供者启用。关闭内建通知能力时暂停它的读取与主动推送，独立启用的第三方通知提供者继续受本机读取白名单和系统授权约束。

## 短信发送

`plugins/sms` 继续声明 `org.openandroidintelligence.sms.send` 并通过 `kernel.sms.send` 调用 Android 发送端口。原生 DSH 的 `plugin.invoke` 和 MCP 的 `android_send_sms` 使用同一个已验证能力及请求 Schema。发送参数为必选的 `recipient`、`text` 和可选的整数 `subscriptionId`。

- 显式传入 `subscriptionId` 时，仅使用该有效且活动的订阅。无效值、不可用或已替换的卡导致派发前拒绝。仅字段缺省时才解析系统默认短信订阅。默认订阅缺失或无效时也拒绝发送。
- Android 绑定实际选中的订阅，并由 `AndroidSmsManagerPort` 路由到同一张卡。手动模式在本机确认前绑定，自动模式在执行前绑定。系统调用前复核该绑定及默认卡选择是否仍然有效，默认卡选择只对缺省请求生效。短信页只提供系统权限入口，双卡选择由远程请求或 Android 系统设置决定。
- 只读模式在进入发送端口前拒绝发送。手动模式在现有本机窗口展示收件人、已绑定的 SIM 订阅号和完整可滚动正文，一次确认只批准本次请求。缺省订阅时，订阅号取自本次请求已绑定的系统默认短信卡。等待确认期间变更本机授权，原确认失效。自动模式在策略与权限就绪时免逐次确认。两种发送模式均校验实际调用身份、任务会话、本机授权代次、`SEND_SMS`、`READ_PHONE_STATE`、适用的后台授权和系统副作用栅栏。
- 每个请求最多进入一次系统发送。持久消费派发权后，应用在安装授权锁内复核原授权版本并提交 Android 发送调用。授权切换先提交时，旧请求以未执行结束。发送结果以锁外收到的真实系统分段回调为准。系统提交后切档时，仍向原请求的有效连接交付已确认的分段统计。已派发后缺少完整回执、取消或中断且无法证明结果时保留 `outcome_unknown`，用原请求 ID 查回执。

Agent 可按需读取收件箱短信，使用请求级筛选。读取结果和授权推送始终包含正文。

## 主动推送

通知和短信主动推送共用配置组件。

- 通知和短信各有独立的主动推送开关，默认关闭。开关读取加密账本的真实设置。加载期间在原位置显示进度，账本不可读时显示「不可用」。后台维护确认账本失效时，已打开的页面也立即收起编辑控件。关闭时隐藏筛选配置和目标区，保留已选配置。
- 通知推送使用自身的应用白名单，页面只显示选择入口与数量。不选应用时不采集推送事件。应用命中且标题或正文命中任一关键词时推送，匹配忽略大小写。关键词列表为空时推送已选应用的全部通知。
- 推送设置保存失败时，原设置区显示「失败」（Failed）。通知应用勾选失败时，提示显示在原应用选择器中，勾选和计数仍显示已保存的值。设置写入遇到 I/O 故障时，只有重新验证磁盘仍保存着完整原账本，当前运行时才允许查看原配置和再次保存。推送暂停到配置实际保存成功。提交结果不明、外部写入冲突或派发账本写入失败时，当前运行时继续封闭敏感操作。
- 短信推送在「全部」「关键词」「电话号码」中单选。「全部」隐藏输入区，其他模式仅显示对应标签输入区。显式选择关键词或电话号码且列表为空时无匹配。
- 关键词与电话号码共用单行输入框和「添加」操作。一次添加一条，去除首尾空白、忽略空白输入并去重。标签可单条删除。
- 通知和短信事件始终包含正文。能力总开关关闭时暂停相应采集、投递和取件，已配置的筛选和目标仍保留。开启后仍按真实系统权限、配置授权代次及精确目标校验。

### 推送目标

- 目标区初始显示活动 Remote 账号下已知的 Host 和已保存目标。展开 Host 请求其 Agent，展开 Agent 请求其工作区，展开工作区请求其会话。发现和投递均保持工作台当前 Host、Agent、工作区和会话选择，进页时只使用已有目录及保存的选项。迟到结果仍须匹配触发请求的账号和层级。
- 复用侧边会话列表的卡片和原地展开动效。Host、Agent、工作区和会话只显示可读名称，离线目标保留已保存名称与选中状态，使用简短状态点或「离线」标记。
- 手机断网时已展开分支标为离线，已选目标仍可移除。新增目标前核对当前账号、网络与 Host 状态。恢复网络后重新核对已展开分支。
- 每类推送可以同时选择多个 Host 的多个 Agent。每个 Host 下的同一个 Agent 最多选一个会话，选择另一个会话即替换该 Agent 的选中项。配置层按稳定身份校验该约束。
- 每次投递精确寻址已选会话。离线保留原配置及仍有资格的待确认投递，回到相同可信目标才恢复投递。已排队内容绑定原目标，配置变更、撤销或身份不符按现有授权规则处理。
- `prepared` 持久化原投递标识，写入 `dispatched` 后才可提交会话引用。进程在派发记录生效前中断、本机 RPC 证实引用未发帧，或 Codex 在 `thread/resume` 准备阶段断线或耗尽投递时限时，恢复后以同一标识重新核验授权和目标并尝试。ACP Host 明确拒绝被占用的会话时，等释放后沿用原标识。提交引用后结果未知时只核对原回执，直到原确认或到期。ACP 固定上游提供最多 100 条的工作区会话目录，超出该窗口的已选会话保留原配置和待投递记录，在到期前继续等待可核验的目录结果。
- 固定版 Remote Server 为每个 Client 设备保留一条数据链路。手机首次展开在线 Host 时，在当前账号下以 Virtual Host 的有效设备票据通过 `register-owned-role` 登记推送专用 Client。已有有效 Virtual Host 的用户可沿用当前登录。专用 Client 顺序访问多个 Host，每次查目录或投递后释放连接。Host 须达到固定上游的多 Client 版本门槛 `0.2.15`。目录请求失败在对应分支显示「不可用」。
- 发送连接请求前，专用 Client 在控制握手完成后再次核验 Host 在线版本和公钥。固定版服务端的连接请求只携带 Host 标识和传输方式。Host 在最后一次核验后降级重连时，要彻底防止替换其他 Client，仍需要服务端在受理连接时原子校验版本。
- 推送 Client 使用普通 Remote Client 的账号权限，独立密钥、设备访问与续期票据、Host 公钥绑定以及账号代次受本机加密凭据仓保护。账号级登录票据只用于现有登录登记流程。退出或切换账号停止在途推送，并原子清除专用 Client 的本机票据和 Host 公钥绑定。安装密钥加密保留，供同账号下次登记同一个设备。账号设备列表仍可查看或撤销该设备；服务端撤销该设备后，使用同一设备 ID 的连接与续期失败，原目标和队列继续绑定原身份。
- Android 保存稳定身份、显示名称及加密队列。投递到 Agent 会话的 prompt 仅含事件引用。首次取件须在手机本机把实际认证的来访 Client 绑定到完整会话目标，同一主体读取后按精确事件和摘要 ACK。ACK 与正文清理原子提交，重复 ACK 只返回原元数据。详见 [取件与 ACK 契约](../contracts/oai-control-rpc-v1.md#2-唯一请求格式与操作映射)。

## 退役范围

- 屏幕读取、截图、控制合并为一个入口，截图保留为底层观察能力。屏幕详情撤下独立停止请求卡片，本机紧急停用继续执行其安全职责。
- 短信定时设置、状态查询、取消、短信专用调度路径、后台任务开关和本机持久被动查询范围退役。插件能力目录和远程调用白名单只提供现行短信查询与发送能力。通用调度基础设施保留其仍被使用的部分。
- 旧通知 Gateway 投递通道、对应开关和调试状态退役。通知详情以顶部总开关控制能力，底部提供唯一的系统通知使用权入口。
- 短信和通知正文开关及其持久化、备份字段退役。运行时只使用新版能力策略。新版主动推送格式切换到独立的安装级账本和 Android Keystore 密钥。旧文件保留原状，无需迁移。无法验证的新版账本继续阻止采集、投递及配置写入。

## 文案审阅

| 位置 | 简体中文 | English |
| --- | --- | --- |
| 一级页 | 设备能力与授权／屏幕／短信／通知／通话 | Device capabilities and permissions / Screen / SMS / Notifications / Calls |
| 一级页开关状态 | 已开启／已关闭 | Enabled / Off |
| 一级页下方沿用的入口 | 更多／插件管理／管理插件 | More / Plugin management / Manage plugins |
| 详情页生效状态 | 已开启／未开启 | Enabled / Not enabled |
| 授权模式 | 只读／手动／自动 | Read-only / Manual / Automatic |
| 模式简述 | 只允许读取。／操作前需要确认。／在权限就绪时自动执行。 | Reading only. / Confirm before each operation. / Run automatically when permissions are ready. |
| 通知读取范围 | 通知读取范围／选择应用／已选择 N 个应用 | Notification reading scope / Select apps / N apps selected |
| 应用列表 | 搜索应用名称或包名／取消全选／全选／反选／没有匹配的应用／不可用／关闭／重试 | Search by app name or package / Deselect all / Select all / Invert selection / No matching apps / Unavailable / Close / Retry |
| 主动推送 | 通知主动推送／短信主动推送 | Notification proactive delivery / SMS proactive delivery |
| 主动推送设置不可读 | 不可用 | Unavailable |
| 通知读取或主动推送保存失败 | 失败 | Failed |
| 筛选选项与操作 | 全部／关键词／电话号码／添加／移除〈标签〉 | All / Keywords / Phone numbers / Add / Remove ‹tag› |
| 目标树 | 推送目标／离线／不可用 | Delivery targets / Offline / Unavailable |
| 目标树无名称时 | 未命名主机／未命名 Agent／未命名工作区 | Unnamed host / Unnamed agent / Unnamed workspace |
| Android 系统权限 | 无障碍服务／读取短信／发送短信／读取电话状态／通知使用权／读取通话记录 | Accessibility service / Read SMS / Send SMS / Read phone state / Notification access / Read call history |
| 系统权限状态与动作 | 已就绪／未开启／申请系统权限／打开系统设置 | Ready / Not enabled / Request system permission / Open system settings |
| 通用详情标题 | 读取屏幕内容<br>获取屏幕截图<br>屏幕控制<br>读取通知<br>读取短信<br>发送短信<br>读取通话记录<br>权限与能力设置 | Read screen content<br>Capture a screenshot<br>Screen control<br>Read notifications<br>Read SMS<br>Send SMS<br>Read call history<br>Permissions and capabilities |
| 通用详情重名区分 | 〈名称〉 · 〈清单序号〉 | ‹Name› · ‹manifest index› |
| 通用详情区块 | 能力<br>运行状态<br>Android 系统权限<br>后台任务 | Capability<br>Runtime status<br>Android system permissions<br>Background jobs |
| 通用详情能力开关 | %1$s总开关<br>能力已开启，按下方模式处理请求<br>能力已关闭，授权模式仍会保留 | %1$s switch<br>This capability is on. Requests follow the mode below.<br>This capability is off. Its authorization mode is kept. |
| 通用详情授权模式 | 每次手动<br>允许只读<br>自动允许 | Confirm every time<br>Allow read-only access<br>Allow automatically |
| 通用详情模式说明 | 每次请求需手动确认，可选择临时允许。<br>已授权范围内的读取自动执行；发送、修改和控制仍需确认。<br>在本机允许范围内自动执行，仍须满足系统权限和必要的安全确认。 | Confirm each request manually. You can allow it temporarily.<br>Reads within the authorized scope run automatically. Sending, modifying and controlling still require confirmation.<br>Requests within the scope allowed on this phone run automatically. System permissions and required safety confirmations still apply. |
| 通用详情本机授权提示 | 此能力仅提供读取；「允许只读」和「自动允许」不会产生额外权限差异。<br>设置保存在本地。系统权限与确认提示仍需单独允许。 | This capability only reads data. Allowing reads and allowing requests automatically grant the same access.<br>Settings are saved on this phone. System permissions and confirmation prompts still require separate approval. |
| 通用详情不可编辑时 | 插件运行环境未连接，暂时无法读取或修改本机设置。<br>看不到这项能力的提供者。请确认对应插件仍然安装并启用。<br>管理插件 | The plugin runtime is disconnected. Local settings cannot be read or changed right now.<br>No provider was found for this capability. Check that its plugin is installed and enabled.<br>Manage plugins |
| 通用详情提供者选择 | 使用此插件提供这项能力<br>未能选择此提供者，请检查插件状态后重试。<br>本机授权设置未能保存，请检查存储后重试。 | Use this plugin for this capability<br>Could not select this provider. Check the plugin status and try again.<br>Could not save local authorization settings. Check device storage and try again. |
| 通用详情后台任务 | 允许后台任务<br>允许后台任务开关<br>定时与后台操作需要这项单独许可；普通查询不需要。它与上方能力开关、系统权限分别生效。<br>后台任务许可未能保存，请稍后重试。 | Allow background jobs<br>Allow background jobs switch<br>Scheduled and background operations need this separate permission. Ordinary queries do not. The capability switch and system permissions apply independently.<br>Could not save background job permission. Try again later. |
| 通用详情系统权限操作 | 申请系统权限<br>打开应用权限设置<br>发起屏幕共享授权<br>打开系统设置 | Request system permission<br>Open app permissions<br>Request screen sharing permission<br>Open system settings |
| 通用详情系统权限状态 | 系统权限或服务已就绪<br>权限尚未授予<br>权限被拒绝<br>需在系统设置中开启<br>需要屏幕共享授权<br>服务已开启但当前未连接，请回到无障碍设置确认服务显示「已连接」 | System permission or service is ready<br>Permission not granted<br>Permission denied<br>Enable in system settings<br>Screen sharing permission required<br>The service is enabled but disconnected. Check that it shows as connected in accessibility settings. |
| 通用详情系统权限结果 | 系统权限已授予；本机能力设置保持原样。<br>系统权限未授予；本机能力设置保持原样，可在应用权限设置中检查。 | System permission was granted. Local capability settings stayed the same.<br>System permission was not granted. Local capability settings stayed the same. You can check app permissions in settings. |
| 通用详情本机运行状态 | 插件未启用<br>未获手机授权<br>系统权限或服务未就绪<br>尚未选择提供者<br>手机服务未就绪<br>暂不可用 | Plugin is disabled<br>Not authorized on this phone<br>System permission or service is not ready<br>No provider selected<br>Phone service is not ready<br>Currently unavailable |
| 通用详情状态格式 | Core 同步：%1$s<br>%1$s；%2$s | Core sync: %1$s<br>%1$s · %2$s |
| 通用详情 Core 同步状态 | 服务端报告已就绪；本机权限与数据范围仍单独检查<br>服务端仍使用旧账号能力策略，请升级 OAI Core<br>服务端尚不支持 Android 统一授权，请升级 OAI Core；当前设备能力不可用<br>Android 未安装对应插件<br>Android 插件未启用<br>本机能力尚未开启或需要重新同步<br>需要 Android 系统权限<br>本机采集器或监听服务未就绪<br>正在同步本机能力设置，尚未确认服务端状态<br>正在重试同步，尚未确认当前能力状态<br>设备能力同步失败，正在重试<br>Android 版本未提供详细授权状态<br>Gateway 未提供能力状态；请检查连接与 OAI Core 版本<br>等待同步当前设备能力状态 | The server reports ready. Local permissions and data scope are still checked separately.<br>The server still uses the old account capability policy. Update OAI Core.<br>The server does not support unified Android authorization. Update OAI Core to use device capabilities.<br>The plugin is not installed on Android.<br>The Android plugin is disabled.<br>The capability is off on this phone or needs to sync again.<br>Android system permission is required.<br>The local collector or listener service is not ready.<br>Syncing local capability settings. Server status has not been confirmed.<br>Retrying sync. The current capability status has not been confirmed.<br>Device capability sync failed. Retrying.<br>This Android version does not provide detailed authorization status.<br>The gateway did not report capability status. Check the connection and the OAI Core version.<br>Waiting to sync the current capability status. |
| 通用详情授权同步原因 | 本机设置已变化，正在同步最新设置<br>连接已变化，等待当前连接重新同步<br>状态已更新，正在重新读取<br>网络暂不可用，连接恢复后自动重试<br>无法读取本机授权设置，请检查存储或升级应用后重试<br>状态校验未通过，请检查 OAI Core 版本 | Local settings changed. The latest settings are syncing.<br>The connection changed. Waiting to sync on the current connection.<br>The status changed. Reading it again.<br>The network is unavailable. Sync will retry when the connection returns.<br>Could not read local authorization settings. Check storage or update the app and try again.<br>Status verification failed. Check the OAI Core version. |
| 通用详情阻塞恢复提示 | 尚未申请授权，可在本页的系统权限中申请<br>上次授权被系统拒绝，请重新发起一次授权<br>系统暂时限速，稍等片刻重试即可<br>该能力已关闭，开启对应开关即可恢复<br>安装或启用对应插件即可恢复<br>请在本页选择由哪个插件提供这项能力<br>当前设备或系统版本不支持这项能力 | Permission has not been requested. Request it under system permissions on this page.<br>The system denied the last request. Request permission again.<br>The system temporarily limited requests. Wait a moment and try again.<br>This capability is off. Turn on its switch to use it again.<br>Install or enable the plugin to use the capability again.<br>Select the plugin that provides this capability on this page.<br>This device or Android version does not support the capability. |
| 通用详情临时授权 | 生效中的临时授权<br>撤销<br>撤销全部<br>撤销这些临时授权<br>撤销后，相应请求需要重新确认；长期能力设置和 Android 系统权限不变。 | Active temporary approvals<br>Revoke<br>Revoke all<br>Revoke these temporary approvals<br>After revocation, matching requests need confirmation again. Long-term capability settings and Android system permissions stay the same. |
| 通用详情临时授权单项 | 读取<br>修改<br>控制<br>单次请求<br>相同参数请求<br>%1$s · %2$s<br>剩余约 %1$d 秒 | Read<br>Modify<br>Control<br>One request<br>Requests with the same parameters<br>%1$s · %2$s<br>About %1$d s remaining |
| 通用详情权限名称 | 短信读取<br>短信发送<br>短信 SIM 卡核验<br>通话记录读取<br>通知使用权<br>无障碍服务<br>屏幕共享（备用）<br>屏幕共享 | Read SMS<br>Send SMS<br>Verify the SMS SIM card<br>Read call history<br>Notification access<br>Accessibility service<br>Screen sharing (fallback)<br>Screen sharing |
| 通用详情权限用途 | 读取本机短信内容供助手查询。不授权时短信能力不可用，其他功能不受影响。<br>通过用户明确授权的 SIM 卡发送短信。不授权时短信发送不可用，其他功能不受影响。<br>核验本次短信明确选择的 SIM 卡在确认前后保持一致，避免使用默认卡或已更换的卡发送。<br>读取本机通话记录供助手查询。不授权时通话记录能力不可用。<br>读取新到通知的内容供助手处理。需要先在系统「通知使用权」里允许本应用。<br>读取屏幕内容、执行点按等操作，并在开启后按需截取屏幕画面。必须在系统无障碍设置里开启本应用的服务。<br>读取屏幕内容并执行点按等操作。必须在系统无障碍设置里开启本应用的服务。<br>仅当无障碍截图不可用、且你明确同意时才需要。每次屏幕共享会话都要单独确认。<br>当前系统不支持无障碍截图，只能通过系统屏幕共享授权截图。每次会话都要单独确认。 | Lets your assistant read SMS messages on this phone. Without this permission, SMS reading is unavailable and other features still work.<br>Sends SMS using a SIM card you authorize. Without this permission, SMS sending is unavailable and other features still work.<br>Checks that the selected SIM card is the same before and after confirmation, so the request does not use the default or a replaced card.<br>Lets your assistant read the call history on this phone. Without this permission, call history is unavailable.<br>Lets your assistant read new notifications. First grant this app notification access in system settings.<br>Reads screen content, performs actions such as taps and captures the screen when enabled. Turn on this app’s service in accessibility settings.<br>Reads screen content and performs actions such as taps. Turn on this app’s service in accessibility settings.<br>Only needed when accessibility screenshots are unavailable and you explicitly agree. Confirm each screen sharing session.<br>This system cannot take accessibility screenshots. Capture requires system screen sharing permission. Confirm each session. |
| 通用详情权限恢复指引 | 通知使用权已开启但监听服务尚未连接，请回到通知使用权设置确认已开启<br>无法自动打开无障碍设置。请手动进入：系统设置 → 无障碍 → 已下载的服务 / 已安装的应用 → 找到本应用 → 开启，并确认服务显示「已连接」。<br>无法自动打开通知使用权设置。请手动进入：系统设置 → 通知 → 通知使用权（或「设备和应用通知」→ 特殊访问权限）→ 找到本应用 → 允许。<br>屏幕共享需要一次系统授权。请在应用内重新点击「屏幕共享」发起；若系统未提供录屏服务，无障碍截图仍是可用路径。<br>无法自动申请该权限。请手动进入：系统设置 → 应用 → 本应用 → 权限 → 允许%1$s。 | Notification access is on, but the listener is disconnected. Check that notification access is enabled in system settings.<br>Could not open accessibility settings. In system settings, go to Accessibility → Downloaded services or Installed apps → this app. Turn on the service and check that it shows as connected.<br>Could not open notification access settings. In system settings, go to Notifications → Notification access, or Device and app notifications → Special access. Allow notification access for this app.<br>Screen sharing needs system approval. Tap Screen sharing in the app to request it again. If the system has no screen recording service, accessibility screenshots can still be used.<br>Could not request this permission. In system settings, go to Apps → this app → Permissions and allow %1$s. |
| 备份恢复预览中的通知项目 | 通知读取范围（N 个应用） | Notification reading scope (N apps) |
| 设置备份导出超过文件上限 | 导出失败：备份文件超过 %1$s MiB。 | Export failed: The backup file exceeds %1$s MiB. |
| 手动发送确认 | 确认发送短信／收件人／SIM 订阅号／正文 | Confirm SMS / Recipient / SIM subscription ID / Message |
| 首次授权取件 | 授权此设备读取这个目标的推送／来访设备指纹／主机指纹／主机／Agent／工作区／会话／未命名 | Allow this device to read deliveries for this target / Recipient fingerprint / Host fingerprint / Host / Agent / Workspace / Session / Unnamed |

文案审阅包括上表及资源中的完整标点和占位符。设置页见 [简体中文](../../apps/android/ui-resources/src/main/res/values/strings_capabilities.xml) 与 [English](../../apps/android/ui-resources/src/main/res/values-en/strings_capabilities.xml)。通用详情见 [简体中文](../../apps/android/ui-resources/src/main/res/values/strings_capability_detail.xml) 与 [English](../../apps/android/ui-resources/src/main/res/values-en/strings_capability_detail.xml)，复用的权限文案见 [简体中文](../../apps/android/ui-resources/src/main/res/values/strings_permissions.xml) 与 [English](../../apps/android/ui-resources/src/main/res/values-en/strings_permissions.xml)。本机确认见 [简体中文](../../apps/android/screen-control/src/main/res/values/strings_remote_phone.xml) 与 [English](../../apps/android/screen-control/src/main/res/values-en/strings_remote_phone.xml)。

## 验收

### 真机录屏回归

1. 从一级页逐一进入四页。检查标题栏只留返回和标题，能力首行、授权折叠卡和底部权限同属圆角菜单。逐页检查运行与权限的红绿状态和内容顺序。
2. 从折叠卡片两侧点击，比较展开前后宽度、按压裁切和下方权限的位移。校验屏幕三档与通话、通知的只读选项。减少动态效果开启时验证即时切换。
3. 在存在旧格式加密文件的安装上升级，核对推送开关可编辑及旧文件保持原状。分别开启和关闭 SMS 与通知推送，验证标签、两套通知应用选择和目录展开。在同账号的多个 Agent 分别选会话，再检查离线名称和重连后选中状态。
4. 清理系统测试权限状态后点击四项运行时权限，覆盖首次原生弹窗、按返回取消后可重试、拒绝后可重试、永久拒绝后设置回退，以及引导与详情双向读取已确认的不可重试状态。验证屏幕和通知的专属设置入口。授权后检查权限行和顶部状态刷新，核对短信手动档的权限行。

### 全链路回归


以下为实施后的验收条件。

- Compose 验证一级四项入口、开关状态、四页骨架顺序、模式折叠和即时选择。覆盖系统权限未就绪的红色状态、短信只读缺少发送权限时仍生效、通知空读取白名单时仍可显示绿色状态。
- 验证屏幕和短信的开关及模式矩阵、实际系统权限映射、短信 Schema 和两条远程入口。覆盖指定有效卡、指定失效卡（默认卡可用）、缺省使用有效默认卡、无有效默认卡，以及调用前权限撤销和订阅变更。核对手动与自动模式共用派发栅栏。回执未知时用原 ID 查询，并核对系统发送计数。
- 验证两个通知白名单独立、应用与关键词交集、正文载荷、短信筛选互斥、标签增删去重、关闭隐藏及保留配置。用多个 Host 和 Agent 覆盖分级请求、每 Agent 单会话、工作台选择不变、离线身份与名称保留、旧队列不改投，以及精确取件和 ACK。
- 在持久派发写入的前后中断并重启，核对原投递标识和发帧次数。覆盖发帧前连接关闭、传输背压、帧送达后断开、再次尝试前权限撤销，以及结果未知时等待原回执。
- 通过 `kernel.notifications.read` 原语验证权限拒绝优先、混合包名只返回白名单内记录、空交集不访问采集源。覆盖勾选时权限同步及白名单并发更新、保存失败反馈，以及导入写入前并发撤权、成功提交后的回滚与版本冲突。
- 受影响的 Gradle、Rust、MCP、代码规范及 PR CI 记录实际结果。真实双卡设备分别验证指定卡、系统默认卡、系统权限和回执，与自动化、模拟器和 APK 构建证据分开记录。
