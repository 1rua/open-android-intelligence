<p align="center">
  <img src="./assets/readme/hero.png" width="100%" alt="Open Android Intelligence：把你的安卓手机安全地连上各种 AI 助手，随时聊天，也能让 AI 在你允许后帮你看消息、操作手机">
</p>

<div align="center">

**一个帮你把安卓手机和各种 AI 助手连起来的统一客户端。**  
在手机上接着和电脑里的 AI 聊天。授权后，AI 也能帮你看通知、查短信、点按屏幕。

[**下载安卓 APK**](https://github.com/1rua/open-android-intelligence/releases) · [**项目介绍**](#项目介绍) · [**快速开始**](#快速开始) · [**开发目录**](#开发目录)

<p>
  <a href="https://github.com/1rua/open-android-intelligence/releases/latest"><img src="https://img.shields.io/github/v/release/1rua/open-android-intelligence?style=flat-square&label=Release&color=D94E1F" alt="Latest Release"></a>
  <a href="#快速开始"><img src="https://img.shields.io/badge/Android-12%2B-10B981?style=flat-square&logo=android&logoColor=white" alt="Android 12+"></a>
  <a href="./LICENSE"><img src="https://img.shields.io/badge/License-MIT-64748B?style=flat-square" alt="MIT License"></a>
</p>

<sub>**简体中文** · <a href="./README.en.md">English</a></sub>

</div>

---



## 项目介绍

| 你想做什么 | 使用方式 |
| --- | --- |
| 离开电脑后继续对话 | 在手机接着聊已有的 DSH、Codex、Hermes 等会话，发送照片、语音和文件，处理提问和审批。 |
| 在其他应用里向 AI 提问 | 把 OAI 设为默认数字助理，唤起后圈选屏幕内容，随时回到主应用继续对话。 |
| 让电脑上的 Agent 帮你用手机 | 在电脑上说“看看我手机现在是什么界面”或“查一下今天的未接电话”。Agent 可以按授权读取通知、短信和通话记录，发送短信，查看并操作屏幕。 |

## 快速开始

### 在手机上聊天

1. 在电脑的 DSH 上安装[官方 DSH Remote](https://github.com/liguobao/ds-harness-remote)，登录并保持运行。
2. 从 [Releases](https://github.com/1rua/open-android-intelligence/releases) 安装适合手机的 OAI 版本。登录同一 Remote 账号，或使用电脑提供的配对二维码。
3. 在手机上选择电脑、Agent 和工作区，打开已有对话或新建对话。单独使用聊天无需授予短信、通话记录或无障碍权限。

Full 和 Play 版发送普通消息时会附上这台手机的设备名和 Remote 客户端 ID，方便 Agent 辨认消息来自哪台手机。App 会隐藏这段信息，电脑端的原始会话记录和所用模型可以看到它。

### 从电脑操作手机

1. 在运行 DSH Remote 的电脑上，将完整的 [oai-phone-control 目录](integrations/skills/oai-phone-control/) 放进 Agent 的技能目录。DSH 可使用 `~/.dsh/skills/` 或 `~/.agents/skills/`。随目录一起保留 `scripts/` 与 `references/`。
2. 在手机上选定这台电脑，在设备能力页按需授权。希望使用其他应用时仍能接收请求，请在「连接与账号」中打开「允许后台任务」。引导页和设置里都有「允许后台运行」卡片，可向系统申请忽略电池优化，可能增加耗电。
3. 在电脑上对 Agent 说「用 oai-phone-control 帮我连接手机，检查状态，再读取当前界面」。首次连接时让 Agent 按 [Skill 说明](integrations/skills/oai-phone-control/SKILL.md)协助在电脑本机放行 Remote 回环端口 `41783`。无需开放公网端口。通过 Remote 本机控制入口保存可即时生效，直接写配置文件时可能需要重启一次 DSH。

可以直接在电脑上问「现在连着哪些手机」，也可以用主力机发消息说「看看备用机的通知」。每台手机单独绑定，切换时无需重新绑定。Agent 有本机 Remote 状态读取权限时还能列出其他已连接的客户端，否则只列本次响应的 OAI 手机。Play 版仅支持聊天。

手机无需打开聊天。脚本仅在调用时运行，结束后自动退出。空闲后第一次响应需要等手机检查请求。操控时可以在手机上拖动控制条、收成小球或暂停，点小球重新展开。支持实况通知的系统可在状态栏显示操控状态，其他设备使用普通持续通知。

电脑 Agent 需要能在这台电脑上执行 Skill 脚本。优先使用 DSH 提供的运行环境，也可以使用电脑已有的 Node.js。支持图像输入的 Agent 可查看截图，文字模型可读取界面控件和位置。

**授权由手机管理。** 通知只读取你选择的应用。短信和屏幕支持只读、手动、自动三种模式。只读下无法发送短信或操作屏幕，手动模式需要你在手机上确认，自动模式在授权范围内直接执行。收到新通知或短信不会自行发给 Agent。

锁屏时，只有当前账号已开启「允许后台任务」且正在待命，Agent 才能按手机授权查询通知、收件箱和通话记录。发送短信需要解锁，手机上的确认、读屏和屏幕操作还需要亮屏。

## 开发目录

| 目录 | 内容 |
| --- | --- |
| [apps/android](apps/android/README.md) | Android 应用、Remote 客户端、聊天、数字助理与本机能力 |
| [integrations/skills/oai-phone-control](integrations/skills/oai-phone-control/) | 电脑 Agent 使用的 Skill、随附脚本与操作参数 |
| [tools](tools/) | 质量检查、测试调度、协议互通和真机测试工具 |
| [docs](docs/README.md) | 产品需求、跨端契约和开发指南 |

模块职责见[项目架构](PROJECT.md)，测试入口见[验证说明](TEST_INFRA.md)。

### 开发环境与本地构建准备

在本地拉起开发或测试前，请确认基础工具链版本满足以下要求：

| 工具 / SDK | 版本要求 | 说明 |
| --- | --- | --- |
| **Node.js** | `>=24.18.0 <25` | 见 `.nvmrc` 与根目录 `package.json` |
| **Python** | `3.12+` | 用于运行 `smart-test.py`、CI 影响分析与门禁校验脚本 |
| **JDK** | `21` | 运行 Gradle 构建与 Robolectric 单测（Android 产物字节码目标为 Java 17） |
| **Android SDK** | `compileSdk 37.1` / `targetSdk 35` / `minSdk 31` | 用于构建 Android App 与运行单元测试 |

按以下步骤完成本地环境准备与依赖安装：

```bash
# 1. 参考环境变量模板配置本机密钥与路径（切勿提交本地 .env）
cp .env.example .env

# 2. 准备开发依赖和检查工具
make bootstrap
```

### 常用开发自测命令

改完代码后，不需要每次都把所有模块从头慢吞吞编译一遍，仓库内置了按改动范围自动挑选测试的命令：

```bash
# 1. 日常改动快速自测（自动根据 git diff 只跑你改动涉及的模块测试）
npm run test:fast

# 2. 提交 PR 前的完整准入检查（包含关联依赖模块与通信协议检查）
npm run test:pr

# 3. 发布前的全量回归测试（包含全套单元测试与安卓 APK 打包校验）
npm run test:full
```

---

## 感谢

本项目基于[ds-harness-remote](https://github.com/liguobao/ds-harness-remote)（[MIT](https://github.com/liguobao/ds-harness-remote/blob/main/LICENSE)）实现,欢迎给上游项目和本项目star

本项目采用[KaTex](https://github.com/KaTeX/KaTeX)库([MIT](https://github.com/KaTeX/KaTeX/blob/main/LICENSE))

手机控制能力的部分实现参考[hermes-relay](https://github.com/Codename-11/hermes-relay)（[MIT](https://github.com/Codename-11/hermes-relay/blob/main/LICENSE)）

## 开源协议

本项目基于 [MIT License](./LICENSE) 开源。
