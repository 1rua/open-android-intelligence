# 工程约定

- 使用相对路径。功能改动从 `dev` 建独立工作树和 `feature/*` 分支，合并由用户完成。仅暂存本次文件，提交说明用中文 `<类型>: <简述>`。
- 修改后运行 `npm run lint` 与 `npm run test:fast`，正式 PR 前运行 `npm run test:pr`。发布前做完整回归。范围、环境与排错见[测试说明](TEST_INFRA.md)。异步跟进 CI，避免重复构建。
- 修改脚本、环境、工作流或版本声明时，核对 [Android](apps/android/app/build.gradle.kts)、[Python](pyproject.toml) 和 [Node](package.json) 的实际变量、路径和版本。保留发布排队保护。
- 按职责拆分，修复历史问题前先用公开入口验证已有行为和副作用。只替换不可控的外部边界，按契约判断结果。业务分支、中文标识和字符串上方写简短中文注释。
- 只捕获能处理的错误，保留取消信号，失败须可见。未接入数据时明确呈现。保留已有能力、交互和文案，未经确认不增加限制或默认行为。Android 文案使用[字符串资源](apps/android/ui-resources/src/main/res/values/)，原交互回归通过后再报告保留。
- 架构和跨端行为以[项目说明](PROJECT.md)和[现行契约](docs/contracts/)为准。长期需求变更原地更新[活文档](docs/README.md)，评审结论放 PR，进度放 Issue 或会话。手机验收从[真机抽查](tools/remote/README.md#真机抽查)进入。

| 验收规则 | 自动检查 |
| --- | --- |
| 新增或修改 App 单测时，在[回归清单](apps/android/ci/app-regression.txt)登记测试类并核对日常 PR 实际执行的用例 | [选测覆盖](tools/test_ci_android_planning.py)和[工作流参数](tools/test_smart_test.py) |
| 新工作树用 `npm run agent:status` 核对工具链，Android 验证共用同一把锁 | [工作树与锁测试](tools/test_developer_quality.py) |
| 新会话只展示后端确认的选项，读取目录不应额外创建会话。断线或重启后，创建结果未知的原稿不得另建 | `RemoteDraftReconnectTest`、`RemoteDraftSnapshotTest`、`WorkbenchFailedDraftRetryAndGuardTest`、`EncryptedMirrorRecoveryTest` |
| 未派发的原稿应可编辑。投递结果未知时先按原请求查证，查不到通道不能当作查无消息 | `ConversationFailureMirrorTest`、`WorkbenchAttachmentOutcomeTest`、`WorkbenchNativeAttachmentReceiptTest` |
| 逐轮核对实时回复与历史，覆盖终态先到、回显缺失和多次重开。明确不同的请求或原生轮次即使同文也要分别保留 | `AcpDeliveryTimelineInteropTest`、`TimelineReconciliationTest`、`WorkbenchAcpTimelineIdentityTest` |
| 开场清单不得隔开首问与回答。跟随最新消息时，发送后要在回复到达前检查新提问仍然可见，保留手动翻阅历史的位置 | `AcpPiStartupInteropTest`、`WorkbenchReadingContinuityUiTest`、`WorkbenchScrollToLatestTest` |
| 中英文提示按业务归属放入对应资源文件，保留失败原因 | [资源校验](tools/check_string_resources_integrity.py)、`StateViewsTest`、`WorkbenchSendPersistenceTest` |
| [真实会话验收](TEST_INFRA.md)聚焦前复核落点，写入前核对原稿和唯一焦点，点选候选前核对筛选词。首发确认空白页，续发确认上轮回复或已绑定的选中会话，电脑、工作区或轮次冲突时停止。恢复前核实后台开关，回到原会话续发并独立查档 | [目标与原稿](tools/e2e/test_real_targets.py)、[流程反例](tools/e2e/test_real_agent.py)、[菜单与开关](tools/e2e/test_real_checks.py) |
| 验收中断后停止派发。恢复设备、关闭服务失败时保留首因与取消状态，只补充脱敏诊断 | [设备恢复](tools/e2e/test_recovery_cleanup.py)、[进程与中断](tools/e2e/test_real_process.py)、[查档](tools/e2e/test_real_checks.py) |
| 新增验收测试时区分离线自测和设备场景。日常自测不连接手机，即使本机已开启真机验收 | [统一入口](tools/e2e/offline.py)和[本地及两条 CI 的选测回归](tools/test_smart_test.py) |
| 重连回放、实时事件和输入框操作应在同一线程更新工作台，运行期持久化留在后台。显式选择会话时，先完成选择再发布工作台 | `WorkbenchPersistenceThreadTest`、`RemoteRuntimeDiagnosticsTest` 和[退后台与锁屏验收](tools/e2e/real_agent.py) |
