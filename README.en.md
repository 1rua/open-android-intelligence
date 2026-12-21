<p align="center">
  <img src="./assets/readme/hero-en.png" width="100%" alt="Open Android Intelligence: Connect your Android phone to your AI agents safely—chat anytime and let AI read notifications, check SMS, or act on your screen with your approval">
</p>

<div align="center">

**One unified Android client to connect your phone with your favorite AI agents.**  
Chat with your self-hosted AI assistants from your phone anytime—and let them read notifications, check SMS, or tap your screen only when you say yes.

[**Download Android APK**](https://github.com/1rua/open-android-intelligence/releases) · [**What It Is**](#what-it-is) · [**Quick Start**](#quick-start) · [**Project Layout**](#project-layout)

<p>
  <a href="https://github.com/1rua/open-android-intelligence/releases/latest"><img src="https://img.shields.io/github/v/release/1rua/open-android-intelligence?style=flat-square&label=Release&color=D94E1F" alt="Latest Release"></a>
  <a href="#quick-start"><img src="https://img.shields.io/badge/Android-12%2B-10B981?style=flat-square&logo=android&logoColor=white" alt="Android 12+"></a>
  <a href="#quick-start"><img src="https://img.shields.io/badge/Python-3.12%2B-3B82F6?style=flat-square&logo=python&logoColor=white" alt="Python 3.12+"></a>
  <a href="./LICENSE"><img src="https://img.shields.io/badge/License-MIT-64748B?style=flat-square" alt="MIT License"></a>
</p>

<sub><a href="./README.md">简体中文</a> · <strong>English</strong></sub>

</div>

---

## What It Is

When you run AI assistants like Claude Code, Codex, Hermes, or DSH on your computer or server, two everyday frustrations come up:
1. **You lose touch away from your desk**: Once you step away from your computer, you cannot easily continue the conversation from your phone or send a quick phone screenshot to your AI.
2. **Your AI cannot safely reach your phone**: Sometimes you want your AI to check a verification text, summarize recent app notifications, or tap through a routine screen flow with permissions controlled on the phone.

**Open Android Intelligence (OAI)** solves both problems in plain, practical terms:

| What You Can Do | Plain-Language Explanation |
| --- | --- |
| **Chat with Your AI Agents on Your Phone** | Install one Android app to connect to **Hermes, DSH, Codex**, and other AI agents running on your machine. Pick up your existing computer chats right on your phone, send photos or files, or set OAI as your default Android digital assistant to circle anything on your screen and ask about it. |
| **Use your phone from your computer** | With the [phone Skill](integrations/skills/oai-phone-control/), an agent can read notifications, texts and call logs, send SMS, inspect the screen, tap controls and enter text. |
| **Manage access on the phone** | Choose which apps can share notifications. Set SMS and screen actions to read-only, manual confirmation or automatic execution. Screen access stops when the phone locks. |

## Quick Start

1. Install the official [DSH Remote plugin](https://github.com/liguobao/ds-harness-remote) on the computer and keep DSH running.
2. Install the Android app from [Releases](https://github.com/1rua/open-android-intelligence/releases). Sign in to the same Remote account or pair the phone with the computer.
3. To chat, select the computer, agent and workspace on your phone. Chat works without phone control permissions.

Both Full and Play include the sending phone’s name and full Remote client ID in a `<device_context>` block at the start of ordinary chat messages. The app hides this block, but the desktop transcript and the model can see it. Play supports chat only.

### Control a phone from your computer

1. Install the Full version on the phone. Copy the entire [oai-phone-control](integrations/skills/oai-phone-control/) folder into your agent’s skills directory on the DSH computer. DSH can load it from `~/.dsh/skills/` or `~/.agents/skills/`. Keep the scripts and references together.
2. Have the agent follow the [Skill instructions](integrations/skills/oai-phone-control/SKILL.md) to add loopback port `41783` to the local Remote settings. No public port is needed. On your phone, select this computer and enable the capabilities you want. Enable background standby to keep receiving requests while using other apps.
3. Ask the agent on the computer to check the phone’s status and read the current screen. The agent needs local command execution and access to the DSH runtime or an existing Node.js installation. The script exits after each call. The first call after an idle period may take a few seconds.

Ask “Which phones are connected?” on the computer. The Skill runs `phone devices` to find responding OAI phones. With permission to read this Host’s Remote status, the agent can also list other connected clients. Each phone has its own binding keyed by its full Remote client ID, so even phones with the same name stay distinct. You can ask from one phone to check notifications on another. The target phone controls access.

While the phone is locked, the agent can query notifications, the SMS inbox and call logs only if background tasks are enabled for the current account, standby is active and the phone grants access. Sending SMS requires an unlocked phone. Local confirmation and screen access also require the screen to be on.

## Project Layout

- [Android](apps/android/README.md) contains the Remote client, conversation UI, digital assistant and native phone operations.
- [Phone Skill](integrations/skills/oai-phone-control/) contains the agent instructions and on-demand scripts.
- [Tools](tools/) covers testing and verification. See the [documentation index](docs/README.md) for product and protocol references.

### Environment & Local Setup

Before building or running local checks, verify that your toolchain matches the versions below:

| Toolchain / SDK | Required Version | Notes |
| --- | --- | --- |
| **Node.js** | `>=24.18.0 <25` | Defined in `.nvmrc` and root `package.json` |
| **Python** | `3.12+` | Used by `smart-test.py`, CI impact analysis & quality gates |
| **JDK** | `21` | Runs Gradle builds & Robolectric tests (Java 17 bytecode target) |
| **Android SDK** | `compileSdk 37.1` / `targetSdk 35` / `minSdk 31` | Required for Android builds and unit tests |

Follow these steps to initialize your local development workspace:

```bash
# 1. Copy the environment variable template and configure local settings (never commit .env)
cp .env.example .env

make bootstrap
```

### Common Developer Commands

You don't need to rebuild the entire repository for small edits—use the built-in tiered test runner:

```bash
# 1. Fast check during daily development (runs only tests affected by your git diff)
npm run test:fast

# 2. Pre-PR verification (runs affected modules, dependents, and contract checks)
npm run test:pr

# 3. Full release regression suite (runs all tests and APK integrity checks)
npm run test:full
```

---

## License

Released under the [MIT License](./LICENSE).
