# 固定上游 Remote Server 回归夹具

这里保留Remote `v0.6.11` 的固定提交 `fe8a6017e4cc4ce6c44ed4c0dd57485d17490cbc` 的最小 Server/Gateway/Store 与协议依赖源码，
原文按 SHA-256 核对，许可证随包保留。仅用于隔离网络回归，不进入 Android 生产包，不维护上游分叉。
Node 加载器只连接原文模块和官方 ws/zod 依赖，不改服务端版本判断、连接替换、转发或校验逻辑。

```sh
npm ci --prefix tools/remote-server
node --experimental-vm-modules tools/remote-server/fixed-server.mjs
```

进程输出一行本地临时地址与测试专用账号，测试关闭 stdin 后停止，临时状态安全移到忽略回收区。
Android 测试通过固定 Server 的真实 HTTP/Control WS 验证 Noise、版本协商和多 Client 隔离。
真实手机、真实 Host、四网络路径和部署验收仍单列。

OAI 设备注册与 Control hello 均声明 Remote 兼容版本 `0.6.11`。手机门面另用
`implementationVersion` 报告本项目版本，来自 `apps/android/app/version.properties`。
上游 Server 按 Host 版本决定是否转发 Relay 选择，并在支持并发连接时返回
`parallelConnections: true`。`npm test --prefix tools/remote-server` 对照当前兼容版本、
历史 `+oai.android` 标记以及不满足版本格式的 `oai-android`。
