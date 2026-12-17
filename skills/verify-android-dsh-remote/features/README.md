# Android LAN 验证地图

先在[验证入口](../SKILL.md)完成环境检查。下列各项可单独执行，记录编号、实际入口、构建、操作时间、期望与实测、证据路径和限制。分别标注已验证、失败、阻塞或未验证。

| 入口 | 用户能观察到的结果 | 证据 |
| --- | --- | --- |
| [A · Codex 流式输出](stream.md) | 大批回放、分片和短时卡顿后仍接着显示 | 真实 RPC 到界面订阅的自动回归，双端 LAN 浸泡 |
| [C / D / E · 断网与恢复发送](recovery.md) | 漫游不断流，恢复期保留输入和附件，超时由用户重试 | 工作台状态、系统回调、确认记录、Host 写入次数 |
| [D · 退后台与手机控制](background.md) | 空闲省电，按用户许可后台待命，预缓存不抢前台连接 | 连接设置、锁屏、服务状态、独立角色日志 |
| [B · 信令与授权](control.md) | 只断公网时按实际协商续流，到期或撤销后失效 | 固定 Server、固定上游加密客户端、Android 双端测试 |

## 真机准备

1. 选择独占的测试手机、测试账号、电脑 Host 和无个人内容的 Codex 工作区。确认手机与电脑同一局域网。停止其他操作者和相同身份的并行客户端。日用机仅做经用户许可的只读取证，禁止清数据、登出、更换构建、强制切网或撤权。
2. 从 CI 下载被测提交对应的 APK，核对工作流提交号与校验值。请测试者打开已安装的 App。用 `adb devices` 在本机确认 USB 授权，选择目标序列号设置 `ANDROID_SERIAL`。使用手机侧真实 LAN，关闭其他测试夹具的回环映射影响后再开始。不要清空系统日志。
3. 电脑端以 `HOST_LOG` 指向当前追加的测试 Host 日志。短窗口复现前先打开 LAN 工作台。长浸泡在 App 已在前台、即将首次连接该 Host 时启动，以捕获双方握手。未观察到匹配的建立事件就不能证明起始代次。退出登录和撤销身份非必要，不要用它们制造首条日志。

```bash
adb -s "${ANDROID_SERIAL:?需选定测试手机}" get-state
adb -s "$ANDROID_SERIAL" shell pidof com.openandroidintelligence.mobile
adb -s "$ANDROID_SERIAL" shell dumpsys package com.openandroidintelligence.mobile |
  awk '/versionCode=|versionName=/{print $1}'
test -f "${HOST_LOG:?需指向本次 Host 日志}" && test -r "$HOST_LOG"
```

## 双端取证

按[采集命令](../SKILL.md#drive)启动。脚本为本次进程运行 `adb -s "$ANDROID_SERIAL" logcat -b main --pid="$pid" -T "$marker" -v threadtime -v epoch -v usec OaiConnection:D '*:S'`，其中进程号和起始时刻由脚本读取。只提取这一窗口内的白名单字段和 Host 新增行。禁止保存整份 logcat、Host 日志、原始包、地址、令牌、密钥、消息或附件内容。

**系统旁证**。在同一 Bash 会话中运行一次准备段，然后在故障前、首次察觉异常时和恢复后各运行一次 `record_remote_snapshot`。只保留时间、默认网络是否存在、休眠状态和预缓存任务出现次数。Android 系统输出可能因机型变化，`unknown` 和权限失败都不能作为网络正常或任务没有运行的证据。[Android dumpsys 说明](https://developer.android.com/tools/dumpsys)

```bash
umask 077
mkdir -p artifacts/e2e/dsh-lan
probe=$(mktemp -d artifacts/e2e/dsh-lan/device-XXXXXXXX)
record_remote_snapshot() (
  set -euo pipefail
  {
    date -u +%s
    adb -s "${ANDROID_SERIAL:?}" shell dumpsys connectivity |
      awk '/Active default network:/ {s=($NF ~ /^[0-9]+$/ ? "reported" : "other")}
           END {print "default", s ? s : "unknown"}'
    adb -s "$ANDROID_SERIAL" shell dumpsys deviceidle |
      awk '$1 ~ /^m(Light)?State=(ACTIVE|IDLE|IDLE_PENDING|IDLE_MAINTENANCE|INACTIVE|SENSING|LOCATING|QUICK_DOZE_DELAY|WAITING_FOR_NETWORK)$/ {print $1; n++}
           END {if (!n) print "idle unknown"}'
    adb -s "$ANDROID_SERIAL" shell dumpsys jobscheduler |
      awk '/RemoteHistoryPrefetchJobService/ {n++} END {print "prefetchReferences", n+0}'
  } >> "$probe/system.txt"
)
record_remote_snapshot
```

**电脑端 LAN 抓包**。在有授权和抓包权限的隔离测试网卡上，把 `LAN_IFACE` 和 `PHONE_IP` 分别设为本机网卡名和手机当前的数字地址。下列 Linux 示例抓取一段 70 秒窗口。只落盘时间和方向，关闭混杂模式。不要使用原始包输出或额外负载解码。只在测试 Host 本机采集手机与该 Host 的 UDP 流量。[tcpdump 参数](https://man7.org/linux/man-pages/man8/tcpdump.8.html)和[过滤语法](https://github.com/the-tcpdump-group/libpcap/blob/master/pcap-filter.manmisc.in)

```bash
(
  set -o pipefail
  timeout --signal=INT 70s tcpdump -i "${LAN_IFACE:?}" -p -nn -l -tt -q \
    "udp and host ${PHONE_IP:?}" 2>/dev/null |
    awk -v phone="$PHONE_IP." '
      $1 ~ /^[0-9]+[.][0-9]+$/ && ($2=="IP" || $2=="IP6") {
        if (index($3,phone)==1) print $1,"to_host"
        if (index($5,phone)==1) print $1,"to_phone"
      }' > "${probe:?}/directions.txt"
  code=$?
  test "$code" -eq 124 || exit 1
  test -s "$probe/directions.txt"
) &
```

预期由定时器结束且方向文件非空。请在设备和 Host 的真实活动时段确认两方向都有记录。若 IP、路由或接口已改变，原过滤条件可能不再命中。电脑的网卡通常看不到手机到公网的控制连接。只有 UDP 摘要无法确定是否发生丢包、是否为本次 WebRTC 或消息是否已经投递。

## 归因和通过门槛

- 同一采集中先按手机匿名 `boot` 和 `sequence` 排序，用 `elapsedMs` 算断线到恢复的经过时间。跨端按 `connection`、角色和路由核对，再将手机 `atMs` 减去 `deviceMinusHostMs` 与电脑时钟对齐。`clockUncertaintyMs` 只估算启动时的往返不确定性。时差小于误差或后续发生时钟漂移时标注顺序未定。
- 工作台以 `WORKBENCH_ROUTE_CHANGED` 和 `TUNNEL_READY` 的代次为准。用 `controlEpoch` 关联控制角色，`generation` 关联原隧道，`attempt` 关联同次重连的开始和结束。不同进程和不同次采集的匿名值不可直接拼接。将 `CLIENT`、`PUSH`、`PREFETCH`、`VIRTUAL_HOST` 分开统计。
- 先查 `WORKBENCH_CLOSE_REQUESTED`、网络确认、`CONTROL_HEARTBEAT`、`WS_FAILURE`、`WS_ROLE_CLOSED`、`STREAM_CLEANUP`、`RTC_ICE_STATE`、`RPC_QUEUE` 和消费等待，再比对 `TUNNEL_END.endSource`、`RPC_END`、`HOST_PEER_DISCONNECTED` 与 `HOST_SERVER_CLOSED`。同次故障跨层只计一次。后发的 `CONNECTION_REPLACED`、单侧 `RTC_CLOSED` 或队列高水位不足以确定首次原因。
- 每个故障场景列出注入次数、归因次数、恢复次数、并发建连峰值、恢复中位数和最大值。每次真实中断都要有可复核的首因和恢复结果，归因率和预期恢复率均为 100%。受控一次切网在目标网络稳定恢复后只允许一次成功重建，并发建连峰值至多 1，稳定后再观察 60 秒无重复重建，非主动互踢为 0。失联期间的串行退避尝试另计。
- 没有故障样本时归因率填「无样本」。采集缺失或未能分辨初因时不得判通过。稳定窗口、主动切网、预期休眠和撤销授权分开验收。
