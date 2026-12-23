# Remote 协议与手机 Skill 回归

在项目根目录使用仓库指定的 Node.js 版本，按 [测试说明](../../TEST_INFRA.md) 准备依赖。

- `npm run lock:check` 核对固定上游源码与许可。协议基准为 [Remote 0.6.11](https://github.com/liguobao/ds-harness-remote/tree/fe8a6017e4cc4ce6c44ed4c0dd57485d17490cbc)。
- `npm run test:remote` 验证原版协议向量、控制连接续期、ACP 投影和媒体访问。固定测试通过只代表这些输入和行为兼容。
- `npm run test:phone-skill` 使用本机临时回环端口检查请求、身份绑定、结果分片、超时及关闭。测试数据与电脑的日常配置隔离。日常 CI 还会用模拟回执检查下方真机脚本的控制边界和脱敏输出，全程不连接真实手机。
- 真机使用 [oai-phone-control](../../integrations/skills/oai-phone-control/SKILL.md) 验证。对照手机实际界面、系统回执和操作结果，分别记录使用的 Agent、APK 版本、网络路径及后台状态。连接与待命取证见[验证指南](../../skills/verify-android-dsh-remote/SKILL.md)。

## 真机抽查

仅在用户授权的电脑上手动执行。用仓库指定的 Node 24，从项目根目录运行，无需安装其他控制工具。先按 [Skill 说明](../../integrations/skills/oai-phone-control/SKILL.md)完成目标手机绑定。脚本不会创建绑定、切换设备、修改端口或重启服务。

| 授权范围 | 命令 |
| --- | --- |
| 已绑定，仅查手机报告的锁屏、急停、权限和能力开关 | `npm --silent run phone:doctor` |
| 所有已绑定手机的只读状态 | `npm --silent run phone:doctor -- --all` |
| 另查通知、短信和通话记录各至多一条，仅报告条数与截断 | `npm --silent run phone:verify -- --scenario data` |
| 只查状态、界面树和截图，跳过三类数据 | `npm --silent run phone:verify -- --scenario screen` |
| 同时允许以上检查 | `npm --silent run phone:verify` |

查看全部选项用 `npm --silent run phone:verify -- --help`。

### 多机预检

多机预检在一个默认 4 秒的窗口内收集各手机的独立回执。已有授权 Host 客户端目录时，将 `{"connectedClients":[...]}` 作为标准输入传给 `npm --silent run phone:doctor -- --all -`。没有目录仍检查本机保存的全部有效绑定。报告保留设备 ID、请求编号、响应情况、权限和能力开关，并列出未授权或未回应的设备。旧版手机可指定 `--timeout 25`，刚放行端口时使用 `--timeout 70`。仅查状态，不能与指定设备、屏幕控制或逐步证据文件合用。设备 ID 和请求编号按私有数据保管。其他检查见[单机检查](#单机检查)。

### 单机检查

单机 `phone:doctor` 通过真实连接发出一次状态请求，不检查 ADB、APK 版本或签名。锁屏数据查询还需手机允许后台任务且处于待命。

可加 `--device <已绑定设备ID>` 核对目标，`--timeout <秒数>` 设置每条请求的等待时间，默认 90 秒。只有用户明确允许操作系统设置时才加 `--control`。屏幕能力须已开启，处于自动模式且无障碍服务可用。脚本只允许启动 `com.android.settings`、滚动和返回。每一步都重新读树，核对前台应用、唯一活动窗口和可辨识的设置首页列表。锁屏、急停、需要手动确认、窗口切换或列表不明确时停止相关操作。不会点击控件、调整安全设置、发送短信或重做失败动作。

指定设备或回执文件时直接用 Node，避免 npm 在命令横幅或日志中回显参数。先创建已忽略的 `tmp/`，再运行 `node tools/remote/phone-device-smoke.mjs --scenario screen --evidence tmp/screen.jsonl`。文件须为新文件。每条记录带毫秒时间。原请求编号仅供在同一台手机上核对，按私有数据保管。

- `prepared` 出现在监听前。缺少对应 `receipt` 时结果未知，不能推断手机是否收到了请求。按[原请求查单](../../integrations/skills/oai-phone-control/SKILL.md)，不重做动作，不转存原始响应。
- `receipt` 是请求状态。只有 `observed` 表示后续界面已证实动作效果。整页更换须核对往返后的项目和布局，文字变化本身不能证明滚动。
- `check` 是单项判定。缺少 `summary` 表示整轮记录不完整，末尾残行不能作为回执。标准输出保留单行 JSON，退出码 0、2、1 分别对应 `VERIFIED`、`BLOCKED`、`FAILED`。

截图由 Skill 留在系统临时目录下私有的 `oai-phone-smoke-trash-*` 目录，含敏感画面，仅供用户人工复核和清理。脚本校验 PNG 完整性与尺寸，不把截图写入仓库。单机报告省略文件路径、设备标识、短信正文、号码和节点文字。多机报告的字段见[多机预检](#多机预检)。

## ACP 投影

本目录保留固定上游 ACP 投影的三项隔离观察，不连接真实账号、Host、手机或后端。
它不是本客户端发布阻塞，也不证明新客户端的手动 workspace/对话切换已经通过验收。
后台跨 workspace Agent 委派已从本客户端范围取消；原目标绑定探针及其专属快照已安全移入忽略回收区。

```sh
node --experimental-vm-modules --test tools/remote/projection-scope.test.mjs
```

使用 Node 24.18.0，通过 Node 类型擦除与 VM 模块执行 `fixtures/dsh-remote/acp` 的固定上游原文，
只替换后端连接、会话内容和标题展示。`source.json` 记录来源、固定提交与 SHA-256，运行前逐份核对。
来源为 `liguobao/ds-harness-remote@fe8a6017e4cc4ce6c44ed4c0dd57485d17490cbc`；
`LICENSE` 保留原 MIT 文本。固定原文中的英文注释保留，不作为本仓库新增生产代码。

观察事实为：原始 ACP prompt 不用旧 workspaceId 阻止同名 Session 命中当前 workspace；
workspace follow 关闭后仍可能读到关闭前缓冲的 baseline/upsert。客户端手动切换应据此使用独立连接、
连接代际与旧流取消排空，并由实际客户端测试证明迟到事件不会更新新目标。
本目录的三项只维护这些上游事实，不扩展为后台委派接口、target lease 要求或额外发布门禁。
