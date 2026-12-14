---
<<<<<<< HEAD
status: proposed
=======
status: accepted
>>>>>>> 4f8e1227a82f0f337825dda409d3b1ee2ba95dc3
date: 2026-12-13
title: Android 前端 UI 全面重构至官方最新 Material Design 3 Expressive 规格与路线图
supersedes:
  - 2026-11-23-android-m3-expressive-motion.md
related_adr:
  - ../adr/0049-default-to-android-12-dynamic-color-with-brand-fallback.md
---

# Android 前端 UI 全面重构至官方最新 Material Design 3 Expressive 规格与路线图

<<<<<<< HEAD
> **状态声明**：本文档记录已完成对齐的重构目标规格、源码级现状审计与分阶段实施蓝图（`status: proposed`），**尚未进入源码修改阶段**。所有现状数据与行号均来自 2026-12-13 对 `dev` 分支的直接源码核查。
=======
> **实施状态**　20 项工作按 Phase 0 至 Phase 5 统一在 [PR #337](https://github.com/1rua/open-android-intelligence/pull/337) 交付。第 1 节记录迁移前的基线 `43ac649c`。[设计规范第 7 节](../../DESIGN.md#7-代码映射自动化守卫与现状对齐清单) 列出当前代码与验证入口。
>>>>>>> 4f8e1227a82f0f337825dda409d3b1ee2ba95dc3

---

## 1. 背景与源码级合规审计实证

当前 Android 客户端 UI 相关主源码共 **379 个 Kotlin 文件（92,302 行）**、单元测试 **355 个文件（94,242 行）**、真机测试 8 个文件（不含独立进程 `:assistant-holder` 的 37 个主文件与 29 个测试文件）。依赖停留在 `androidx.compose:compose-bom:2024.12.01`（Compose `1.7.6` / Material 3 `1.3.1`），尚未接入官方 Material 3 Expressive（`material3 1.4+ / 1.5.0`）与 `material3-adaptive`。

在旧版 `material3 1.3.1` 基础上，代码库逐步演化出大量**绕过官方组件手绘控件（Primitive Bypass）**与**规范—代码漂移（Spec–Code Drift）**，导致实际交互手感显著偏离标准 Material Design 3：

| 审计维度 | 实测问题与典型源码位置（相对路径） | 偏离官方 MD3 之处 |
| --- | --- | --- |
| **1. 非标准按压缩放（Press Scale）** | [Interaction.kt](../../apps/android/conversation-ui/src/main/kotlin/com/openandroidintelligence/conversation/components/Interaction.kt) (`bouncyClickable`, L38-L67，使用已不推荐的 `Modifier.composed` 并做 `0.95f`/`0.97f` 缩放，被 11+ 业务文件直接调用)；[AssistantDragHandle.kt](../../apps/android/assistant-holder/src/main/kotlin/com/openandroidintelligence/assistant/AssistantDragHandle.kt) (L98-L103 硬编码 `0.98f`) | MD3 按压反馈由 **State Layer + Ripple**（及 M3 Expressive 官方 **Shape Morphing**）表达，而非 iOS 风格的整块缩放内收 |
<<<<<<< HEAD
| **2. 自绘假 MD3 按钮与卡片** | [M3MorphingButton.kt](../../apps/android/conversation-ui/src/main/kotlin/com/openandroidintelligence/conversation/components/M3MorphingButton.kt) (376 行，`Box` + `0.95f` 缩放 + 整数百分比圆角 `32%`)；[M3ExpressiveCard.kt](../../apps/android/conversation-ui/src/main/kotlin/com/openandroidintelligence/conversation/components/M3ExpressiveCard.kt) (363 行，`Box` + `0.97f` 缩放 + 按下圆角反向从 `20dp` 胀大到 `24dp`)；[UnifiedComposerControls.kt](../../apps/android/conversation-ui/src/main/kotlin/com/openandroidintelligence/conversation/composer/UnifiedComposerControls.kt) (L234-L373 重复自绘)；[TerminalBlockView.kt](../../apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/onboarding/components/TerminalBlockView.kt) (L171-L228)；[RemoteGuideScreen.kt](../../apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/onboarding/screens/RemoteGuideScreen.kt) (L225-L258 手写 Tab)；[MarkdownViews.kt](../../apps/android/conversation-ui/src/main/kotlin/com/openandroidintelligence/conversation/workbench/markdown/MarkdownViews.kt) / [FileDiffDetailContent.kt](../../apps/android/conversation-ui/src/main/kotlin/com/openandroidintelligence/conversation/workbench/FileDiffDetailContent.kt) / [MessageTimeline.kt](../../apps/android/conversation-ui/src/main/kotlin/com/openandroidintelligence/conversation/workbench/MessageTimeline.kt) 多处 `Row.clickable` 自绘按钮 | 绕过 `Button` / `IconButton` / `ToggleButton` / `ButtonGroup` / `Card` / `PrimaryTabRow`，丢失官方海拔、标准内边距、焦点环与 Expressive `ButtonShapes` 形变 |
| **3. 延时劫持波纹与无 Ripple / 双重按压** | [SettingsItemMorph.kt](../../apps/android/conversation-ui/src/main/kotlin/com/openandroidintelligence/conversation/components/SettingsItemMorph.kt) (394 行) + [SettingsComponents.kt](../../apps/android/conversation-ui/src/main/kotlin/com/openandroidintelligence/conversation/components/SettingsComponents.kt) (L164, L284 `indication = null`，延迟约 100ms 再伪造脉冲波纹并整行缩水变胶囊；L290 `Switch(onCheckedChange = null)` 丢失 Switch 拇指按压放大动画)；[RemoteConnectionChoiceScreen.kt](../../apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/onboarding/screens/RemoteConnectionChoiceScreen.kt) (L233 `indication = null` 且用容器曲线驱动颜色)；[CommandMenu.kt](../../apps/android/conversation-ui/src/main/kotlin/com/openandroidintelligence/conversation/workbench/CommandMenu.kt) (L253-L277 Ripple 与手动按压变色双重叠加) | 破坏 MD3 `IndicationNodeFactory` 即时响应，造成列表发黏或反馈双重/缺失 |
| **4. 触控热区不足与无障碍语义缺口** | 5 处 `<48dp` 热区：`SessionQuickControlPills.kt` (L456, 32dp)、`UnifiedComposerControls.kt` (L196, 36dp)、`FileDiffDetailContent.kt` (L369, 36dp)、`TurnFileChangesCard.kt` (L169, 44dp)、`MarkdownViews.kt` (L609 无最小高度)；4 处缺失语义：`PluginDeclarativeUi.kt` (L262-L281 单选缺 `selectable`/`Role.RadioButton`)、`WorkspaceConversationRows.kt` (L222)、`MarkdownViews.kt` (L612)、`TerminalBlockView.kt` (L197)；4 处波纹未按圆角正确裁剪；5 处 `:assistant-holder` 误读 `.reduceMotion` 而漏判系统动画关闭（应读 `.isReduced`） | 违反 MD3 48dp 最小触控目标、TalkBack 语义与 Reduce Motion 规范 |
| **5. 色彩、字阶、形状与动效双轨制** | [Theme.kt](../../apps/android/conversation-ui/src/main/kotlin/com/openandroidintelligence/conversation/theme/Theme.kt) (L57) 与 [AppearancePreferences.kt](../../apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/AppearancePreferences.kt) (L39) 将 `dynamicColor` 默认设为 `false`，与 [ADR-0049](../adr/0049-default-to-android-12-dynamic-color-with-brand-fallback.md) 矛盾；[AppPalettes.kt](../../apps/android/conversation-ui/src/main/kotlin/com/openandroidintelligence/conversation/theme/AppPalettes.kt) 手写 CIE LCh、缺 `*Fixed` 角色、浅色 `surface = tone 98.5`；[AppStateColors.kt](../../apps/android/conversation-ui/src/main/kotlin/com/openandroidintelligence/conversation/theme/AppStateColors.kt) 写死十六进制未做 Harmonization；[DesignTokens.kt](../../apps/android/conversation-ui/src/main/kotlin/com/openandroidintelligence/conversation/theme/DesignTokens.kt) 改写 `MaterialTheme.shapes` 槽位（`medium=16dp`, `large=24dp`）且业务混用 `AppRadius.Card=20dp`；[AppTypography.kt](../../apps/android/conversation-ui/src/main/kotlin/com/openandroidintelligence/conversation/theme/AppTypography.kt) 压缩加粗标题且多页手写 `54.sp`/`34.sp`/`13.sp`/`10.sp`；[MotionSpecs.kt](../../apps/android/conversation-ui/src/main/kotlin/com/openandroidintelligence/conversation/motion/MotionSpecs.kt) 357 行自定义弹簧且多页绕开它硬写 `tween`/`keyframes`；[ScreenControlConfirmationDialog.kt](../../apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/screen/ScreenControlConfirmationDialog.kt) (L67) 与 [CommandMenu.kt](../../apps/android/conversation-ui/src/main/kotlin/com/openandroidintelligence/conversation/workbench/CommandMenu.kt) (L135) 混用 `tonalElevation` | 偏离官方三级设计令牌（Reference → System → Component）、HCT 色彩体系与 `MotionScheme` |
=======
| **2. 自绘假 MD3 按钮与卡片** | `M3MorphingButton.kt` (376 行，`Box` + `0.95f` 缩放 + 整数百分比圆角 `32%`)；`M3ExpressiveCard.kt` (363 行，`Box` + `0.97f` 缩放 + 按下圆角反向从 `20dp` 胀大到 `24dp`)；[UnifiedComposerControls.kt](../../apps/android/conversation-ui/src/main/kotlin/com/openandroidintelligence/conversation/composer/UnifiedComposerControls.kt) (L234-L373 重复自绘)；[TerminalBlockView.kt](../../apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/onboarding/components/TerminalBlockView.kt) (L171-L228)；[RemoteGuideScreen.kt](../../apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/onboarding/screens/RemoteGuideScreen.kt) (L225-L258 手写 Tab)；[MarkdownViews.kt](../../apps/android/conversation-ui/src/main/kotlin/com/openandroidintelligence/conversation/workbench/markdown/MarkdownViews.kt) / [FileDiffDetailContent.kt](../../apps/android/conversation-ui/src/main/kotlin/com/openandroidintelligence/conversation/workbench/FileDiffDetailContent.kt) / [MessageTimeline.kt](../../apps/android/conversation-ui/src/main/kotlin/com/openandroidintelligence/conversation/workbench/MessageTimeline.kt) 多处 `Row.clickable` 自绘按钮 | 绕过 `Button` / `IconButton` / `ToggleButton` / `ButtonGroup` / `Card` / `PrimaryTabRow`，丢失官方海拔、标准内边距、焦点环与 Expressive `ButtonShapes` 形变 |
| **3. 延时劫持波纹与无 Ripple / 双重按压** | `SettingsItemMorph.kt` (394 行) + [SettingsComponents.kt](../../apps/android/conversation-ui/src/main/kotlin/com/openandroidintelligence/conversation/components/SettingsComponents.kt) (L164, L284 `indication = null`，延迟约 100ms 再伪造脉冲波纹并整行缩水变胶囊；L290 `Switch(onCheckedChange = null)` 丢失 Switch 拇指按压放大动画)；[RemoteConnectionChoiceScreen.kt](../../apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/onboarding/screens/RemoteConnectionChoiceScreen.kt) (L233 `indication = null` 且用容器曲线驱动颜色)；[CommandMenu.kt](../../apps/android/conversation-ui/src/main/kotlin/com/openandroidintelligence/conversation/workbench/CommandMenu.kt) (L253-L277 Ripple 与手动按压变色双重叠加) | 破坏 MD3 `IndicationNodeFactory` 即时响应，造成列表发黏或反馈双重/缺失 |
| **4. 触控热区不足与无障碍语义缺口** | 5 处 `<48dp` 热区：`SessionQuickControlPills.kt` (L456, 32dp)、`UnifiedComposerControls.kt` (L196, 36dp)、`FileDiffDetailContent.kt` (L369, 36dp)、`TurnFileChangesCard.kt` (L169, 44dp)、`MarkdownViews.kt` (L609 无最小高度)；4 处缺失语义：`PluginDeclarativeUi.kt` (L262-L281 单选缺 `selectable`/`Role.RadioButton`)、`WorkspaceConversationRows.kt` (L222)、`MarkdownViews.kt` (L612)、`TerminalBlockView.kt` (L197)；4 处波纹未按圆角正确裁剪；5 处 `:assistant-holder` 误读 `.reduceMotion` 而漏判系统动画关闭（应读 `.isReduced`） | 违反 MD3 48dp 最小触控目标、TalkBack 语义与 Reduce Motion 规范 |
| **5. 色彩、字阶、形状与动效双轨制** | `Theme.kt` (L57) 与 [AppearancePreferences.kt](../../apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/AppearancePreferences.kt) (L39) 将 `dynamicColor` 默认设为 `false`，与 [ADR-0049](../adr/0049-default-to-android-12-dynamic-color-with-brand-fallback.md) 矛盾；`AppPalettes.kt` 手写 CIE LCh、缺 `*Fixed` 角色、浅色 `surface = tone 98.5`；`AppStateColors.kt` 写死十六进制未做 Harmonization；`DesignTokens.kt` 改写 `MaterialTheme.shapes` 槽位（`medium=16dp`, `large=24dp`）且业务混用 `AppRadius.Card=20dp`；`AppTypography.kt` 压缩加粗标题且多页手写 `54.sp`/`34.sp`/`13.sp`/`10.sp`；`MotionSpecs.kt` 357 行自定义弹簧且多页绕开它硬写 `tween`/`keyframes`；[ScreenControlConfirmationDialog.kt](../../apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/screen/ScreenControlConfirmationDialog.kt) (L67) 与 [CommandMenu.kt](../../apps/android/conversation-ui/src/main/kotlin/com/openandroidintelligence/conversation/workbench/CommandMenu.kt) (L135) 混用 `tonalElevation` | 偏离官方三级设计令牌（Reference → System → Component）、HCT 色彩体系与 `MotionScheme` |
>>>>>>> 4f8e1227a82f0f337825dda409d3b1ee2ba95dc3
| **6. 模块耦合与自建自适应断点** | 设计令牌与基础组件混在 `:conversation-ui`，`:app` 另建 [SettingsCapsuleComponents.kt](../../apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/settings/SettingsCapsuleComponents.kt)；大屏适配手写 `LocalWindowMaxWidth` 未接入 `material3-adaptive`；原生急停窗 [PhoneControlOverlayView.kt](../../apps/android/screen-control/src/main/kotlin/com/openandroidintelligence/screen/PhoneControlOverlayView.kt) 硬编码颜色圆角 | 缺乏独立设计系统边界与官方自适应布局骨架 |
| **7. 自动化防退化门禁缺失** | 全仓零截图回归测试（无 Roborazzi / Preview Screenshot）、未启用 Compose ATF `enableAccessibilityChecks()`、未接入 `slackhq/compose-lints`；部分存量单测（如 `M3ExpressiveComponentsTest`、`SettingsItemMorphTest`、`MotionPhysicsTest`）反而锁死了非标按压缩放 | 非标控件、过小热区与缺失波纹能够无阻通过 CI |

---

## 2. 已确认的架构与产品决策汇总

以下决策经由多轮设计树对齐确认，作为后续执行重构的硬约束：

| 决策项 | 已确认结论 |
| --- | --- |
| **目标 MD3 标准代际** | **全面升级至 Google 官方最新 MD3 Expressive**（升级 Compose BOM 至最新稳定版，包含稳定版 `androidx.compose.material3` `1.5.0` 及官方 Expressive API）。 |
<<<<<<< HEAD
| **品牌辨识度与规范边界** | 保留既有产品视觉辨识度（如对话助手左侧信号缝线等品牌语义签名），但底层全部组件、交互、状态层、令牌、字阶、圆角与动效 **100% 回归官方 MD3 标准**。 |
| **全局动效方案（`MotionScheme`）** | **遵循官方最新标准**：启用 `MaterialExpressiveTheme` 默认官方 `MotionScheme.expressive()`；同时严格遵守官方布局稳定性约束（触发布局重测的容器尺寸展开/折叠不产生破坏性抖动，Effects 永不过冲，尊重系统与 App 减少动态）。 |
| **列表与分组设置样式** | **遵循官方最新标准**：采用 M3 Expressive **Segmented List（分组圆角列表）** 与官方 `ListItem` / `ListItemShapes`，彻底移除 `SettingsItemMorph` 的 100ms 延时与整行缩水，修复 `Switch` 原生交互源联动。 |
| **默认主题与色彩体系** | **恢复对齐 [ADR-0049](../adr/0049-default-to-android-12-dynamic-color-with-brand-fallback.md)**：Android 12+ 新安装默认开启系统动态取色（Monet）；关闭动态取色后默认回退品牌炽橙 `EMBER`，保留现有 6 套预设色板并改用 Google 官方 **HCT（`material-color-utilities`）** 生成全量角色（含 `*Fixed`），同时为扩展状态色 `success` / `warning` 接入 **Color Harmonization**。 |
| **自适应布局与导航** | **遵循官方最新标准**：引入官方 **`material3-adaptive`**，以 `currentWindowAdaptiveInfo()`（五档 Window Size Classes）与官方最新 Canonical Layouts（如设置中心 `ListDetailPaneScaffold`、大屏工作台与折叠屏铰链避让规范）替代手写 `LocalWindowMaxWidth` 断点。 |
| **覆盖范围** | **全覆盖全部 4 块 UI 表面**：1）主应用 `:app` + `:conversation-ui`（工作台、抽屉、设置中心、引导、登录、气泡窗口）；2）`:plugin-ui`；3）独立进程数字助理 `:assistant-holder`；4）原生 View 急停浮窗 `:screen-control` (`PhoneControlOverlayView`)。 |
| **模块架构与交付方式** | **独立抽出 `:design-system` Gradle 模块**，纳入 `appAndroid12RuntimeLibraries`（保持 `minSdk 31`），采用**多 PR 渐进交付**（Strangler Fig），在调用点清零后彻底移除旧非标组件。 |
=======
| **品牌辨识度与规范边界** | 以 OAI 图标和主题预设保留产品辨识度，但底层全部组件、交互、状态层、令牌、字阶、圆角与动效 **100% 回归官方 MD3 标准**。 |
| **全局动效方案（`MotionScheme`）** | **遵循官方最新标准**：启用 `MaterialExpressiveTheme` 默认官方 `MotionScheme.expressive()`；同时严格遵守官方布局稳定性约束（触发布局重测的容器尺寸展开/折叠不产生破坏性抖动，Effects 永不过冲，尊重系统与 App 减少动态）。 |
| **列表与分组设置样式** | **遵循官方最新标准**：采用 M3 Expressive **Segmented List（分组圆角列表）** 与官方 `ListItem` / `ListItemShapes`，彻底移除 `SettingsItemMorph` 的 100ms 延时与整行缩水，修复 `Switch` 原生交互源联动。 |
| **默认主题与色彩体系** | **恢复对齐 [ADR-0049](../adr/0049-default-to-android-12-dynamic-color-with-brand-fallback.md)**：Android 12+ 新安装默认开启系统动态取色（Monet）；关闭动态取色后默认回退品牌炽橙 `EMBER`，保留现有 6 套预设色板并改用 Google 官方 **HCT（`material-color-utilities`）** 生成全量角色（含 `*Fixed`），同时为扩展状态色 `success` / `warning` 接入 **Color Harmonization**。 |
| **自适应布局与导航** | **遵循官方最新标准**：引入官方 **`material3-adaptive`**，以 `currentWindowAdaptiveInfoV2()`（五档 Window Size Classes）与官方最新 Canonical Layouts（如设置中心 `ListDetailPaneScaffold`、大屏工作台与折叠屏铰链避让规范）替代手写 `LocalWindowMaxWidth` 断点。 |
| **覆盖范围** | **全覆盖全部 4 块 UI 表面**：1）主应用 `:app` + `:conversation-ui`（工作台、抽屉、设置中心、引导、登录、气泡窗口）；2）`:plugin-ui`；3）独立进程数字助理 `:assistant-holder`；4）原生 View 急停浮窗 `:screen-control` (`PhoneControlOverlayView`)。 |
| **模块架构与交付方式** | **独立抽出 `:design-system` Gradle 模块**，纳入 `appAndroid12RuntimeLibraries`（保持 `minSdk 31`），在**同一个 PR 中分阶段交付**，在调用点清零后彻底移除旧非标组件。 |
>>>>>>> 4f8e1227a82f0f337825dda409d3b1ee2ba95dc3
| **自动化验收门禁** | **三道硬门禁全上**：1）**Roborazzi**（复用现有 Robolectric，覆盖核心组件静息态与按下交互态黄金截图回归）；2）**Compose ATF**（`ui-test-junit4-accessibility` 的 `enableAccessibilityChecks()`）；3）**`slackhq/compose-lints` + 扩展静态源码守卫**（静态禁止 `bouncyClickable`、`Modifier.composed`、裸自绘假 MD3 控件、非法 `indication = null`、硬编码 `Color`/`sp`/`tween` 及误读 `.reduceMotion`）。 |
| **刻意留白项** | 1）**首次引导页（Onboarding）定制视觉细节**：不做死板硬性约束，由执行 Agent 在严格遵守官方最新 MD3 Expressive 标准的前提下自主设计与权衡；2）**人工手感验收方式**：不在 App 内增加额外的 Debug 组件图鉴展示页，重构落地后由用户直接打开 App 实际体验验收。 |

---

## 3. 目标模块架构与依赖拓扑

```text
:ui-resources (纯字符串资源，i18n 门禁单一事实源)
      ▲
      │
:design-system (新增：纯 MD3 Expressive 主题/令牌/原语薄封装，不依赖业务领域)
  ├── theme/       MaterialExpressiveTheme、动态取色 + 官方 HCT 6 套预设、Harmonized 状态色、标准 Shapes/Typography
  ├── motion/      官方 MotionScheme 桥接、统一 LocalMotionPolicy (isReduced)、标准转场工具
  ├── adaptive/    material3-adaptive WindowSizeClass / Pane 适配辅助
  └── components/  仅对官方 M3 Expressive 组件的语义薄封装（如 SegmentedListItem、标准化操作栏/空态/状态徽章），严禁自绘替代官方控件
      ▲
      ├────────────────────┬────────────────────┬────────────────────┐
      │                    │                    │                    │
:conversation-ui      :plugin-ui       :assistant-holder           :app
(工作台/时间线/输入坞)  (插件声明式 UI)    (独立进程数字助理)       (宿主/设置/引导/登录/气泡)
```

> `:screen-control` 中的原生 View 悬浮急停窗 [PhoneControlOverlayView.kt](../../apps/android/screen-control/src/main/kotlin/com/openandroidintelligence/screen/PhoneControlOverlayView.kt) 保持无 Compose 依赖的轻量运行时边界，但通过共享主题色解析与规范圆角/海拔/水波纹参数与 `:design-system` 保持视觉一致，消除硬编码色值。

---

<<<<<<< HEAD
## 4. 多 PR 渐进交付路线图（Phase 0 – Phase 5）
=======
## 4. 单个 PR 分阶段交付路线图（Phase 0 – Phase 5）
>>>>>>> 4f8e1227a82f0f337825dda409d3b1ee2ba95dc3

所有阶段均须严格遵守仓库工程纪律：先核对原界面与行为测试（不降级既有功能、不擅自改动无关文案、保护 `testTag` 契约与 `i18n` 门禁、单文件 ≤ 500 行 / 单函数 ≤ 50 行 / Detekt 0 警告）。

### Phase 0：依赖基线升级实测与三道自动化门禁落地
- **依赖验证与升级**：通过最小验证确认升级至最新稳定 Compose BOM（含 `material3 1.5.0`）、`material3-adaptive`、`material-color-utilities` 对 AGP `8.9.2`、Kotlin `2.1.20`、库模块 `compileSdk`、`SharedTransitionLayout` 与 `Robolectric` 的兼容性，形成明确升级配置。
- **门禁就位**：
  - 引入 `com.slack.lint.compose:compose-lint-checks`；
  - 引入 `androidx.compose.ui:ui-test-junit4-accessibility` 并封装 `enableAccessibilityChecks()` 测试辅助；
  - 引入 **Roborazzi**（配置适配现有 JVM `forkEvery = 1` 与测试基线目录，验证静息态 + `performTouchInput { down(...) }` 按下态截屏链路跑通）；
  - 扩展 `MaterialTokenGuardTest` 为覆盖全 UI 模块的静态架构守卫（在过渡期通过显式“存量清零白名单”逐阶段收紧，禁止任何**新增** `bouncyClickable`、`M3Morphing*`、`M3ExpressiveCard`、`SettingsItemMorph`、`Modifier.composed`、硬编码 `Color(0x...)`/`tween`/`sp` 与 `.reduceMotion` 误读）。

<<<<<<< HEAD
=======
#### Phase 0 实验记录与回归边界

- 以 `43ac649c` 为基线，仅切换 BOM 后 Full 依赖检查报 26 项不兼容。采用 Gradle 9.6.0、AGP 9.5.3、内建 Kotlin 与 Compose 编译插件 2.2.10、编译 SDK 37.1、JDK 21 后，Full 和 Play 依赖检查、Kotlin 编译及设备测试编译通过。安装下限仍为 31，目标版本仍为 35。
- [稳定 BOM 2026.12.00](https://developer.android.com/develop/ui/compose/bom/bom-mapping) 对应 UI 1.13.1、Material 3 1.5.0、Adaptive 1.3.0。临时加入 Adaptive、Adaptive Layout 与 MDC Android 1.14.0 的测试依赖后，转场、设置、折叠及工具卡共 52 项通过。五档窗口使用 [currentWindowAdaptiveInfoV2](https://developer.android.com/reference/kotlin/androidx/compose/material3/adaptive/package-summary)，旧入口默认不含最大两档。
- 官方 [Material Color Utilities](https://github.com/material-foundation/material-color-utilities) 的 Android 发布入口为 MDC。用其 1.14.0 发布包验证色相调和、HCT 和深浅 12 个固定角色。公开的 MaterialColors.harmonize 可用于运行时调和，完整色板工具类限制库内使用。固定预设应由官方实现生成，避免 App 直接调用受限接口。
- [Compose 无障碍检查](https://developer.android.com/reference/kotlin/androidx/compose/ui/test/junit4/accessibility/package-summary) 要求 API 34 以上且不支持 Robolectric，独立设备任务使用 API 35。截图使用固定 API 34 的原生渲染，缺图和错图均须失败。仅显式录制使用 `-Poai.recordScreenshots=true`。

| 迁移前测试 | 保留的用户行为 | 对应组件迁移通过后退役的断言 |
| --- | --- | --- |
| SettingsItemMorphTest | 按住取消、拖动、禁用和仅回调一次 | 100ms 延迟、胶囊像素与假波纹 |
| M3ExpressiveComponentsTest | 热区、只读语义、展开和独立操作 | 手工缩放、固定圆角和旧阴影 |
| M3ExpressiveCardRadiusTest | 新卡片的视觉与裁切回归 | 20dp 私有常数 |
| MotionPhysicsTest | 减少动态和布局稳定性 | 私有弹簧排序及按压缩放常数 |

>>>>>>> 4f8e1227a82f0f337825dda409d3b1ee2ba95dc3
### Phase 1：抽出独立 `:design-system` 模块与官方令牌基线
- 在 [apps/android/settings.gradle.kts](../../apps/android/settings.gradle.kts) 与 [apps/android/build.gradle.kts](../../apps/android/build.gradle.kts) 注册 `:design-system` 并加入 `appAndroid12RuntimeLibraries`（保持 `minSdk = 31`）。
- 落地 `MaterialExpressiveTheme` + 官方默认 `MotionScheme.expressive()`。
- 修复 `dynamicColor` 默认值对齐 [ADR-0049](../adr/0049-default-to-android-12-dynamic-color-with-brand-fallback.md)，以官方 `material-color-utilities` HCT 替换手写 LCh 补全 `*Fixed` 角色，并为 `LocalAppStateColors` 接入 Color Harmonization。
- 校准 `AppShapes`（`4 / 8 / 12 / 16 / 28dp` 及 Expressive 扩展圆角）与 `AppTypography`（恢复官方 `Display/Headline/Title/Body/Label` 字号与字重，保留中文正文舒适行高与系统字体回退）。
- 沉淀基础官方组件薄封装与首批 Roborazzi 黄金截图（浅/深/动态色/1.5x 字号/静息与按下态）+ ATF 校验。

### Phase 2：设置中心全面迁移（`:app` `mobile/settings/`）
- 彻底替换 `SettingsSectionCard` / `SettingsListItem` / `SettingsSwitchItem` / `SettingsCapsuleComponents` 中的非标实现，全面落地 M3 Expressive **Segmented List** + 官方 `ListItem` / `Switch`（共享 `interactionSource` 恢复原生拇指按压动效）/ `FilterChip` / `OutlinedTextField` / `FilledTonalButton`。
<<<<<<< HEAD
- 接入 `material3-adaptive` 官方 `ListDetailPaneScaffold` 与 `currentWindowAdaptiveInfo()`，统一手机单栏与大屏/折叠屏双栏体验。
- 删除 [SettingsItemMorph.kt](../../apps/android/conversation-ui/src/main/kotlin/com/openandroidintelligence/conversation/components/SettingsItemMorph.kt) 及对应非标单测。

### Phase 3：工作台、时间线、抽屉与输入坞迁移（`:conversation-ui` + `:app` 工作台宿主）
- 将 `M3MorphingButton` / `M3MorphingIconButton` / `UnifiedComposerPrimaryAction` / `ComposerCircleIconAction` / `ComposerSelectorPill` / `SessionQuickControlPills` 全部迁移至官方 M3 Expressive `Button` / `IconButton` / `ToggleButton` / `ButtonGroup` / `AssistChip` / `FilterChip`（启用官方 `ButtonShapes` 按压形变）。
- 将 `M3ExpressiveCard` / `M3ExpandableExpressiveCard` 迁移至官方 `Card` / `OutlinedCard` / `ElevatedCard` + 无过冲折叠动画，保留对话助手左侧信号缝线等品牌视觉签名。
=======
- 接入 `material3-adaptive` 官方 `ListDetailPaneScaffold` 与 `currentWindowAdaptiveInfoV2()`，统一手机单栏与大屏/折叠屏双栏体验。
- 删除 `SettingsItemMorph.kt` 及对应非标单测。

### Phase 3：工作台、时间线、抽屉与输入坞迁移（`:conversation-ui` + `:app` 工作台宿主）
- 将 `M3MorphingButton` / `M3MorphingIconButton` / `UnifiedComposerPrimaryAction` / `ComposerCircleIconAction` / `ComposerSelectorPill` / `SessionQuickControlPills` 全部迁移至官方 M3 Expressive `Button` / `IconButton` / `ToggleButton` / `ButtonGroup` / `AssistChip` / `FilterChip`（启用官方 `ButtonShapes` 按压形变）。
- 将 `M3ExpressiveCard` / `M3ExpandableExpressiveCard` 迁移至官方 `Card` / `OutlinedCard` / `ElevatedCard` + 无过冲折叠动画，助手气泡取消左侧竖线和端点装饰。
>>>>>>> 4f8e1227a82f0f337825dda409d3b1ee2ba95dc3
- 修复 `CommandMenu` 双重按压态与混合海拔、修复全部 5 处 `<48dp` 触控热区、清理时间线/Markdown/Diff 中的裸 `Row.clickable` 自绘按钮与硬编码 `tween`/`keyframes`/`sp`。
- 工作台大屏自适应切换为官方 `material3-adaptive` 标准骨架。

### Phase 4：登录、引导与气泡会话窗口迁移（`:app`）
- 迁移 `RemoteLoginScreen`、`RemotePairingDialog`、`BubbleConversationActivity`（改用标准 `Scaffold` + `TopAppBar`）至 `:design-system` 与官方 M3 Expressive 控件。
- 修复 `RemoteConnectionChoiceScreen` 的 `indication = null` 与语义重复、替换 `TerminalBlockView` 复制键与 `RemoteGuideScreen` 手写 Tab 为官方组件；引导页视觉呈现与转场在严格遵守最新官方 MD3 Expressive 标准的前提下由执行 Agent 自主打磨。

### Phase 5：数字助理、插件 UI、原生急停浮窗收口与彻底清零
- 迁移 `:plugin-ui`（修复 `RenderSelect` 单选语义与 `selectableGroup` / 48dp 行高）至 `:design-system`。
- 迁移 `:assistant-holder` 共享 `:design-system` 令牌与官方交互控件，清除 `AssistantDragHandle` 硬编码 `0.98f` 缩水，修复全部 5 处 `.reduceMotion` 漏判为统一 `.isReduced`。
- 对齐 `:screen-control` (`PhoneControlOverlayView.kt`) 急停浮窗主题色、圆角与波纹规范。
- 彻底删除 `bouncyClickable`、`M3MorphingButton.kt`、`M3ExpressiveCard.kt`、`SettingsItemMorph.kt` 与冗余自定义弹簧/旧测试，清空静态守卫白名单至 **0 例外**，同步更新 [DESIGN.md](../../DESIGN.md) 状态为已落地。

---

## 5. 客观验收门禁标准

<<<<<<< HEAD
任一阶段 PR 合并前均须满足以下可机器验证的客观标准：
=======
合并前逐项核对以下验收条件。
>>>>>>> 4f8e1227a82f0f337825dda409d3b1ee2ba95dc3

1. **零非标原语回归**：`MaterialTokenGuardTest` + `compose-lints` 全仓通过；最终 Phase 5 结束后，自定义按压缩放、`Modifier.composed`、裸自绘假 MD3 控件、非法 `indication = null`、误读 `.reduceMotion` 计数全部归零。
2. **自动化无障碍 0 违规**：所有重构组件与核心页面的 Compose ATF（`enableAccessibilityChecks()`）测试全绿（全触控目标 ≥ 48dp、对比度 WCAG 2.1 ≥ 4.5:1 / 3:1、Role 与状态语义完整）。
3. **Roborazzi 多态视觉回归全绿**：关键组件与核心页面在「浅色 / 深色 / 动态取色 / 1.5x 字体 / 紧凑与宽屏 / 静息与按下态」下基准图齐全且差异校验通过。
4. **工程与业务契约零回退**：`npm run lint`、`npm run test:pr`、`i18n` 门禁、`noVpnSurfaceCheck`、`ArchitectureBoundaryTest`、现有 `testTag` 与 `tools/e2e` 全量通过；CI `Android APK Artifact` 构建通过，最终由用户直接安装运行 App 实际体验验收。
