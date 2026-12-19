# Remote 协议与手机 Skill 回归

在项目根目录使用仓库指定的 Node.js 版本，按 [测试说明](../../TEST_INFRA.md) 准备依赖。

- `npm run lock:check` 核对固定上游源码与许可。协议基准为 [Remote 0.6.11](https://github.com/liguobao/ds-harness-remote/tree/fe8a6017e4cc4ce6c44ed4c0dd57485d17490cbc)。
- `npm run test:remote` 验证原版协议向量、控制连接续期、ACP 投影和媒体访问。固定测试通过只代表这些输入和行为兼容。
- `npm run test:phone-skill` 使用本机临时回环端口检查请求、身份绑定、结果分片、超时及关闭。测试数据与电脑的日常配置隔离。
- 真机使用 [oai-phone-control](../../integrations/skills/oai-phone-control/SKILL.md) 验证。对照手机实际界面、系统回执和操作结果，分别记录使用的 Agent、APK 版本、网络路径及后台状态。连接与待命取证见[验证指南](../../skills/verify-android-dsh-remote/SKILL.md)。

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
