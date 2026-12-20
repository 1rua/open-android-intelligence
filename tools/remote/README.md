# Remote 协议与手机 Skill 回归

在项目根目录使用仓库指定的 Node.js 版本，按 [测试说明](../../TEST_INFRA.md) 准备依赖。

- `npm run lock:check` 核对固定上游源码与许可。协议基准为 [Remote 0.6.11](https://github.com/liguobao/ds-harness-remote/tree/fe8a6017e4cc4ce6c44ed4c0dd57485d17490cbc)。
- `npm run test:remote` 验证原版协议向量、控制连接续期、ACP 投影和媒体访问。固定测试通过只代表这些输入和行为兼容。
- `npm run test:phone-skill` 使用本机临时回环端口检查请求、身份绑定、结果分片、超时及关闭。测试数据与电脑的日常配置隔离。日常 CI 还会用模拟回执检查下方真机脚本的控制边界和脱敏输出，全程不连接真实手机。
- 真机使用 [oai-phone-control](../../integrations/skills/oai-phone-control/SKILL.md) 验证。对照手机实际界面、系统回执和操作结果，分别记录使用的 Agent、APK 版本、网络路径及后台状态。连接与待命取证见[验证指南](../../skills/verify-android-dsh-remote/SKILL.md)。

## 真机抽查

仅在用户授权的电脑上手动执行。用仓库指定的 Node 24，从项目根目录运行，无需安装其他控制工具。先按 [Skill 说明](../../integrations/skills/oai-phone-control/SKILL.md)完成目标手机绑定。脚本不会创建绑定、切换设备、修改端口或重启服务。

| 命令 | 检查内容 |
| --- | --- |
| `node tools/remote/phone-device-smoke.mjs` | 默认只读。核对能力开关、系统权限、锁屏和急停状态，读取界面树和带编号的截图。通知、短信、通话记录各最多查询一条，仅报告数量和是否截断 |
| `node tools/remote/phone-device-smoke.mjs --plain` | 同上，使用保留隐私遮蔽且不带编号的截图 |
| `node tools/remote/phone-device-smoke.mjs --control` | 完成只读检查后，另行打开系统设置，前后滚动同一列表，再返回并确认已离开设置 |

仅在用户同意上述三项数据查询后运行。锁屏时，手机还须核对当前账号已允许后台任务并实际处于待命。手机拒绝锁屏读取时立即停止。即使三项读取通过，锁屏时也不会观察或控制屏幕，报告中对应项仍为 `BLOCKED`。

可加 `--device <已绑定设备ID>` 核对目标，`--timeout <秒数>` 设置每条请求的等待时间，默认 90 秒。只有用户明确允许操作系统设置时才加 `--control`。屏幕能力须已开启，处于自动模式且无障碍服务可用。脚本只允许启动 `com.android.settings`、滚动和返回。每一步都重新读树，核对前台应用、唯一活动窗口和可辨识的设置首页列表。锁屏、急停、需要手动确认、窗口切换或列表不明确时停止相关操作。不会点击控件、调整安全设置、发送短信或重做失败动作。

同一窗口内的文字刷新只记录在 `checks.afterCapture.sameContent`，不阻止后续核验。脚本根据新快照选择目标，核对同一列表项相对列表顶部的移动方向。标题折叠或展开时，如果应用窗口和列表左右边、下沿保持固定，也可通过列表上沿的移动方向确认滚动。

整页翻过后可能没有共同列表项。仅当同一列表内可辨认的多行项目全部更换、行布局也改变时，才会在重新核对新页面后执行原定的一次后向滚动。回到原来的项目和布局才确认这次往返。仅文字变化或整窗平移不能证明滚动，证据不足时停止，不重做动作。

标准输出只有一行脱敏 JSON。退出码 0 表示请求的检查均为 `VERIFIED`。未请求控制时该项为 `SKIPPED`。退出码 2 表示至少一项 `BLOCKED`，退出码 1 表示存在 `FAILED`。查看 `checks.control.steps` 可知哪些操作已通过后续观察。受阻或结果不明时不要重放动作。

截图由 Skill 留在系统临时目录下私有的 `oai-phone-smoke-trash-*` 目录，含敏感画面，仅供用户人工复核和清理。脚本校验 PNG 完整性与尺寸，不把截图写入仓库。报告不输出文件路径、设备标识、短信正文、号码或节点文字。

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
