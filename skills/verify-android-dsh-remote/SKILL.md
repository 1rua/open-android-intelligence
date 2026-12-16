---
name: verify-android-dsh-remote
description: 验证 Open Android Intelligence 的 Android 工作台与 DSH Remote 连接连续性。适用于 Codex 在 LAN 下反复重连、五秒内发送恢复、锁屏与手机控制待命、信令失联和授权撤销。提供固定服务端互通、真机双端脱敏取证和持续浸泡步骤。
---

# Android DSH Remote 连接验证

先看[功能地图](features/README.md)，按入口记录结果。命令在任务工作树根目录运行。没有真机时可执行下方本地流程。真机、真实 Host 和线上部署的结论单独记录。

## Launch

在已有开发环境复用依赖。全新工作树按仓库 [Makefile](../../Makefile) 准备 Node 24.18 至 25 之前的版本、npm 11.16 和 Python 3.12 或更高版本。本地信令与授权验证只需安装以下两组依赖，首次安装在后台执行，检查两条命令均成功。不要在共享依赖或指向其他工作树的软链接上重装。

```bash
(npm ci --prefix tools/remote-server && npm ci --prefix tools/remote-interop) &
```

已有仓库 Node 工具链的 Linux x64 环境可以在当前 shell 执行 `export PATH="$PWD/.toolchains/node-v24.18.0-linux-x64/bin:$PATH"`。独立 Android 定向测试另需项目 SDK 和 JDK 21。

本地入口是短时测试进程。下方 Drive 命令为每项测试自动启动回环服务。固定服务端创建空状态、分配临时端口，用隔离账号登录并注册一对设备，在两端 `hello.ack` 后选路。另一个入口启动可控信令对端，用固定上游客户端完成 Noise IK 加密握手。第一笔加密查询收到原序号才算可用。不要另起裸服务或将其启动行写进证据，启动行含夹具凭据。

## Doctor

先做一次只读检查。核对提交、版本、依赖、固定原文与许可。工作树如有未提交的测试改动，同时记录测试文件摘要。任一检查失败先处理依赖或来源差异。

```bash
git rev-parse HEAD
git status --short -- tools/remote-server tools/remote-interop
node --version
npm --version
python3 --version
npm ls --prefix tools/remote-server --depth=0
npm ls --prefix tools/remote-interop --depth=0
npm run lock:check
```

真机需要已授权的 ADB 设备。按[真机准备](features/README.md#真机准备)检查安装版本、进程和工作台。不要将账号或序列号复制到报告。

## Drive

**本地服务与上游互通**。以下单条流程覆盖[信令中断、撤权与未知写入](features/control.md)。在 Bash 中运行。每次使用独立的证据目录，只保存本仓库固定测试名、计数、版本和退出状态。测试用例新增后核对预期覆盖数。

```bash
(
  set -euo pipefail
  umask 077
  mkdir -p artifacts/e2e/dsh-lan
  proof=$(mktemp -d artifacts/e2e/dsh-lan/control-XXXXXXXX)
  printf '%s\n' "$proof"
  {
    git rev-parse HEAD
    node --version
    sha256sum tools/remote-server/version-policy.test.mjs tools/remote-interop/control-lease.test.mjs
  } > "$proof/revision.txt"
  status=0
  node --experimental-vm-modules --test --test-reporter=tap \
    tools/remote-server/version-policy.test.mjs tools/remote-interop/control-lease.test.mjs 2>&1 |
    awk '/^(not ok|ok) [0-9]+ - |^# (tests|pass|fail|cancelled|skipped|todo) [0-9]+$/' \
    > "$proof/control.tap" || status=$?
  printf '%s\n' "$status" > "$proof/exit-code"
  tail -6 "$proof/control.tap"
  test "$status" -eq 0
  grep -qx '# pass 26' "$proof/control.tap"
  grep -qx '# tests 26' "$proof/control.tap"
)
```

**一分钟 Codex 现场**。手机前台打开 Codex，顶部已显示 LAN，电脑端 Host 正在向 `web.log` 追加日志。设置环境变量 `HOST_LOG` 指向该文件，默认安装通常位于用户主目录下的 `.dsh/logs/ds-harness-remote/web.log`。仅手机取证时省略整个 `--host-log` 参数。多台手机必须加 `--device "$ANDROID_SERIAL"`。

```bash
python3 -B skills/verify-android-dsh-remote/scripts/capture_codex.py --host-log "${HOST_LOG:?需指定测试 Host 日志}" &
capture_pid=$!
```

**连续浸泡**。使用同一个采集进程，保持跨端匿名标识连续。显式 `--soak` 默认一小时。下面预留一分钟用于首次进入测试工作区，实际记录中要能划出完整 3600 秒的稳定窗口。按[工作台验收](features/stream.md)执行。两个采集命令分开运行。

```bash
python3 -B skills/verify-android-dsh-remote/scripts/capture_codex.py --soak --seconds 3660 \
  --device "${ANDROID_SERIAL:?需指定测试手机}" --host-log "${HOST_LOG:?需指定测试 Host 日志}" &
capture_pid=$!
```

需要 Android UI 冒烟时，仅在可清空数据的专用模拟器上按 [android-e2e-test](../android-e2e-test/SKILL.md) 执行 `python3 tools/e2e/run.py --scenario chat_smoke --auth-mode local-sim --device "$ANDROID_SERIAL"`。该模式默认清空应用数据，使用回环端口映射和仿真 Harness。不要在日用手机上运行。真实 LAN 验收另行取证。

## Evidence

- 记录入口、触发操作、开始和结束时间、构建版本、可见状态变化、对端副作用、通过数与缺失证据。只报告实际跑到的层级。
- 本地测试在 `artifacts/e2e/dsh-lan/control-*/` 留下 `revision.txt`、`control.tap` 和 `exit-code`。核实 26 项均执行，失败、取消、跳过和待办均为 0。单独检查未协商服务端、获租约客户端、真实撤权、未知写入四组结果。
- 采集成功时命令打印 `PASS` 和本次 `artifacts/e2e/dsh-lan/codex-*/events.jsonl` 的路径。短窗口为 1 到 60 秒，第一行 `CAPTURE`。浸泡时第一行 `SOAK_START`，尾行为 `SOAK_END` 且 `result=COMPLETE`。采集成功只说明取得日志。用[归因和通过门槛](features/README.md#归因和通过门槛)核验业务表现。
- 诊断脚本仅采新日志，未连接设备、进程变化、指定来源无事件、轮转与采集中断均应报告失败。长采集还会检查手机事件序号、进程标识与解析异常。缺尾标记、`INCOMPLETE` 或无新 Host 事件的窗口不可作为连续性通过证据。
- 代码提交前复跑 `npm run test:remote`、`npm test --prefix tools/remote-server`、`npm run test:fast`、`npm run test:pr` 和 `npm run lint`。完整回归还需 [Android 端协议测试](features/control.md)。仅将脱敏结论写入仓库，禁止提交原始日志、抓包和凭据。

## Cleanup

固定 Server 在测试的收尾阶段关闭测试连接，关闭子进程标准输入，等待退出，把状态移入工作树 `.worktrees/trash/`。租约夹具在每个用例后销毁本次密钥与回环服务。独占工作树中比较前后 `.worktrees/fixed-server/` 的运行目录，确认没有遗留本次服务。与其他测试并行时不要清理其他进程或目录。确认本次证据目录内的三个文件仍可读。

手机采集到时自行停止并回收自己的 logcat。需提前中断时仅对当前 shell 启动且仍归本次所有的 `capture_pid` 发送 `kill -TERM "$capture_pid"`，标记本次不完整。恢复本次测试修改的网络和手机待命开关。保留证据，临时材料只移到工作树的 `.worktrees/trash/`，交由用户最终处理。

## Helpers

`python3 -B skills/verify-android-dsh-remote/scripts/capture_codex.py --help` 列出采集参数。`python3 -B skills/verify-android-dsh-remote/scripts/test_capture_codex.py` 在独立工作目录替换外部 ADB 命令，自测双端脱敏、异常退出与浸泡连续性。该自测不连接手机。共用的 `capture_window.py` 由采集命令导入。
