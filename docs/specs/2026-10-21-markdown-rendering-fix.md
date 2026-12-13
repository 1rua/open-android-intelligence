---
status: accepted
date: 2026-10-21
title: 对话消息 Markdown 渲染与交互修复：链接、公式、任务列表、嵌套、HTML、逐条复制
refines:
  - 2026-08-29-android-conversation-assistant-ui-design.md
  - 2026-09-18-conversation-session-ui-completion-spec.md
authorization: 2026-10-21 用户直接要求修复移动端对话 Markdown 渲染与点击交互，并新增单条消息复制
---

# 对话消息 Markdown 渲染与交互修复

## 1. 范围与硬约束

- **只改渲染层**：`apps/android/conversation-ui` 的 Markdown 模型、解析器、行内渲染、Compose 视图与
  `MessageTimeline` 的消息操作区；不改 Gateway 协议、消息存储、发送链路与任何后端。
- **不替换渲染引擎**：继续使用项目自研的 Markdown 解析器 + Compose 视图，不引入 Markwon/CommonMark
  等第三方 Markdown 引擎；公式排版用本地 KaTeX（见 §4.4）。
- **不联网**：公式 WebView 只能读 `assets/katex/`，禁止任何网络请求与 URL 跳转。
- **失败兜底**：公式排版不可用时，界面直接显示完整 LaTeX 原文。
- **保持既有守卫**：`noVpnSurfaceCheck` 等静态门禁、`MaterialTokenGuardTest` 与全部既有 Compose 测试继续通过。

## 2. 现状诊断

在 Pixel 尺寸模拟器（1080×2400 / 420dpi，Android 15）上对修复前构建取证，同一段探针 Markdown 的表现：

| # | 用户可见现象 | 证据 | 根因 |
|---|---|---|---|
| 1 | `[文本](url)` 有链接样式但点击无反应；`<https://…>` 把尖括号原样显示、裸链接不变蓝 | `before-light.png` 第 1 段 | 行内渲染只做了样式，没有注册 Compose 链接注解；没有识别自动链接 |
| 2 | `$E=mc^2$`、`$$\int…$$` 原样显示，`$` 还会把整段拆行 | `before-light.png` 第 2 段 | 解析器完全没有数学公式概念，`$` 被当普通字符 |
| 3 | `- [x]` / `- [ ]` 显示成字面方括号 | `before-light.png` 第 3 段 | 列表项模型没有任务状态字段 |
| 4 | 多级列表全部顶格、有序子项与父项同级；`>>` 把 `>` 原样显示 | `before-light.png` 第 4、5 段 | 列表只记录文本不记层级；引用是单层扁平解析 |
| 5 | `<kbd>`、`<sub>`、`<sup>`、`<mark>` 被转义成字面文本 | 探针页 HTML 段（修复前截图下半屏） | 行内解析把 `<` 一律转义，没有安全白名单 |
| 6 | 每条消息没有复制入口，长按只能选当前屏幕可见文字 | 修复前全部截图 | `MessageTimeline` 没有消息级操作 |

同时，修复过程中用 Chrome 调试协议复核公式尺寸时发现第 7 个隐藏缺陷：公式 WebView 关闭了
`useWideViewPort`，`visualViewport.scale≈0.381`（= 1/2.625），公式实际只画到预期字号的 1/2.6，
而占位又按 density 放大，表现为「占位很大、公式很小」。该缺陷在首轮截图验收中被拦下并已修复（§4.4）。

> 对照截图见 `assets/2026-10-21-markdown-rendering/`：`before-light.png`、`after-light.png`、
> `after-dark.png`、`after-copy-feedback.png`。

## 3. 模型与解析

### 3.1 块模型（`markdown/MarkdownModel.kt`）

- `TimelineBlock.Blockquote` 从「一行文本」改为 `blocks: List<TimelineBlock>`，引用内部可再放段落、
  列表、代码块，从而支持任意层级递归。
- `MarkdownListItem` 增加 `level`、`taskState`、`number`；`taskState = NONE/UNCHECKED/CHECKED`，
  有序列表的 `number` 由解析器按层级计数，不在视图层猜。
- 新增 `TimelineBlock.MathBlock(latex, isComplete)` 与 `TimelineBlock.DetailsBlock(summary, blocks, isOpen, isComplete)`；`TableAlignment` 独立成枚举。

### 3.2 列表与引用（`markdown/MarkdownParser.kt`）

- **缩进宽度自适应**：先收集本段所有列表行的缩进，取最小正差作为「一级缩进」（两空格、四空格、
  Tab 都能识别，兜底 2），`level = (offset + step/2) / step`，上限 6 级。
- **任务项**：`^\[([ xX])\]\s*(.*)$` → `taskState`，`- [X]` 与 `- [x]` 等价。
- **有序编号**：按层级维护计数器，出现更浅层级时重置更深层级，`1.` 可续写也可重复。
- **引用递归**：逐行剥掉一层 `>` 后重新走「块解析」，因此 `>>` 天然得到两层 `Blockquote`，
  代码围栏在引用里也能正确闭合（围栏正则按行锚定，不会被外层提前吞掉）。
- **解析必须前进**：`$$` / `\[` 内容为空（例如单独一行 `$$` 或 `\[`）时按普通段落消费，绝不让游标停滞；
  闭合后还有正文的 `$$x$$ tail` / `\[x\] tail` 降级为行内公式，不会吞掉后续标题；`\[链接](url)` 等合法方括号转义与 `\\]` 不误判为块级公式。
- **深度预算**：引用递归最多 8 层，超出部分去掉剩余 `>` 后扁平化为段落，避免超长 `>>>>…`
  打爆调用栈；Compose 视图递归因此也有上界。
- 流式输出时未闭合的 `$$` / `\[` 标记为 `MathBlock(latex, isComplete = false)`：保留块级结构且不暴露原始定界符，但在流式未闭合期间仅轻量展示等宽原文，闭合或流式结束后才提交 KaTeX 渲染；围栏代码与引用同理，不会吞掉整段正文。
- **折叠块（`markdown/MarkdownDetailsParser.kt`）**：仅识别块级 `<details>` / `<details open>` 与内部首段 `<summary>...</summary>`（单行/跨行、带或不带前置空行、省略 `<summary>` 时使用资源默认标题），忽略其他属性且不引入任意 HTML/脚本执行面；支持完整嵌套 Markdown 与嵌套 `<details>`（深度上限 8 层）、流式未闭合平滑展示不暴露原始标签，并严格隔离围栏代码块与行内代码中的标签。

### 3.3 行内解析（`markdown/MarkdownInline.kt`）

- **安全链接**：只接受 `http/https/mailto/tel`，`isSupportedLinkUrl` 统一判定；不支持的 scheme
  退化成可读文本，不产生可点击注解。
- **链接注解**：使用 `LinkAnnotation.Clickable(tag, styles, linkInteractionListener)` +
  `AnnotatedString.Builder.addLink`，由 Compose `Text` 原生命中测试处理点击，不自己写
  `pointerInput` 命中逻辑；回调在语言层注入，测试可断言。
- **自动链接**：`<https://…>`、`<user@example.com>`（转 `mailto:`）与裸 `https://…` 都识别；
  裸链尾部的中文标点、右括号会被裁掉（`，。；：！？、）》】` 等）。
- **数学占位**：`$…$`、`$$…$$`、`\(...\)`、行内 `\[...\]` 生成 `MarkdownInlineMathSpan(id, latex)`，正文里替换为
  inline content 占位；货币写法 `$5`、`$10`、孤立反斜杠转义与 `\\(x\\)` 不误判，代码块与行内代码完全隔离，强调标记扫描视行内公式为不可穿透原子。
- **安全 HTML 白名单**：`a/strong/b/em/i/u/s/del/strike/code/kbd/mark/small/sub/sup/br/span`，
  逐标签映射样式；`<a href>` 走同一套链接校验；`<script>`、`<img>` 等不在白名单一律按文本显示。
- **实体解码**：命名实体（`&nbsp; &amp; &lt; &gt; &quot; &copy;` 等）与数字实体统一解码，
  上限 12 个字符防止把长串误当实体。
- **强调**：`**粗**`、`*斜*`、`***粗斜***`、`~~删除~~` 用「配对标记 + 跳过代码段」的扫描，
  收尾标记不会落在成对反引号内部；裸链接也只扫描当前行内范围，遇到 `*`/`~` 等强调标记即停止。

## 4. 渲染与交互

### 4.1 统一行内文本（新增 `markdown/MarkdownInlineText.kt`）

段落、标题、引用、列表项、表格单元格、任务项全部走同一个 `MarkdownInlineText`：
构建 annotated string → 为数学公式建 `InlineTextContent` → 流式光标用 inline content 追加 →
外层 `SelectionContainer` 允许长按选择。链接默认用 `LocalUriHandler.openUri` 打开系统浏览器，
失败时 Toast「无法打开链接」，不静默失败。

### 4.2 任务列表与嵌套列表（`markdown/MarkdownViews.kt`）

- 复选框用 Material `Icons.Filled.CheckBox` / `CheckBoxOutlineBlank`，`contentDescription`
  为「已完成」/「未完成」；已完成项文字加删除线并使用弱化颜色。
- 每级缩进 `Dimensions.ListIndent`（16dp），标记列宽 `Dimensions.ListMarkerWidth`（20dp），
  不再用魔法数字；一级实心点、更深层级空心点，有序项显示解析出的序号。

### 4.3 多级引用与折叠块

`MarkdownBlockquoteView` 递归渲染，左侧竖线透明度随层级 `0.85 - depth*0.18` 递减，内容逐级内缩；
引用内段落使用 `onSurfaceVariant` + 斜体，和正文区分但不抢注意力。

`MarkdownDetailsBlockView`（`markdown/MarkdownDetailsView.kt`）复用 `M3ExpandableExpressiveCard`、`ExpandableRegion`、`rememberExpandChevronRotation` 与 `LocalMotionPolicy` 动效策略呈现 `<details>` / `<summary>` 折叠卡片：默认按 `isOpen` 初始化展开态，缺省 `<summary>` 消费 `ui-resources` 字符串资源，同条消息内多个或嵌套折叠块各自独立维护展开状态，主 App 会话与数字助手浮层共用同一渲染路径。

### 4.4 数学公式（`markdown/MarkdownMath*.kt` + `assets/katex/`）

- **离线 KaTeX 0.16.22**（MIT）：`katex.min.js`、`katex.min.css`、20 个 woff2、LICENSE、
  带逐文件 SHA256 的 README，共约 548 KiB；`loadDataWithBaseURL("file:///android_asset/katex/", …)`。
  应用启动时按进程隔离 WebView 数据目录，主进程使用默认目录。
- **单实例复用离屏渲染与内存/磁盘二级持久缓存**：同一窗口（主会话、气泡会话、数字助手浮层）至多创建并复用 **1 个** 离屏 `WebView`（只加载一次离线壳页面，后续通过 JS `window.__oaiRenderMath` 原地重排并通过 `postVisualStateCallback` 抓取透明背景 `ImageBitmap` + 像素非空自检）；渲染结果写入进程内 L1 内存 LRU 缓存（最多 256 条 / 24 MiB）并异步原子落盘至应用缓存目录 L2 持久缓存（最多 1024 条 / 32 MiB，PNG + 逻辑尺寸头，主进程与 `:assistant` 进程并发安全共享）。切换/重载历史会话、App 冷重启或跨数字助手查看已渲染公式时直接命中缓存展示，不再重复触发 WebView 实时重排，同时合并同 key 并发请求；列表视图树统一使用 Compose 原生 `Image` 绘制（块级窄公式居中、超宽公式走原生 `horizontalScroll`），避免列表中同时挂载十几个独立 `WebView` 阻塞主线程与远程心跳。
- **流式防抖与未闭合轻占位**：未闭合块级公式（`isStreaming && !isComplete`）与未闭合行内公式零 WebView 渲染开销，先轻量展示原文；流式期间高频变更通过防抖合并，窗口脱离时自动销毁共享 `WebView`。
- **安全**：`blockNetworkLoads=true`、`allowFileAccess=false`、`allowContentAccess=false`、
  `allowFileAccessFromFileURLs=false`、`allowUniversalAccessFromFileURLs=false`（assets 在关闭
  文件访问后仍可读）、全部 URL 跳转拦截、不注册 `JavascriptInterface`、`trust` 回调一律拒绝外部访问；
  LaTeX 源码经 JS 字符串转义后注入。
- **深浅色**：缓存键包含前景色与密度，深浅色切换时复用同一共享 `WebView` 按新配色重排并缓存，不销毁重建 `WebView`。
- **失败兜底**：WebView 创建失败、KaTeX 初始化或排版失败、4 秒内未完成或离屏抓图为空时，静默展示等宽 LaTeX 原文，不显示任何报错文案；行内公式源码随正文自然换行。

### 4.5 单条消息复制（`workbench/MessageTimeline.kt`）

- 有正文的用户气泡在气泡下方右侧、助手消息在元信息下方，各有一个「复制」按钮
  （图标 + 文字，触摸目标不小于 `Dimensions.MinimumTouchTarget`），不遮挡正文；
  仅附件、正文为空的消息不显示复制入口。
- 点击写入系统剪贴板的是**消息原始文本**（含 Markdown 源码，公式保留 LaTeX），不是渲染后的可见文字。
- 反馈内联完成：按钮立即变为「✓ 复制成功」并高亮 1.6 秒后恢复，不弹 Toast/Snackbar
  （实拍见 `assets/2026-10-21-markdown-rendering/after-copy-feedback.png`），因此在
  `WorkbenchScreen`、`FloatingConversationPanel`、`BubbleConversationActivity` 三个宿主里行为一致；
  反馈区域带 `liveRegion = Polite`，读屏用户也能听到状态变化。
- 反馈状态按消息身份保存，并按点击次数重新计时：流式追加正文不会提前清掉提示，连续点击也会
  重新显示完整的 1.6 秒。

## 5. 验收与测试

| 验收项 | 自动化 | 设备实机 |
|---|---|---|
| 链接可点击、打开系统浏览器 | `MarkdownInlineTest`：链接注解存在、回调触发、scheme 白名单 | 点击 OpenAI/自动链接/裸链均跳到 Chrome |
| 行内与块级公式 | `MarkdownMathTest`（HTML、转义、缓存、尺寸解析）及不可用和超时兜底测试 | 主 App 与系统助手同时显示行内公式、积分和矩阵 |
| 任务列表 | `MarkdownParserNestedTest` 状态与层级；`MarkdownInteractionComposeTest` 复选框语义 | 勾选/未勾选图标、删除线 |
| 嵌套列表 | `MarkdownParserNestedTest` 2/4 空格、编号重启、流式前缀 | 三级缩进逐级 +16dp，有序子项对齐 |
| 多级引用 | `MarkdownParserNestedTest` 三层引用、引用内代码围栏 | 三条级联竖线、无裸露 `>` |
| HTML 白名单 | `MarkdownInlineTest` 键帽/上下标/高亮、危险标签按文本 | `Ctrl`+`C` 键帽、H₂O 下标、x² 上标、高亮底色 |
| 逐条复制 | `MarkdownInteractionComposeTest` 剪贴板内容、流式更新下反馈保持 | 点击变「复制成功」，1.6s 恢复，剪贴板为原文 |
| 解析健壮性 | `MarkdownParserNestedTest` 覆盖空 `$$`、`$$x$$ tail`、2000 层 `>`、首项缩进异常 | 设备探针无卡顿 |

- 纯 JVM/ Robolectric：`cd apps/android && ./gradlew :conversation-ui:testDebugUnitTest`（49 个测试类、414 个用例）
- 静态门禁：`./gradlew noVpnSurfaceCheck`
- 设备证据：`tmp/screens/probe-fixed-*.png`（对话内验证产物，不提交）；仓库内长期对照见
  `assets/2026-10-21-markdown-rendering/`。

## 6. 已知取舍与后续项

1. **占位尺寸与非线性字体缩放**：Android 14 起支持非线性字体缩放，`Density` 的 px→sp 转换与
   Compose `PlaceholderSpan` 内部的线性换算并不互逆；在 `fontScale` 很大时，公式占位可能比实际
   内容偏大，表现为多余空白或提前换行。行内公式的**内容**始终由 WebView 实测尺寸决定，不会被裁剪；
   后续可改用与正文像素字号一致的 `em` 占位或等待 Compose 上游修复。
2. **共享离屏渲染与位图缓存（2026-12 已优化）**：已从「每公式一个 WebView」重构为窗口级单实例复用离屏 `WebView` + 进程级轻量 `ImageBitmap` LRU 缓存，消除多公式并发挂载与流式逐字重建 `WebView` 引发的卡顿。
3. **任务项读屏语义**：复选框是 Compose 图标 + `contentDescription`，TalkBack 能读出完成状态，
   但 uiautomator 里 `checkable=false`；后续可给整行加 `stateDescription`/`toggleable` 语义。
4. **键帽与高亮视觉**：`<kbd>` 与 `<mark>` 目前底色接近，后续可给键帽加圆角描边以区分。
5. **深色切换瞬间**：公式 WebView 会重建，尺寸不闪但内容有 1–2 帧空白；如需零闪，
   可改为复用 WebView + CSS 变量换色。
6. **静态令牌守卫范围**：`MaterialTokenGuardTest` 目前只扫描 `app` 模块，`conversation-ui`
   新增的 dp/sp 依赖人工审查；后续可把该守卫扩展到本模块。
