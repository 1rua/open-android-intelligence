# 本机配置和操作参考

## 本机端口配置

在目标电脑已授权的本地 DSH Remote 设置界面或本地控制入口操作。不要读取 Remote 凭据、导出连接密钥、修改上游代码，或从远端修改该设置。

如果本机控制入口不可用、用户已同意首次配置，且目标为默认 DSH Web 配置，可在电脑运行 `phone configure` 预览。只有输出 `ready` 才执行 `phone configure --apply`。它复用 DSH 现有的 YAML 库，检查系统用户目录下 `.dsh/cordis.patch.yml` 是否覆盖该条目，只向 `.dsh/profiles/web/cordis.patch.yml` 中唯一的 `ds-harness-remote` 条目下已有的 `config.loopback.ports` 增加一个数字。其余设置和注释原样保留。输出 `configured` 或 `already_configured` 后执行 `phone phone.status`，未热加载时让用户在方便时重启本地 Host。不要展示配置文件内容。权限不明确、条目不唯一、配置冲突或解析失败时停止写入，使用以下本机入口。

1. 在本机读取 `settings.get`，确认 `value.config.role` 为 `host`、`value.writable` 为真，取当前 `value.config.loopback.ports`。使用界面时打开 Host 的 Remote 访问设置，查看当前允许的预览端口。无法确认旧列表时停止修改。已包含 `41783` 可直接验证手机状态。
2. 只把现有端口数组交给 `phone ports -`。下方的数组仅作示例。它返回合并后的 `{"ports":[3000,5173,41783]}`。已有 16 个不同端口且没有目标端口时请用户决定如何腾出位置。
3. 通过本机 `settings.development.set` 仅提交该返回对象，或在本机界面追加 `41783` 并保存访问设置。再次读取原列表，确认原有端口和新端口均在。无权访问本机入口时请用户在电脑完成同一步骤，勿切换服务地址或修改其他选项。
4. 运行 `phone phone.status`。每次请求期间脚本仅在电脑的 `127.0.0.1:41783` 临时监听，手机通过已授权 Host 的 `loopback.call` 领取、执行并分片回传。完成、超时或异常时脚本退出。端口许可会保留，停用时可在同一设置中仅移除本 Skill 新增的端口。

```sh
phone ports - <<'JSON'
[3000,5173]
JSON
```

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
