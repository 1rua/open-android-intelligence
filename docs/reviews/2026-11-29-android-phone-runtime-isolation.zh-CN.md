# 安卓虚拟主机断连与会话目录负载

2026 年 11 月 29 日，Note20 Ultra 在签名 APK `14081`（`ae3a2254`）上复现。同步收集了 ADB 日志、窗口状态以及 Perfetto 调度和调用栈。保持 LAN 连接前后的对照使用相同客户端、手机和能力参数。

- 固定上游 `ds-harness-remote@ea1c0925` 在单次临时调用返回后关闭连接。`session/prompt` 在手机受理时返回。临时短信和读树从开始处理到 `REMOTE_CONNECTION_CLOSED` 分别为 38 和 36 毫秒。单独创建会话返回有效 ID，随后临时隧道关闭。持续 LAN 连接上，创建会话和四项读取完成，四项均没有 `approval/asked`。
- 手机进程 PID 保持一致。临时读树的执行胶囊在对端关闭后 4 毫秒挂载，约 26 毫秒后卸载。持续连接创建会话的 53/73 个应用 CPU 采样及短信查询的 127/199 个采样位于会话目录生成。目录为每个任务复制并扫描账本，在扫描时反复计算主体摘要。
- 短测电池温度从 34.3°C 到 34.4°C。修复后须分别验证主动客户端连续在线、手动确认窗及持续调用的温度和帧时间。原始日志及轨迹留在本地，仅公开耗时、栈归属和脱敏回执。

工作跟踪见 Issue #262，关联 #258、#259。

## 独立子 Agent 真机复测

同日，Note20 Ultra 运行签名 APK `14131`（`4861a9bc`）。各子 Agent 通过 DSH 原生 LAN 或真实 MCP 桥调用该手机的 Virtual Host。短信与通话各返回一条，通知返回空数组。语义树长回执的 38,839 字节与摘要校验一致。受控条件下，原生和 MCP 均从手机下载并核验了含 5 个标号的 279,212 字节 WebP。恢复侧屏面板后，系统截图的遮蔽条件仍有限制。

MCP 真实回执与界面复读确认了启动、点按、长按、拖动、输入和 Home。输入只修改临时草稿，事后取消。语义滚动对照中，应用列表与右上角胶囊相交，已经本机批准的请求返回 `SCREEN_LOCAL_UI_PROTECTED/not_started`。语义滚动的保护例外只匹配当前唯一活动、有焦点且身份核实的应用窗。Android 节点解析后再核对包名和窗口 ID，系统派发前重查前台。见 [滚动入口](../../apps/android/screen-control/src/main/kotlin/com/openandroidintelligence/screen/AndroidScreenBackend.kt) 和 [系统派发](../../apps/android/screen-control/src/main/kotlin/com/openandroidintelligence/screen/AndroidAccessibilityRuntime.kt)。

短信定时读取已核对真实创建、运行前取消和同一 `jobId` 回读。另一个作业按计划触发后返回 `succeeded`，测试过滤条件下为零条。手机报告 `SEND_SMS_REQUIRED`。发送前仍需要系统权限、指定测试号码及本机确认。分项回执保留在 Issue #262 与 PR #263，截图及敏感正文留在本机。

`14161`（`3bd1fa8f`）在 Note20 Ultra 上覆写安装后，临时隐藏状态栏网速的对照中，语义滚动耗时 4.932 秒，坐标滑动耗时 8.348 秒。两次均经本机批准，返回 `completed/succeeded`、`performed:true`，新快照确认可见应用项发生变化。恢复网速显示后，连续五次读取的前台应用节点和窗口组成一致。变化涉及网速数值、时钟和状态栏图标的位置。修复为已核实的前台动作绑定本机快照证明，并复核完整前台树、窗口、焦点、锁屏和许可。状态栏自身及跨窗口坐标仍走完整快照门禁。见 [快照判定](../../apps/android/screen-control/src/main/kotlin/com/openandroidintelligence/screen/AndroidScreenBackend.kt)。

### 网速显示开启时的双链路复测

签名 APK `14181`（`e62ccdac`）在保留网速显示的 Note20 Ultra 上通过双链路验收。Terra 子 Agent 通过真实 DSH 原生 LAN 会话和 Stdio MCP 分别发送请求。滚动与滑动均经手机本机批准，返回 `completed/succeeded`、`performed:true`，另一次真实读树确认在同一前台列表中可见应用项发生了变化。

| 能力 | DSH 原生 | Stdio MCP |
| --- | ---: | ---: |
| 创建独立任务 | 394 ms | 已基于显式任务发送并匹配回执 |
| 语义滚动 | 4,057 ms | 7,217 ms |
| 坐标滑动 | 5,808 ms | 8,142 ms |

同包通过 MCP 重测 `phone.capabilities`、短信、通知与通话记录查询，耗时依次为 907、965、1,534、975 ms。三项查询分别返回 1、0、1 条，均匹配原请求。手机仍报告短信发送缺少系统 `SEND_SMS` 权限。

### 拖动续段与前后台权限

签名 APK `14191`（`14a0e8ec`）在 Note20 Ultra 保持网速显示时完成两段拖动。DSH 原生与 Stdio MCP 分别耗时 5,995 和 8,351 ms。动作均返回 `completed/succeeded` 和 `performed:true`，真实读树再次确认列表变化。在同一提交上，屏幕模块 185 项测试通过，远端 CI 通过。

同包的前后台对照中，客户端在前台时短信、通知和通话记录均成功并可回读持久回执。在其他应用处于前台时，短信仍在其后台授权范围内，通知和通话被内核拒绝。旧链路先记录派发，导致两项请求误显示 `CAPABILITY_DENIED/outcome_unknown`。修复在派发之前复核插件的后台权限，前台查询完成后的正文仍按当前授权交付。见 [手机远程能力入口](../../apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/plugins/RemotePhoneControlComposition.kt) 和 [插件授权检查](../../apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/plugins/ProductionPluginHost.kt)。

### 短信定时读取遇到插件并发限制

签名 APK `14201`（`63988ca0`）到期运行一个真实的短信定时读取任务，`job-status` 同时读取该任务。手机日志记录状态查询等待调度锁 579 ms，最终回执为 `outcome_unknown`。原构建没有记录调度异常分类。回归测试固定了同一短信插件执行名额被占用的顺序，基准版在插件调用前已写入执行标记，随后把并发拒绝记为结果未知。

内核现在用专用异常区分尚未进入插件执行的并发拒绝。调度器收到该异常时保留原任务及其有效期，由 Android 退避重排。已开始的任务仍保持原有的结果未知与不重放语义。见 [插件执行入口](../../apps/android/platform-kernel/src/main/kotlin/com/openandroidintelligence/kernel/PluginKernel.kt) 和 [定时任务](../../apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/plugins/PluginJobScheduler.kt)。

### 系统抢占与插件派发回执复核

11 月 30 日复核了 JobScheduler 抢占与插件入场的竞态。身份复核期间的线程中断会让未开始的原定时任务继续由系统重排。仅有内核提供同一调用尚未启动的证据时，调度器才可恢复这次执行标记。进程重启只看到执行标记时仍保留未知结果。远程插件获得执行名额后才写入派发记录，落盘后再次检查临时批准和提供者修订。名额已满返回 `PLUGIN_BUDGET_EXCEEDED/not_started`。短信发送继续使用系统发送前的一次性账本入口。

Note20 的通知主动推送页面显示已开启，并且已有两个接收目标。该次仅查看本机设置。验收推送需要一个单独授权的测试接收目标。
