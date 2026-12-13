# DSH Remote 固定互操作向量

来源为 [liguobao/ds-harness-remote v0.6.11](https://github.com/liguobao/ds-harness-remote/tree/fe8a6017e4cc4ce6c44ed4c0dd57485d17490cbc/packages/protocol/fixtures)。
`fixtures/crypto/v1/` 和 `fixtures/protocol/v1/` 对应上游 `packages/protocol/fixtures/` 下的同名目录。
全部文件逐字节复制，保留上游 README、输入和预期输出。上游根目录的 MIT 许可保存在 `LICENSE.upstream`。
`SHA256SUMS` 列出上述 26 个文件，`npm run lock:check` 校验清单本身、各文件摘要和目录覆盖。

## 执行范围

- `RemoteProtocolFixtureTest` 用 Android 实现执行 v1 清单的 13 套、136 条控制帧、账号及协商用例。
  包括 `connect.accepted` 的并发标识和超时范围，以及 `host.attention.signal` 的严格摘要格式。
  仅验证线协议，不对外声明提醒服务。
- `npm run test:remote` 使用上游原始协议代码执行清单其余 3 套、31 条模型共享、传输升级和二进制工作区用例。
  清单外另核对网关发现、ACP 图片及重放标记、大消息协商和二进制文件读取。通过只说明上游原文与样本一致。
- `NoiseIkChannelTest` 通过 `org.signal.forks:noise-java:0.1.1` 验证
  `Noise_IK_25519_ChaChaPoly_SHA256` 双方握手、prologue 与传输密文。
  确定性的临时密钥仅供测试入口使用，生产入口使用库生成的随机密钥。

所有密钥、token、账号和设备标识均为上游公开的合成测试材料，禁止用作运行身份。
本目录测试不覆盖真实手机、远端部署或四条实际网络路径。
