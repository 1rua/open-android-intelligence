# 固定 Remote 原文回归

项目根目录执行 `npm run test:remote`，覆盖 ACP 投影三项观察、媒体原文与真实文件系统四项回归，
原工具互通的准备顺序与失败传播，以及上游原协议的独立向量。需要 Node 24.18.0 和已安装的
`tools/remote-interop`、`tools/remote-server`、`integrations/oai-android-mcp` 依赖。
媒体覆盖 Codex 工作区 stat/分块、路径与符号链接隔离、ACP 原客户端 scope、Harness attachment 和 Codex 图片身份；
不连接真实后端。`fixtures/media-upstream/source.json` 登记全部原文与原始许可，来源门禁逐字节核对 SHA-256、
Git blob 与目录清单；固定原文不参与本项目 TypeScript 编译，本仓库 TypeScript 准备器与门禁仍参与类型检查，
JavaScript 探针则由实际 Node 测试执行。

## 版本核对与互通范围

固定 `liguobao/ds-harness-remote` 正式版 `v0.6.11`，发布提交为
`fe8a6017e4cc4ce6c44ed4c0dd57485d17490cbc`。本次核对的主线提交为
`266583c2c0d40cf26b303ad27ff0345630802d70`。仓内 108 份登记原文中，104 份与主线逐字节相同。
另外 4 份仍保留正式版原文，主线差异如下。

- `packages/plugin/src/acp/virtual-harness.ts` 将会话、历史、提示词和远程调用路由拆到独立模块。
- `packages/client-core/src/codex-client.ts` 与同目录 `index.ts` 增加 Codex 子代理活动信息及相关导出。
- `packages/p2p/src/rtc-data-channel.ts` 在 P2P 路径及两端候选类型已确认时停止重试连接统计。

两份快照的[协议样本清单](../../apps/android/gateway-client/src/test/resources/dsh-remote/SHA256SUMS)中，26 个文件（含许可）逐字节相同。
设备和工作区发现入口、原生会话工具及账号授权接口的源码未变。手机主动推送沿用原会话的
Harness、ACP `session/prompt` 和 Codex `turn/start`。上游 `push-target-client.ts` 负责注册推送唤醒令牌。
主线另有配对失败提示、后端可用性复查和子代理通知标题等调整。互通测试仍以正式版为准。

`../remote-interop/release-fixtures/source.json` 保存 npm 包完整性摘要与主线核对点。
`npm run lock:check` 核对各来源清单、协议样本、Git 对象和分发许可。

`OriginalPluginHostInteropTest` 默认执行固定客户端源码，以隔离 Server 和 Android 测试 Host
完成 Relay、Noise 握手、工具发现和任务操作。指定 `OAI_DSH_REMOTE_ENTRY` 指向已安装的
正式包 `dist/index.js`，并设置 `OAI_REQUIRE_INSTALLED_DISCOVERY=1`，会额外启动原生
`ClientModeRuntime`，让它用测试注册身份、内存信任记录和已握手连接完成设备及工作区发现。
该流程不读取用户账号凭据。仅设 `OAI_RUNTIME_VERIFY_ONLY=1` 的安装版探针使用隔离 RPC，
只验证入口、工作区、退役任务回查和长回执读取。

`upstream-protocol.test.mjs` 用官方原文执行模型共享、传输升级和二进制工作区三套向量，
并核对清单外的网关、ACP、大消息和二进制读样本。Android 控制、账号和协商用例见
[协议向量说明](../../apps/android/gateway-client/src/test/resources/dsh-remote/README.md)。

手机原生工具至 Kotlin 门面与控制总线使用 `npm run test:phone-mcp:interop`，见
[MCP 说明](../../integrations/oai-android-mcp/README.md)。PR/Full 运行该互通；Fast 只运行 Node 单元回归及本目录原文测试。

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
