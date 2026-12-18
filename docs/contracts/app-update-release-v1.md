# App 更新发布元数据 v1

App 自身的版本检测使用 GitHub Release；它与设备插件的作者签名更新协议分别演进。发布流程不得收集账号、Gateway 地址、对话、附件或设备标识。

## 检测渠道与发布来源

- 正式版由 `main` 上合并的 PR 发布，Tag 为包版本生成的 `vX.Y.Z`，GitHub Release 的 `prerelease` 为 `false`，并设置为 latest。
- 开发预览版由 `dev` 上合并的 PR 或 `dev` push 发布，Tag 为包版本生成的 `vX.Y.Z-dev`，GitHub Release 的 `prerelease` 为 `true`，并且不会成为 latest。同一版本的多次推送直接移动该 Tag 并覆盖更新已发布的 Release 资源与说明，不增加新标签。
- 历史 `nightly` Release 仍可由旧版 App 更新检测读取；新的开发预览工作流不再创建或移动固定 `nightly` Tag。
- 正式发布说明直接取合并 PR 正文。手动正式发布会查找当前提交关联的已合并 main PR；找不到时停止发布。开发预览由 PR 触发时使用 PR 正文，push 触发时使用最新提交说明。发布说明前附加统一构建信息（包含提交序号、提交 SHA 与提交时间），便于在不新增标签的情况下核对发布历史。

正式版使用不可调试的 `FullRelease`，开发预览版使用 `FullDebug`。为了使设备端安装与更新无需卸载重装，两类发布工作流统一复用 GitHub Secrets 中的发行密钥环境变量（`OAI_RELEASE_*`）进行签名，使预览版与正式版产物拥有完全一致的证书身份。本地未配置发行密钥的环境则继续回退至仓库固定的公共调试签名。更新界面按实际签名证书哈希核对，签名一致时确认支持无缝直接升级。发布流程不卸载现有 App、不修改现有账号和设备数据。

## ARM64 下载与安装占用

正式版、开发预览和可下载的 CI 安装包均只发布 `arm64-v8a` 单一完整 APK。支持的系统最低版本仍为 Android 12。检查更新时读取设备支持的全部架构，缺少 ARM64 时直接提示不支持，保留原安装和数据。历史客户端没有此判断，仍可能显示新版本提示。Play 保留原分发限制。x86_64 模拟器使用单独的本地调试构建。

通过 `-Poai.distributionApk=true` 构建分发包。保留六个官方签名插件并启用代码和资源缩减。将重压缩、对齐和最终签名放在同一构建任务中，逐项核对输入输出内容及签名身份。预览和 CI 下载包保留调试属性，正式版拒绝调试属性。最终可安装文件上限为 30,000,000 字节，CI 上传归档单独使用 9 级压缩。

交付时在专用 ARM64 测试机逐个验收。先确认干净安装、首次启动完成，六个内置插件均已注册。设置 `ANDROID_SERIAL` 和 `APK` 指向测试机及对应的完整签名包，在仓库根目录执行以下命令。

```sh
node apps/android/tools/measure-installed-apk.mjs --serial "$ANDROID_SERIAL" --apk "$APK" --physical --clean-install --initialized
```

脚本通过临时只读探针比对设备上的 APK 与输入文件，记录系统应用与数据字节数。两项合计上限为 80,000,000 字节，缓存已计入数据。零数据、覆盖升级、独立副本和模拟器均不能证明正式成品的干净安装占用。覆盖升级另行检查签名、版本递增以及账号、授权、会话和附件保留，不清空任何用户数据。

## 构建版本与更新顺序

`apps/android/app/version.properties` 中的 `versionName` 是当前 Android App 包的唯一 `X.Y.Z` 来源，Gradle 从该文件设置 APK 的 `versionName`。`apps/android/tools/extract_package_version.py` 根据应用配置格式提取严格的 `X.Y.Z`；它也支持 Node/RN/Electron 的 `package.json`、Flutter `pubspec.yaml`、Gradle `versionName`、iOS `Info.plist` 与 Rust/Tauri `Cargo.toml`。发布工作流显式选择 Android 配置，避免根目录协议包的 `package.json` 覆盖 App 版本。正式和开发 Tag 均由提取出的包版本拼成，工作流不从 Git Tag 推导或进位 X.Y.Z。

开发预览 APK 的 `versionName` 为 `<包版本>-dev`，正式 APK 的 `versionName` 就是包版本。同一版本的多次推送直接修改已发布的 Release 介绍（记录提交序号、哈希与提交时间），不增加新标签；同一提交的 `versionCode` 不变，新提交的 `versionCode` 随历史提交数增加而单调递增，确保可覆盖升级。

`versionCode = 提交数 × 10 + 渠道阶段`，其中开发构建为 `0`、开发预览为 `1`、正式版为 `2`。开发构建和开发预览使用构建目标提交的完整历史提交数；正式版取当前 main 提交与保留的 dev 分支提交数中的最大值，不依赖不可达或被 squash 的 PR 来源历史。这样 squash 合并不会丢失 dev 的历史高水位，正式版码仍高于该预览版本。若 main 已前进而 dev 尚未合入，开发预览工作流会拒绝发布，必须先用保留提交历史的合并方式把 main 合入 dev，避免预览版本码落后于正式版。仓库必须保留 `dev` 分支并避免重写历史。发布必须使用完整 Git 历史，浅克隆会立即失败。版本代码必须为 `1..2100000000` 范围内整数。

例如 dev 来源提交有 `457` 个历史提交时，其开发预览安装码为 `4571`；只要 main 与 dev 的最大历史数仍是 `457`，正式版码就是 `4572`。重复运行同一开发提交仍可能得到相同安装码；运行编号只保证 Tag 和 Release 唯一。版本名用于展示和渠道识别，不能让名称更大的版本绕过较低安装代码造成降级。

构建前脚本 `apps/android/tools/app_release_metadata.py prepare` 调用包版本提取器生成内部构建信息，并设置 `OAI_VERSION_NAME`、`OAI_VERSION_CODE`、`OAI_UPDATE_CHANNEL`、`OAI_GIT_COMMIT`。Gradle 将这些值写入真实 APK 版本字段及 `BuildConfig.UPDATE_CHANNEL`、`BuildConfig.GIT_COMMIT`。本地构建仍由 Gradle 使用包配置版本和本地构建规则；正式发布工作流则使用同一提取器结果。

## 发布资源

每个支持更新检测的 Release 必须同时附带完整 APK 与 UTF-8 JSON 资源 `oai-update.json`：

```json
{
  "schemaVersion": 1,
  "versionName": "2.2.0-beta.1",
  "versionCode": 3971,
  "commit": "1234567890abcdef1234567890abcdef12345678",
  "channel": "preview",
  "applicationId": "com.openandroidintelligence.mobile",
  "distribution": "full",
  "assetName": "app-full-release.apk",
  "signingCertificateSha256": "abababababababababababababababababababababababababababababababab"
}
```

- `schemaVersion`：整数 `1`；未知格式停止解析。
- `versionName`：真实 APK 的可读版本字符串。
- `versionCode`：真实 APK 的整数安装版本代码；只有高于本机安装的代码才构成可升级候选。
- `commit`：完整四十位小写 Git SHA，标识构建源码。
- `channel`：`development`、`preview` 或 `stable`。
- `applicationId`：真实 APK 包名。
- `distribution`：`full` 或 `play`。当前流水线仅发布 `full`，不能将其当作 `play` 原地升级候选。
- `assetName`：同一 GitHub Release 中完整 APK 资源的精确文件名。
- `signingCertificateSha256`：真实 APK 当前签名证书的六十四位小写 SHA-256。

构建后脚本对照 AGP 的 `output-metadata.json` 核实包名、版本名、安装版本代码与 APK 文件名，再使用 Android SDK 的 `aapt2 dump badging` 从 APK 的二进制 Manifest 读取真实包名和版本，并执行 `apksigner verify --print-certs` 验证签名和提取证书。字段不一致、旧 APK 与新构建信息错配、签名无效、多个当前签名者、拆分 APK 或缺失 APK 均停止发布。资源 URL 由同一 Release 的 GitHub 资源列表获取，清单不提供任意下载地址。

最近渠道 Release 缺少此清单时，无法证明 APK 的安装版本代码和签名兼容性，更新页不得仅根据标签名、发布页名称或发布时间将它宣称为可原地覆盖的新版本。更早的历史 Release 不用于推断当前渠道的安装版本。

## 工作流与发布顺序

`.github/workflows/dev-release.yml` 只处理 `dev` 分支（及手动 `workflow_dispatch`），使用 `dev-release` 并发组并开启 `cancel-in-progress: true`，连续推送时取消旧的开发预览构建与发布，避免并发覆盖冲突；同时彻底解耦单测门禁 `release-gate.yml` 轮询，在插件签名完成后由 `build-and-publish` 直接构建、校验、上传 `app-full-debug` Artifact 并覆盖更新预发布 Release。稳定版工作流 `.github/workflows/release.yml` 使用独立的 `release-${{ github.workflow }}-${{ github.ref }}` 并发组并保留 `cancel-in-progress: false` 与 `release-gate.yml`（`ci.yml`）完整门禁，确保正式版严格排队且不跳过回归门禁。PR 合并本身会产生 push 事件，该 push 就是 dev 预览版的主要发布入口。工作流不再叠加 `pull_request_target` 触发器：它执行的是默认分支 `main` 上的工作流定义，而检出的是 `dev` 的合并提交，两边的脚本命名一旦不同步（例如 `build:android-notifications` 与 `build:android-plugins`）就会稳定失败。发布说明优先取该提交关联的已合并 `dev` PR 正文，查不到时回退到提交说明；直接 push 与手动触发同样发布。通知包签名在独立 job 中完成，APK 构建只下载签好的 `.alp`，不会接触原始插件签名密钥。`.github/workflows/release.yml` 仅支持在 `main` 分支上手动触发（`workflow_dispatch`）；手动触发若关联到已合并 PR 则使用 PR 正文，否则使用当前 main 提交说明。若正式 Tag/Release 已存在，工作流将 Tag 移到当前发布提交、替换同名资产并将 Release 转为正式 latest。`.github/workflows/android-apk.yml` 仅在 `main` 推送与手动触发时生成供下载的 Actions 构建产物，不再监听 `dev` 或 PR 分支，也不发布 GitHub Release。

开发 Tag 固定为 `vX.Y.Z-dev`，同一版本的多次推送直接更新对应 Release 的资源与介绍并移动 Tag 指向最新提交，不产生冗余的新标签。正式发布前会核对远端 main 仍指向本次构建提交，避免旧的排队构建覆盖较新的正式包。更新检测用 GitHub 的 latest-release 接口读取正式版，并且预览检查最多读取 Release 列表前五页；不扫描不断增长的全部历史 Release。它分别保留最新开发预览、最近带版本号测试版和历史 nightly 候选，再读取这些候选的 APK 元数据。若第五页仍满，客户端显示“列表不完整”的检查失败，不会把未完整扫描误报为“暂无可升级版本”。候选是否高于本机安装仍只由清单中的 `versionCode` 决定。

## 最小验证命令

```sh
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s apps/android/tools -p 'test_app_release_metadata.py'
```

该测试覆盖真实仓库的构建前 CLI、三类渠道、包版本解析、版本代码顺序、非法版本、浅历史拒绝、APK 信息错配、签名验证失败和分支工作流守卫。完整 APK 的生成、真实 APK 签名验证及元数据交叉检查仍须由发布流水线完成，不能用脚本单测替代。
