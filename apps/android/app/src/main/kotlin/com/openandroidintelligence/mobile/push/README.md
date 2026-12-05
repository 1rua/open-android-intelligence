# 安装实例主动推送接口

此目录拥有独立的短信/通知推送策略、加密队列、逐端消费确认，以及持久化的本机撤回工作。生产 Application、连接、JobScheduler 和系统事件装配由应用 composition 持有。

## 可直接接线的入口

```kotlin
runtime.onWorkAvailable = coordinator::kick
runtime.onRevocationAvailable = {
    scope.launch { coordinator.runCycle() }
    coordinator.kick()
}
```

一个有合法登录连接的有界任务应当按授权采集，再处理撤回批次和待确认投递：

```kotlin
for (batch in runtime.pendingRevocations()) {
    transport.revoke(batch)
    runtime.acknowledgeRevocation(batch)
}
```

异常时保留批次，由系统任务重试；不得在 `finally` 中确认，不得因没有待发正文就提前退出。全部退出时不发网络请求，保留清理元数据和有效正文。重新登录后核验合法连接，再执行对应的采集、清理和投递。

`PushRevocation(endpoint, eventIds)` 每批最多 128 个事件 ID。`RemotePushTransport.revoke(batch)` 按完整 Remote 端点和精确事件 ID 清理本机回执。

## 持久化与确认

- `configure()` 同一次 AES-GCM 文件提交中删除不再允许的正文、记录对应端点和事件 ID；提交成功后才取消真实发送 Job，锁外通知 `onRevocationAvailable`。
- 撤回元数据不含短信、通知正文，不因退出、队列为空或进程重启丢弃。
- `pendingRevocations()` 返回独立的有界批次；接收批次之后新增的撤回 ID 不会被旧批次确认清除。
- `acknowledgeRevocation(batch)` 只删除该稳定端点、该批事件 ID，重复确认返回 `false`。
- 新事件入队预留收据及撤回元数据空间。清理元数据有独立硬上限，不依赖用户设置的正文容量。
- 加密状态 v7 接受完整 Remote 目标，沿用 v7 已保存的 Remote 字节布局，保留原事件、正文、投递编号、收件绑定、短信游标和到期时间。格式或目标无效时拒绝打开并保留原密文。
- 本地损坏、写失败和并发写入冲突停止出站，不生成替换密钥解读已有数据。

## Remote取件与消费

生产继续使用同一安装的 `device-push-v1` 文件及 `oai_device_push_v1` key alias；不能新建空Remote库。
Remote目标保存完整账号epoch、手机Client/pin、目标Host/pin、手机Virtual Host/pin、backend/workspace/session。
账号代次、两端身份和会话路径共同限定原投递目标。

当前精确会话只接收非秘密delivery引用，普通prompt不包含token或正文。首次MCP取件由本机可信确认
展示认证来访设备与完整目标，批准后持久绑定target→principal；同账号和公开引用本身不授权，
也不将手机主动Client误当桌面来访Client。后续自动取件仍受本机独立推送范围、系统权限及急停约束。
配置、账号或身份变化撤销旧绑定；正常手动切换只改变可用性，保留原队列且不改投。

只有同一已读取主体的精确事件ACK推进CONSUMED；读取、prompt受理及turn结束均不消费。
ACK 清理与回执更新原子提交，缓冲历史与结果交付时重新复核授权。

每次提交会话引用前，账本先以 `prepared` 保存投递编号，再写入 `dispatched`，然后才调用发送端。重启后 `prepared` 使用同一编号继续。实际本机 RPC 明确未发帧时，记录 `not_sent`，包括写帧前通道关闭与并发背压。受支持的 ACP Host 明确报告会话被占用时也沿用原编号。`dispatched`、`outcome_unknown` 和 `accepted` 后续只核对原回执，由 ACK 或原到期时间收尾。重试逐次核验账号、精确目标和本机许可。


本机收件绑定采用两阶段持久提交：候选`pending`不授信，保存候选后复核原认证连接和本机授权代次；
随后与本机撤销/配置/账号变更同锁串行的`active`加密提交，是批准生效点。候选后崩溃、写失败或
复核失败，重启仍拒绝取件并允许重新本机确认，不依赖后续回滚写入恢复安全。成功提交的许可可在
正常重启后保留；提交后的外部断连由每次访问的当前连接检查拒绝，不宣称与网络断连跨系统原子。
短信与通知分别允许32个目标，持久收件绑定按合法并集最多64个读取和写入，不缩小用户配置。

## 范围选择与实际过滤

通知复用原已安装应用选择器，支持搜索、正选、反选、草稿取消与保存，不设256个或其他自行指定的应用数量上限，空应用集合表示不推送任何通知；不可见或卸载的已选项保留至用户主动移除。选择器不修改被动通知策略。

短信范围为 `ALL`、`KEYWORDS` 或 `PHONE_NUMBERS`，新配置默认为全部，主动推送总开关仍默认关闭。关键词按正文做不区分大小写的字面子串匹配，多个条件取任一匹配；电话号码使用精确匹配以保持历史限制，关键词或号码模式条件为空时不放行。关键词在本机判定。获准入队的短信始终包含原正文。

采集入口、入队与每次交付/重投均复核当前范围。加密队列仅为关键词匹配保存本机证明，该证明仅留在本机。范围变化后无法证明符合新条件的旧事件须撤回。未匹配行可推进扫描游标，防止范围之外的短信卡住后续合法事件。

`configure(configuration, expectedConfiguration)` 在同一把锁下校验编辑时配置与当前配置一致；冲突不覆盖新配置，界面保留草稿并显示重载提示。账号登录、系统权限、端点白名单和被动查询策略各自独立。

## 端点可用性与用户选择

认证目录用于核对原目标。Host 离线、不可达或身份变化时保留设置及有效队列。原可信身份恢复后重新核验目标，再按账本状态投递或查询回执。用户选择新会话时，原队列仍绑定原目标，本机撤销、ACK 或到期分别执行清理。

## 通知登录门槛

生产 composition 必须显式安装 `NotificationCollectionAccess.install(isLoggedIn)`。该对象默认拒绝；回调应实时读取本机是否还有合法登录、通知能力是否启用，以及是否处于紧急停止状态。它不代替被动查询的数据范围，也不授予主动推送许可。

- 被动 `NotificationListenerSession.posted()` 接收延迟提取函数，登录门槛不成立时不会读取标题或正文。
- `onListenerConnected` 和 `captureActive()` 在系统快照读取前检查；被动快照逐条提取正文后再次检查，交付前再检查。
- 退出或门槛查询失败时，被动内存快照清空；已经进入安装实例加密队列的有效推送数据保留。
- 主动推送继续使用独立的 observer/runtime 范围和登录核验，不取决于被动 MANUAL 批准。
- 使用普通 Application 的通知 HTTP 测试也要显式安装测试登录回调，并在结束时恢复默认拒绝。

## 验证与边界

推送使用独立 Remote 连接与手机接收确认，不再依赖旧 Core `/v2/push`。
PR 的 `push-notifications` 分组覆盖 `RemotePushTransportTest`、`RemotePushAcpDeliveryTest`、
`RemotePushRecipientAuthorizationTest` 与持久队列测试。同步切点读取实际加密持久化结果，帧测试经过 `RemoteRpcSession` 和 ACP 会话适配器。
完整测试由 `npm run test:pr` / `npm run test:full` 选择；隔离回归不代表真实 Host 或手机设备已验收。

系统时钟回拨和进程重启不会直接清空未确认队列，也不会重写原事件的到期时间。
运行期按单调时间与持久观察锚维护过期，重投保留原事件与内容摘要；实际长期断电与跨重启时钟漂移仍受 Android 可观察时钟限制。
