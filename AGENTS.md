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
| 未派发的原稿应可编辑。投递结果未知时按原请求查证，只有当前通道明确查无记录才可重发。正文隐藏、通道缺失或已切换都不能据此重发 | `MessageOutcomeQuery.queryReceipt`、`ConversationFailureMirrorTest`、`WorkbenchAttachmentOutcomeTest`、`WorkbenchNativeAttachmentReceiptTest` 和[日常选测](tools/test_smart_test.py) |
| 提问卡、历史和助理同步只保留已确认的普通答案。敏感选项和自填内容仅用于作答，题目敏感性变化时丢弃该题草稿，全敏感问卷仍保留确认状态 | `AgentQuestionCard.answered`、`AgentQuestionCardViewTest`、`AssistantQuestionProtocolTest`、`RemoteQuestionInboxTest`、`HarnessQuestionHistoryTest` |
| 逐轮核对终态先到、回显缺失和多次重开。不同请求或原生轮次即使同文也要保留。折叠历史按请求号定位时，先排除其他会话、发送方及冲突归档，再判断是否唯一 | `WorkbenchHistoryWindow.selectRecent`、`WorkbenchProgressiveHistoryTest`、`AcpDeliveryTimelineInteropTest`、`TimelineReconciliationTest`、`WorkbenchAcpTimelineIdentityTest` |
| 开场清单不得隔开首问与回答。跟随最新消息时，发送后要在回复到达前检查新提问仍然可见，保留手动翻阅历史的位置 | `AcpPiStartupInteropTest`、`WorkbenchReadingContinuityUiTest`、`WorkbenchScrollToLatestTest` |
| 中英文提示按业务归属放入对应资源文件，保留失败原因 | [资源校验](tools/check_string_resources_integrity.py)、`StateViewsTest`、`WorkbenchSendPersistenceTest` |
| [真实会话验收](TEST_INFRA.md)须核对目标、保留原稿、原会话续发和独立查档。恢复前核实后台开关，清理失败时保留原始错误 | [流程反例](tools/e2e/test_real_agent.py)、[菜单与开关](tools/e2e/test_real_checks.py)、[进程诊断](tools/e2e/test_real_process.py)和[命令选测](tools/test_smart_test.py) |
| 重连回放、实时事件和输入框操作应在同一线程更新工作台，运行期持久化留在后台。显式选择会话时，先完成选择再发布工作台 | `WorkbenchPersistenceThreadTest`、`RemoteRuntimeDiagnosticsTest` 和[退后台与锁屏验收](tools/e2e/real_agent.py) |
