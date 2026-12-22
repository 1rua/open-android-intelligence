# 空闲省电与手机受控待命

用户可选择是否让电脑在手机退后台时继续连接手机。聊天、后台预缓存和手机待命分别验证。

## Sub-features

- `D2` 前后台、锁屏、真实在途回复与空闲恢复。
- `D3` 手机控制开关、账号切换、系统服务资格。
- `D4` 预缓存占用与在线探测干扰。

## How to get to it (user POV)

前台进入聊天并等待回复。通过系统桌面或锁屏离开，解锁后回到原工作台。从「设置 → 连接与账号 → 允许后台任务」检查「手机控制 已开启」或「手机控制 已关闭」。同时核对本次测试使用的设备能力开关。

## 通过电脑 Skill 验证待命

Preconditions:

- 使用已授权的独立测试账号和电脑，按[手机 Skill](../../../integrations/skills/oai-phone-control/SKILL.md)完成首次绑定。设备支持系统服务启动，电脑端可以验证经本机允许的只读操作。使用[前后台与账号测试](../SKILL.md#doctor)所需环境。
- **自动化**。逐个模块执行，保留测试计数，检查状态落盘失败或账号变化时不发布错误的开启状态。

```bash
./apps/android/gradlew -p apps/android :app:testFullDebugUnitTest \
  --tests RemoteAppVisibilityTest --tests RemoteHostStandbySettingTest --tests RemoteHostStandbyServiceTest \
  --tests RemoteClientWorkEligibilityTest --tests RemoteHistoryPrefetchJobTest --tests SettingsNavigationTest
./apps/android/gradlew -p apps/android :gateway-client:testDebugUnitTest \
  --tests RemoteAccountWorkLifecycleTest --tests RemoteAccountInterferenceTest
```

- **空闲和在途**。前台启动[采集](../SKILL.md#drive)，分轮执行空闲退后台、回复未完成退后台、锁屏和仅点亮屏幕。关闭待命且空闲时客户端可休眠，网络回调不会反复唤醒。已在途任务可收束，之后不持续保活。真正回到前台后恢复原会话，记录用时。
- **关闭和开启**。记录初始值。新账号默认关闭。切换后离开并重进设置确认持久结果，检查系统服务是否实际接管，分别在前台和后台发起已获授权的只读操作。前台保持原能力，关闭时后台不应持续待命，开启后验证手机能在没有聊天任务时响应电脑请求。结束后恢复原设置。
- **先查手机再亮屏**。正常局域网下分别自然空闲 10 分钟、30 分钟、2 小时和一夜，区分充电和未充电。每轮在亮屏或打开应用前运行 `npm --silent run phone:doctor -- --all`，记录各目标的匿名序号、实际回应、锁屏状态和耗时。当前未回应的旧版手机另用 `--timeout 25` 对照。不要将绑定数当作在线数。原始报告中的设备和请求标识留在本机。
- **连续性**。连续切换前后台 30 次，检查健康连接无重建、无重连提示。另测真实中断，确认原工作台、待命和授权内的任务提醒均恢复。分别统计发现、状态请求和普通消息接收确认的第 95 百分位、最大耗时和超时次数，目标为第 95 百分位不超过五秒。只读验收不发送聊天消息。
- **预缓存与在线探测**。充电并连接非计量、非 VPN 的 Wi-Fi。依据 `HISTORY_PREFETCH_JOB` 和系统任务快照确认实际调度。普通活跃通道被预缓存抢占次数为 0。单次目录失败不得触发错误离线，过时的探测不能关闭新会话。系统未调度时，真机预缓存项单独报告未验证。

- **独立助理**。主界面退后台且聊天已休眠时，打开已授权系统助理。确认原工作区被唤醒。最后一个窗口隐藏或退出后，空闲客户端重新休眠。检查 `ASSISTANT_VISIBLE` 触发记录，排除重复建连。

## Gotchas

缺少选定电脑、系统不允许服务或测试账号未授权时记录阻塞。开启待命不授予屏幕或其他设备权限。休眠阶段预期释放的 Client 不归到稳态 LAN 故障。手机关屏与真实 Doze 分别报告。

若主机仍持有同一通道但查询间歇超时，分开记录电脑收到首次领取请求、核验和收到回执的时间。即使系统电池豁免和应用待命均已开启，也应核对厂商是否暂停了本应用进程。三星可按应用包名过滤系统日志中的 `FreecessController`，比对冻结、解冻和收到网络包的时刻，只保留事件类型和时间。
