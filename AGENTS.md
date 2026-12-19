## 代码规范

### 1. 路径引用

- 文件引用、模块导入、依赖路径一律使用相对路径，不得使用绝对路径；以项目根目录或当前文件所在目录为基准，确保跨环境可移植。

### 2. 测试与验证

- **Fast**：日常改动执行 `npm run test:fast`，按 git diff 智能执行关联模块测试与轻量静态门禁；无代码变动禁止重复全量编译。
- **PR**：发起最终 PR 前执行 `npm run test:pr`，覆盖直接/间接依赖模块、核心安全规则与契约兼容性。
- **Full / Build**：正式发布前执行 `npm run test:full` 做全量模块回归与 APK 完整性校验；推送 PR 后由 `Android APK Artifact` workflow 执行编译产物构建，默认不在本机重复全量编译。
- **CI**：严禁在 Agent 循环中轮询长时间 CI ， 设定后台异步任务或定时任务监控 CI 和审核评论；利用 Actions `concurrency` 自动终止旧 commit 的无意义构建。
- **Gradle 多模块过滤与强跑边界**：`--tests` 会作用于同一 `./gradlew` 命令中的全部测试任务，定向用例须与全量模块测试分开执行；`--rerun` 仅紧邻修饰前一个任务，多任务强跑须逐任务加 `--rerun`。
- **多语言环境与本机 JDK 边界**：`make bootstrap` 与本地验证须兼顾 Node 与 Python 开发依赖（`pyproject.toml` `[dev]`）；若本机默认 JDK 17 触发 `:app:testFullDebugUnitTest` 中 Robolectric SDK 36 用例报 `DefaultSdkProvider.java:170`（`requires Java 21`），属环境版本差异，本地拆分模块定向回归并如实说明，完整 SDK 36 回归交由 CI（Java 21）验证。

### 3. 通用开发约束

- **禁止伪造实现与死状态**：禁止空函数、立即重置的假异步管道、死变量；未接真实数据源须明确呈现未连接/空状态。
- **优先官方标准**：优先查看官方标准文档、搜索context7、参考现成项目实现，优先遵循官方文档标准或现成的第三方库实现，优先复用已实现的标准和代码，避免重复造轮子。
- **活文档治理规范**：
  - 审查结论发在 PR 评论，临时方案与进度放 Issue 或会话，**严禁向主分支提交 `docs/reviews/`、`docs/plans/`、`docs/reports/` 或 `YYYY-MM-DD-*.md` 流水文档**；
  - 只有改变长期架构、核心产品需求或跨端接口契约时，才原地更新现有活文档（[PROJECT.md](PROJECT.md)、[CONTEXT.md](CONTEXT.md)、`docs/prd/`、`docs/contracts/`、[TEST_INFRA.md](TEST_INFRA.md)）；废弃功能必须同步删掉对应文档段落；
  - 单份设计/契约文档保持精炼（建议不超过 300 行），避免过度防御式规格膨胀。
- **修改自测铁律**：修改完毕禁止未经测试直接汇报，必须通过自动化测试。
- **配置、脚本与版本声明对齐源码**：修改 `.env.example`、`Makefile`、`.github/workflows/*` 或文档版本徽章前，须对照 `apps/android/app/build.gradle.kts`、`pyproject.toml`、`plugins/rust-toolchain.toml`、`package.json` 核对变量名、相对路径解析基准目录与版本约束，且发布类 workflow 不得随意移除排队保护（`queue: max`）。

### 4. 源码与测试质量

- 按单一职责拆分。自有源码和测试每文件最多 500 行、每函数最多 50 行，圈复杂度最多 10，控制块最多嵌套 4 层。优先用提前返回、命名清楚的函数和现有模块降低复杂度。
- 统一命名、清理无用导入、消除模块循环依赖。中文字符串、标识符或业务分支在上方用简短中文注释说明用途。注释只描述当前代码，文件末尾不追加总结或留言。Android 用户文案继续使用资源文件。
- 捕获可以处理的具体异常，提供日志、回调或显式错误结果。禁止空捕获和无反馈的兜底，协程取消等控制信号继续传播。
- 测试通过公开入口验证输入、输出和可观察副作用。沿用真实的数据流，只替换不可控的外部边界。预期值来自业务契约，避免复制运行结果或断言私有实现。
- 改动后执行 `npm run lint` 并修复新增诊断。`make bootstrap` 安装工具并启用提交钩子，`npm run lint -- --all` 扫描全仓。钩子与 CI 按同一规则阻止新增违规和超长文件继续增长。发现历史违规时记录位置并按职责修复，先补齐既有行为验证。

### 5. 前端变动规范

- **用户未明确要求的设计禁止自行定义**：不得擅自增加数量上限、默认行为、额外交互或文案变更；实现与文档须可追溯到用户要求。
- 修改功能或重构底层前，先核对原界面、规格与行为测试；保留已有能力，不得擅自简化或替换导致降级。
- 既有 UI 文案仅可按用户明确要求或已确认规格修改，需求未涉及的文案保持原样。
- 文案按照安卓统一规范在 `apps/android/ui-resources/src/main/res/values/strings_*.xml` 中维护，避免直接在代码中硬编码。
- 受影响的原交互须纳入回归验证；未通过测试不得报告功能保留或修复完成。

## Git 提交规范

- 提交说明必须使用中文，格式 `<类型>: <简要描述>`（新增、修复、优化、重构、文档、清理等）。
- 源码修复、新增功能等任务使用独立 worktree 开发，完成后提 PR 合并到 `dev`；文档更新、轻量修改可直接提交 `dev`。
- 分支约定：`feature/*` 任务分支，`dev` 开发分支，`main` 主分支。

## Git 忽略规则

- 以下须加入 `.gitignore`：
  - **构建产物**：`node_modules/`、`**/build/`、`*.apk`、`*.aab`、`dist/`、`.gradle/`
  - **IDE**：`.idea/`、`.vscode/`、`*.swp`、`*.swo`
  - **环境与密钥**：`.env`、`.env.*`（允许 `.env.example`）、`keystore` 等
  - **系统/临时/覆盖率**：`.DS_Store`、`Thumbs.db`、`*.tmp`、`*.log`、`/logs/`、`/tmp/`、`*.lcov`、`/coverage/`、`/test-results/`
  - **工具链与第三方**：`/.toolchains/`、`/third_party/tailscale`、`.superpowers/`
  - **Agent 配置**：`/.codex/`、`/.claude/`、`/.codebuddy/`、`/.trae/` 等
  - **Android 本地配置**：`apps/android/local.properties`
- 新增文件或目录时确认归属，必要时同步更新 `.gitignore`。
- 仅针对仓库根目录的本地目录/空壳目录在 `.gitignore` 中必须加前导 `/` 锚定（如 `/oai-core/`、`/tests/`），防止全局误伤子模块目录。
