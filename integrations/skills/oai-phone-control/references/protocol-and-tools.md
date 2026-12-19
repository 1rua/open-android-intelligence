# 本机配置和操作参考

## 本机端口配置

仅在用户已授权的目标电脑上配置。每次请求只临时监听 `127.0.0.1:41783`。手机经已授权 Host 的 `loopback.call` 领取操作并回传结果，脚本退出即停止监听。端口许可会保留。停用时仅移除本 Skill 新增的端口。勿读取 Remote 凭据、提取浏览器会话、修改上游代码或从远端更改设置。

### 优先在运行中的 Host 保存

若当前 Agent 已有授权的本机 Remote 控制入口，使用下面的接口。原版 0.6.11 的命令行没有端口设置命令。

1. 调用 `settings.get`，确认 `value.config.role` 为 `host`、`value.config.enabled` 为真，读取 `value.config.loopback.ports`。已包含 `41783` 就直接验证连接。
2. 仅当 `value.writable` 为真时，把当前端口数组通过标准输入传给 `phone ports -`。空数组 `[]` 会得到 `{"ports":[41783]}`。已有 16 个不同端口且没有目标端口时，停止并请用户决定如何腾出位置。
3. 仅将合并后的对象交给 `settings.development.set`。再次调用 `settings.get`，确认旧端口和新端口都在。拒绝访问、设置只读、旧列表不明或写入结果不确定时停止修改。

### 默认 DSH Web 的首次配置

Agent 没有本机控制工具时，仅在用户已授权配置默认 DSH Web、没有额外启动覆盖层的情况下，执行 `phone configure` 预览。仅在返回 `ready` 后执行 `phone configure --apply`。脚本复用已安装的 YAML 库，检查用户主目录下的 `.dsh/cordis.patch.yml`，只修改 `.dsh/profiles/web/cordis.patch.yml`。

- 已有唯一的原版 Host 条目时，保留现有配置、权限、注释和端口，按需补齐 `config.loopback.ports`。
- 新装尚无覆盖条目时，只有默认 Web 套件和随包 Host 配置均与原版一致才添加覆盖项。无法核对权限、配置冲突或解析失败时停止，勿展示配置内容。

### 验证连接

本机接口保存会更新运行中的 Host。文件模式返回的 `configured` 或 `already_configured` 只确认文件已有端口。两种方式都要在手机 App 位于前台或已开启后台待命时执行一次 `phone phone.status --timeout 70`。端口曾被拒绝时，手机会在 60 秒后再检查。状态成功即可使用。

超时后先核对目标电脑、手机连接和待命状态。若确认运行中的 Host 仍拒绝端口，优先使用已授权的本机接口保存。无法生效时报告阻断原因，禁止自动重启、循环改写配置或因单次超时重绑。

## 数据与屏幕参数

无参操作省略 `-`。其余参数用标准输入传一个对象，不附加协议外壳。以手机实际允许的范围为准。

| 命令 | 参数 |
| --- | --- |
| `phone.status` | 无参，检查绑定、设备与能力状态 |
| `notifications.query` | 可选 `limit`、`query`、`receivedAfter`、`packageIds` 包名数组 |
| `sms.query` | 可选 `limit`、`query`、`receivedAfter`、`senders` 发件人数组 |
| `call_log.query` | 可选 `limit`、`query`、`receivedAfter`、`directions` 数组，取值 `incoming`、`outgoing`、`missed` |
| `sms.send` | `recipient`、`text`，可选整数 `subscriptionId` 指定 SIM 订阅。仅在用户未指定时使用系统默认卡 |
| `ui.dump_tree` | 可选 `operation` 为 `snapshot`、`search` 或 `state`，可用 `text`、`resourceId`、`description`、`previousHash`、`maxNodes`、`maxDepth`、`maxBytes` |
| `ui.capture_som` | 可选布尔参数 `annotate`。默认标注编号，传 `false` 时只保留隐私遮蔽。打开 `imagePath` 对应的临时 PNG。按敏感数据处理，勿擅自外发 |
| `ui.tap`、`ui.long_press` | `snapshotId`，另选 `nodeId` 或成对的 `x`、`y`。长按可加 `durationMs` |
| `ui.swipe`、`ui.drag` | `snapshotId`、`x`、`y`、`endX`、`endY`，可选 `durationMs` |
| `ui.scroll` | `snapshotId`、`nodeId`、`direction`，方向为 `forward`、`backward`、`up`、`down`、`left` 或 `right` |
| `ui.input_text` | `snapshotId`、可编辑的 `nodeId`、`text`，先核对目标字段 |
| `ui.global_action` | `snapshotId`、`globalAction`，取值 `back`、`home`、`recents`、`notifications` 或 `quickSettings` |
| `ui.launch_app` | `snapshotId`、`packageName` |
| `request.status`、`request.cancel` | `targetRequestId` 填原请求标识，检查返回的目标标识 |

查询条数 `limit` 取 1 至 100，`receivedAfter` 用含时区的 ISO 日期时间。遇到 `truncated` 需说明结果不完整，可收窄范围再查询。

## 处理结果

退出码 0 表示命令完成，1 表示本机参数或绑定检查失败，2 表示未取得完成回执。即使退出码非零也要读结果中的 `state`、`error` 和 `requestId`。

- `not_dispatched` 表示本次操作未发给手机。出现 `PORT_BUSY` 时等当前命令退出，勿结束未知进程。出现 `PHONE_TIMEOUT` 时核对电脑、端口和手机连接。
- `denied`、`failed`、`cancelled` 要按实际情况报告，停止依赖本次结果的动作。手机锁屏、用户拒绝或急停时尊重本机决定。
- `awaiting_confirmation` 请用户在手机确认后查询原请求。查询或取消都有独立的 `requestId`，再次查询仍使用原操作的 `targetRequestId`。
- `outcome_unknown` 或 `ALREADY_DISPATCHED` 表示不能断言未执行。即使再次查询拿不到正文，也不要自动补发短信或重复手势。
- 查询结果若带有 `resultAvailable: false`，只代表手机保存了该请求的最终状态，原始结果已不可用。

## 恢复绑定

电脑只在当前系统用户的 `.oai-phone-control` 私有目录保存目标标识和此 Skill 的随机绑定密钥。不要显示、复制或提交绑定文件。已绑定手机每次核验双方身份，校验失败不会自动替换。

首次绑定若在手机保存前或回传时断线，可重新执行只读的 `phone phone.status --device <目标ID>`。电脑会先等待该手机的完整签名状态回执，再确认绑定，期间不能调用其他能力。

- `PHONE_REBIND_REQUIRED` 表示手机已丢失原绑定，或上次更换绑定尚未完成。先核实设备和电脑授权，再显式执行 `phone phone.status --device <目标ID> --rebind`。在新状态回执验证通过前，原绑定保持有效。若换绑中断，重复同一条状态命令即可。
- `PHONE_REAUTHORIZATION_REQUIRED` 表示手机保留了电脑无法验证的绑定。请用户在手机重新登录并授权目标电脑，然后重新查询状态。
- 只有用户确认更换手机或明确需要恢复绑定时才使用 `--rebind`。恢复后核对设备和开关，先前结果不明的写操作仍应使用原标识查询。
