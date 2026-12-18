# Open Android Intelligence (OAI) 活文档索引

本索引仅收录仓库现行有效的**活文档**。所有跨文档引用一律使用相对路径。

> [!IMPORTANT]
> 仓库现行架构为 **DSH Remote**。所有过程文档（`reviews/`、`plans/`、`reports/`）及历史 ADR、阶段性规格、旧版指南均已归档出主工作区，历史背景请通过 Git 历史（`git log`）查阅。

---

## 1. 根目录核心活文档

| 文档 | 定位与核心内容 |
| --- | --- |
| [README.md](../README.md) | 中文项目主页：功能介绍、快速连接步骤与本地构建指令 |
| [README.en.md](../README.en.md) | English README: overview, quick start, and local setup |
| [AGENTS.md](../AGENTS.md) | 全仓唯一 AI 工程规范、代码质量约束、测试约定与 Git 提交/忽略规则 |
| [CLAUDE.md](../CLAUDE.md) | 指向 [AGENTS.md](../AGENTS.md) 的精简说明（不维护重复副本） |
| [PROJECT.md](../PROJECT.md) | DSH Remote 三端架构、26 个 Android 模块拓扑与本机安全边界 |
| [CONTEXT.md](../CONTEXT.md) | 核心领域词汇表与统一术语边界 |
| [DESIGN.md](../DESIGN.md) | Material Design 3 色彩、动效、交互与布局设计规范 |
| [TEST_INFRA.md](../TEST_INFRA.md) | 三级测试调度（`test:fast`/`test:pr`/`test:full`）、CI 影响图与专项质量门禁 |

---

## 2. `docs/` 现行活文档

### 2.1 产品需求文档（`docs/prd/`，共 4 份核心 PRD）

| 文档 | 模块范围 |
| --- | --- |
| [prd/README.md](prd/README.md) | 产品需求文档索引与范围说明 |
| [PRD-01](prd/PRD-01-onboarding-and-remote-connection.md) | 新手引导、账号连接与多端发现 |
| [PRD-02](prd/PRD-02-multi-agent-conversation-workbench.md) | 多助手对话工作台与多媒体交互 |
| [PRD-03](prd/PRD-03-default-digital-assistant-and-screen-circle.md) | 系统默认数字助理与跨应用圈屏提问 |
| [PRD-07](prd/PRD-07-settings-personalization-and-maintenance.md) | 设置中心、外观个性化、配置备份、双渠道更新与脱敏日志 |

### 2.2 接口契约与开发指南（共 4 份）

| 文档 | 类别 | 维护说明 |
| --- | --- | --- |
| [oai-control-rpc-v1.md](contracts/oai-control-rpc-v1.md) | 接口契约 | 手机 Virtual Host `phone-capabilities` 控制 RPC、CLI 与回执契约 |
| [conversation-history-content-revision-v1.md](contracts/conversation-history-content-revision-v1.md) | 接口契约 | 会话历史内容修订同步契约 |
| [app-update-release-v1.md](contracts/app-update-release-v1.md) | 接口契约 | Android App 更新发布元数据契约（由 `apps/android/tools/test_app_release_metadata.py` 校验） |
| [android-i18n.zh-CN.md](guides/android-i18n.zh-CN.md) | 开发指南 | `:ui-resources` 国际化资源规范、占位符规则与双门禁说明 |

---

## 3. 活文档治理约定

1. **禁止过程文档入库**：审查结论发在 PR 评论，临时方案与进度放 Issue 或会话，严禁向主分支提交 `docs/reviews/`、`docs/plans/`、`docs/reports/` 或 `YYYY-MM-DD-*.md` 流水文档。
2. **原地更新与同步删减**：仅在改变长期架构或跨端接口契约时，原地更新现有活文档；功能废弃时必须同步删除对应文档段落。
3. **保持精炼与相对路径**：单份设计或契约文档建议不超过 300 行，避免过度防御式规格膨胀；跨文档互链一律使用相对路径。
4. **历史文档查阅方式**：如需追溯历史 ADR、早期设计与阶段性验收记录，请使用 `git log` / `git show` 在 Git 历史中检索。
