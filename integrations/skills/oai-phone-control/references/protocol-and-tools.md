# 本机配置和操作参考

## 本机端口配置

仅在用户已授权的目标电脑上配置。每次请求只临时监听 `127.0.0.1:41783`。手机经已授权 Host 的 `loopback.call` 领取操作并回传结果，脚本退出即停止监听。端口许可会保留。停用时仅移除本 Skill 新增的端口。勿读取 Remote 凭据、提取浏览器会话、修改上游代码或从远端更改设置。

回环端口可被同机进程访问。首次绑定或 `--rebind` 时双方尚未建立信任，本机进程可能冒充目标手机抢先领取绑定。只在可信的单用户电脑上操作，避免共享主机。指定 `--device` 能选定目标，无法阻止本机冒用该标识。

### 优先在运行中的 Host 保存

若当前 Agent 已有授权的本机 Remote 控制入口，使用下面的接口。原版 0.6.11 的命令行没有端口设置命令。

1. 调用 `settings.get`，确认 `value.config.role` 为 `host`、`value.config.enabled` 为真，读取 `value.config.loopback.ports`。已包含 `41783` 就直接验证连接。
2. 仅当 `value.writable` 为真时，把当前端口数组通过标准输入传给 `phone ports -`。空数组 `[]` 会得到 `{"ports":[41783]}`。已有 16 个不同端口且没有目标端口时，停止并请用户决定如何腾出位置。
3. 仅将合并后的对象交给 `settings.development.set`。再次调用 `settings.get`，确认旧端口和新端口都在。拒绝访问、设置只读、旧列表不明或写入结果不确定时停止修改。

### 默认 DSH Web 的首次配置

Agent 没有本机控制工具时，仅在用户已授权配置默认 DSH Web、没有额外启动覆盖层的情况下，执行 `phone configure` 预览。仅在返回 `ready` 后执行 `phone configure --apply`。脚本复用已安装的 YAML 库，检查用户主目录下的 `.dsh/cordis.patch.yml`，只修改 `.dsh/profiles/web/cordis.patch.yml`。

- 文件模式需要校验 POSIX 文件所有者和权限。Windows 缺少该校验接口，`phone configure` 会返回 `PROFILE_PERMISSIONS`。改用已授权的本机设置，无法访问时报告限制，不要绕过检查。
- 已有唯一的原版 Host 条目时，保留现有配置、权限、注释和端口，按需补齐 `config.loopback.ports`。
- 新装尚无覆盖条目时，只有默认 Web 套件和随包 Host 配置均与原版一致才添加覆盖项。无法核对权限、配置冲突或解析失败时停止，勿展示配置内容。

### 验证连接

- 本机接口保存后，运行中的 Host 即时更新端口。
- 文件模式返回 `configured` 和 `activation: "reload_required"` 表示已更新文件。运行中的 Host 需要重新加载配置，告知用户手动重载或重启 Host。尚未启动的 Host 下次启动时读取文件。
- 文件模式返回 `already_configured` 和 `activation: "unverified"` 表示文件已有端口，运行中的 Host 是否已读取仍需验证。不要重复写入。

确保手机 App 位于前台或已开启后台待命。刚放行端口时运行 `phone devices --timeout 70`，因为手机在端口被拒绝后会等 60 秒再检查。确认目标后执行 `phone phone.status --device <目标ID> --timeout 70` 验证实际连接。

超时后先核对目标电脑、手机连接和待命状态。若确认运行中的 Host 仍拒绝端口，优先使用已授权的本机接口保存。无法生效时报告阻断原因，禁止自动重启、循环改写配置或因单次超时重绑。

## 发现设备

1. 通过已授权的本机 Remote 控制入口调用 `status`，参数为 `{}`。原版 Web 的所有者入口为 `POST /ds-harness-remote/status`，读取返回的 `result.value.host.connectedClients`。已解包的控制函数直接返回 `host.connectedClients`。只取本机这一份客户端快照，不读取凭据，不用 `remote_list_hosts` 或注册设备目录代替。
2. 仅将该数组包装成 `{"connectedClients":[...]}`，以标准输入传给 `phone devices -`。每项保留 `deviceId`、`name`、可选 `platform` 和 `mode`。不要传完整状态、账号或配置。已持有本机授权控制函数的 Node 调用方也可以直接使用 `runPhone({op:'devices',args:{},timeoutMs:4000}, {hostControl})`。该函数按 `hostControl('status', {}, signal)` 返回解包后的状态。
3. 无读取权限或没有此入口时，执行 `phone devices`。仅使用这台电脑的临时回环监听，不要求手机先发聊天消息。

成功结果的 `devices` 按完整 ID 去重。`scope=host_and_phone_probes` 合并了主机快照与响应，`scope=phone_probes` 只包含本次响应。`hostError` 表示控制入口不可用、超时或列表无效。空列表只表示在上述范围内未发现设备。

发现默认等待 4 秒。新手机正常前后台空闲探测间隔为 2 秒。旧版手机、短时重连或异常退避可使用 `phone devices --timeout 25` 长扫描。刚放行回环端口时沿用 70 秒窗口。

一次发现最多保留 128 台未验签且不在主机快照中的新候选。主机目录中的设备、已记录设备的重复发现以及通过本机绑定密钥验签的响应不占新候选名额。另有 128 个同时等待手机确认的挑战名额。任一名额用完而拒收请求时返回 HTTP 429，结果带 `truncated: true`，应告知用户本次候选列表不完整。

| 字段 | 解释 |
| --- | --- |
| `name` | 设备名以单行显示。手机名称按原文验签。名称冲突时优先显示已核验的手机现名，另列 `registeredName`。未核验时保留目录名，另列 `reportedName` 供用户确认。 |
| `connected: true` | 本机 Host 快照中有此连接。字段缺省时没有该项证据。 |
| `responded` | 手机在本次窗口中回应了探测。Play 版仅支持聊天，旧版手机可能只返回 ID。 |
| `binding: verified` | 本次已验证有效绑定，实际权限仍看对应操作的手机裁决。 |
| `saved`、`pending` | 电脑有绑定记录但本次尚未验证，或首次绑定、恢复绑定仍待确认。 |
| `unbound`、`rebind_required`、`reauthorization_required` | 没有本机绑定、手机缺少原绑定、电脑缺少手机所用的绑定。未核验的名称和 ID 仅供辨认。 |
| `invalid` | 本机记录损坏或权限不安全。停止对该 ID 的操作并报告问题，勿自动覆盖。 |

同一电脑可分别绑定多台手机。已知唯一绑定时可以省略 `--device`。没有任何绑定的首次无目标状态查询会先收集手机响应。候选唯一且本次列表未截断时，继续查询该候选。返回 `DEVICE_SELECTION_REQUIRED` 时未派发任务，按当前意图选择完整 ID 后调用。`scope=bindings` 只列本地保存的候选，需要查看连接时另行发现。快照操作、状态追踪和取消必须沿用原手机的 ID。

### 批量只读状态查询

`phone phone.status --all` 在一个默认 4 秒的监听窗口内，让所有本机已确认绑定的手机分别领取 `phone.status`。允许指定 `--timeout 25` 等更长窗口。也可将已授权的主机客户端快照经标准输入传给 `phone phone.status --all -`。没有主机快照时使用本机绑定目录及本轮手机回应，仍可检查已绑定手机。目录中的 `connected` 与实际回应分别报告。

- `scope=host_bindings_and_phone_probes` 表示含主机快照，`scope=bindings_and_phone_probes` 表示仅本机绑定和本轮回应。结果按完整 `deviceId` 合并。每台已派发或等待领取的设备有独立 `requestId`，任何中断都保留已确认结果及未完成的原编号。
- 每台手机以自身 `state`、`binding` 和 `result` 判定。已绑定但无回应返回 `PHONE_TIMEOUT`。收到与本轮挑战及设备标识匹配但验签失败的回应时，返回 `PHONE_PROOF_REJECTED`，保留 `binding=saved`、`responded=true` 和 `state=not_dispatched`。此时回应者身份及绑定是否有效均待核验。该设备仍可在本轮提交正确证明，其他手机独立完成。待确认或未授权的候选返回 `PHONE_STATUS_REQUIRED`，不会领取任务。
- 已保存绑定的设备只声明手机缺少绑定时，批量查询继续等待本轮有效回应。窗口结束时仍只有未验签声明的设备按未回应处理。
- 绑定损坏、文件权限不安全和无法读取绑定分别返回 `INVALID_BINDING`、`INSECURE_BINDING` 和 `BINDING_UNAVAILABLE`。主机目录失效通过 `hostError` 单独报告。
- 批量 `state=completed` 表示本次收集窗口正常结束。只有设备自己的完整签名状态回执成功才能确认该机可响应。批量查询不建立、确认或更换绑定，不清理旧记录，也不扩大单机操作权限。`--all` 不适用于其他操作，不能与 `--device` 或 `--rebind` 合用。

## 数据与屏幕参数

无参操作省略 `-`。其余参数用标准输入传一个对象，不附加协议外壳。以手机实际允许的范围为准。

| 命令 | 参数 |
| --- | --- |
| `phone.status` | 无参，检查绑定、设备与能力状态 |
| `notifications.query` | 可选 `limit`、`query`、`receivedAfter`、`packageIds` 包名数组 |
| `sms.query` | 可选 `limit`、`query`、`receivedAfter`、`senders` 发件人数组 |
| `call_log.query` | 可选 `limit`、`query`、`receivedAfter`、`directions` 数组，取值 `incoming`、`outgoing`、`missed` |
| `sms.send` | `recipient`、`text`，可选整数 `subscriptionId` 指定 SIM 订阅。仅在用户未指定时使用系统默认卡 |
| `ui.dump_tree` | `operation` 默认为 `snapshot`，可选 `search` 或 `state`。可用 `text`、`resourceId`、`description`、`previousHash`。`maxNodes` 默认 128，范围 1 至 512。`maxDepth` 默认 24，范围 0 至 32。`maxBytes` 默认 48000，范围 4096 至 48000 |
| `ui.capture_som` | 可选布尔参数 `annotate`。默认标注编号，传 `false` 时只保留隐私遮蔽。打开 `imagePath` 对应的临时 PNG。按敏感数据处理，勿擅自外发 |
| `ui.tap`、`ui.long_press` | `snapshotId`，另选 `nodeId` 或成对的 `x`、`y`。节点长按使用系统时长，不能传 `durationMs`。仅坐标长按可指定 `durationMs`，默认 600 毫秒，范围 500 至 3000 毫秒 |
| `ui.swipe`、`ui.drag` | `snapshotId`、`x`、`y`、`endX`、`endY`，可选 `durationMs` |
| `ui.scroll` | `snapshotId`、`nodeId`、`direction`，方向为 `forward`、`backward`、`up`、`down`、`left` 或 `right` |
| `ui.input_text` | `snapshotId`、可编辑的 `nodeId`、`text`，先核对目标字段 |
| `ui.global_action` | `snapshotId`、`globalAction`，取值 `back`、`home`、`recents`、`notifications` 或 `quickSettings` |
| `ui.launch_app` | `snapshotId`、`packageName` |
| `request.status`、`request.cancel` | `targetRequestId` 填原请求标识，检查返回的目标标识 |

查询条数 `limit` 默认 50，取 1 至 100。`receivedAfter` 用带 `Z` 或时区偏移的 ISO 日期时间。数据查询或界面树返回 `truncated: true` 时说明结果不完整，可收窄范围再查询。

锁屏时，只有当前账号明确开启「允许后台任务」且已进入待命，才可在相应本机授权和系统权限范围内查询通知、短信及通话记录。发送短信需要解锁，本机确认与屏幕操作还需要亮屏。

## 处理结果

退出码 0 表示命令完成，1 表示本机参数或绑定检查失败，2 表示未取得完成回执。即使退出码非零也要读结果中的 `state`、`error` 和 `requestId`。

- `not_dispatched` 表示本次操作未发给手机。出现 `PORT_BUSY` 时等当前命令退出，勿结束未知进程。出现 `PHONE_TIMEOUT` 时核对电脑、端口和手机连接。
- `denied`、`failed`、`cancelled` 要按实际情况报告，停止依赖本次结果的动作。手机锁屏、用户拒绝或急停时尊重本机决定。
- 收到 `awaiting_confirmation` 时请用户在手机确认后查询原请求。`running` 表示操作仍在处理，可能尚在排队等候确认窗口，无需请用户重复确认。查询或取消都有独立的 `requestId`，再次查询仍使用原操作的 `targetRequestId`。
- 短信手动模式需要手机确认，自动模式在授权范围内直接发送。分别报告 `result.status` 的系统发送结果和 `result.deliveryStatus` 的送达情况。`unverified` 表示未验证送达，即使已发送也不能据此断定对方收到。
- `outcome_unknown` 或 `ALREADY_DISPATCHED` 表示不能断言未执行。即使再次查询拿不到正文，也不要自动补发短信或重复手势。
- `IMAGE_CLEANUP_FAILED` 表示电脑无法确认本次未交付的临时截图已妥善清理。保留原 `requestId`，勿将本机暂存文件作为有效回执交付。
- 查询结果若带有 `resultAvailable: false`，只代表手机保存了该请求的最终状态，原始结果已不可用。

## 恢复绑定

电脑在当前系统用户的 `.oai-phone-control` 私有目录按设备独立保存目标标识和绑定密钥。原有单机绑定继续可用。不要显示、复制或提交绑定文件。已绑定手机每次核验双方身份，校验失败不会自动替换。

首次绑定若在手机保存前或回传时断线，可重新执行只读的 `phone phone.status --device <目标ID>`。电脑会先等待该手机的完整签名状态回执，再确认绑定，期间不能调用其他能力。

- `PHONE_REBIND_REQUIRED` 表示手机已丢失原绑定，或上次更换绑定尚未完成。先核实设备和电脑授权，再显式执行 `phone phone.status --device <目标ID> --rebind`。在新状态回执验证通过前，原绑定保持有效。若换绑中断，重复同一条状态命令即可。
- `PHONE_REAUTHORIZATION_REQUIRED` 表示手机保留了电脑无法验证的绑定。请用户在手机重新登录并授权目标电脑，然后重新查询状态。
- 只有用户明确需要恢复该 ID 的绑定时才使用 `--rebind`。添加另一台手机直接指定其 ID 查询状态。恢复后核对设备和开关，先前结果不明的写操作仍应使用原标识查询。
