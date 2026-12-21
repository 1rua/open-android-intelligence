# Android 客户端

OAI 提供真实的远程聊天、默认数字助理以及手机能力。主工程的模块清单见 [settings.gradle.kts](settings.gradle.kts)，连接和授权职责见[全局架构](../../PROJECT.md)。

## 构建和测试

在仓库根目录运行 `make bootstrap` 准备开发环境。Android 构建使用 JDK 21，配置本机 Android SDK 后在本目录运行 Gradle Wrapper。Android SDK、签名材料和本地配置不随仓库分发。

- 日常改动按[测试说明](../../TEST_INFRA.md)运行增量测试。需要单独定位某个模块时，例如验证加密存储，运行 `./gradlew :encrypted-store:testDebugUnitTest`。
- 在开发机上使用 `./gradlew :app:assembleFullDebug` 生成调试包。核对设备现装版本、包名和签名后再覆盖安装。签名不同会阻止 Android 原地升级，保留设备上的原应用与数据。
- 发行版本、签名、包体与升级条件以[更新发布契约](../../docs/contracts/app-update-release-v1.md)为准。开发机默认使用[仓库调试签名](app/keystore/README.md)，预览和正式分发使用统一发行签名。

## 连接和手机能力

在原版 Remote 上登录或配对，选择目标电脑。聊天按 Host、后端和工作区访问会话。开通手机能力时，用户在设备页选择权限和读取范围，需要在其他应用里继续使用时打开后台待命。

电脑端[手机控制 Skill](../../integrations/skills/oai-phone-control/SKILL.md)按需启动脚本，手机经同一 Remote 客户端的加密连接领取命令。查看[手机控制契约](../../docs/contracts/oai-control-rpc-v1.md)了解操作、结果与中断处理。应用自己的聊天提醒、默认助理和圈屏提问独立于设备能力授权。

## 扩展手机能力

生产代码集中在 [mobile/phone](app/src/main/kotlin/com/openandroidintelligence/mobile/phone/)，测试在[同名目录](app/src/test/kotlin/com/openandroidintelligence/mobile/phone/)。先从 [PhoneActions.kt](app/src/main/kotlin/com/openandroidintelligence/mobile/phone/PhoneActions.kt) 查看操作入口。

| 子目录 | 内容 |
| --- | --- |
| `notifications/` | 通知访问服务、来源应用范围和查询 |
| `sms/` | 收件箱和短信发送、SIM 卡选择、分段回执 |
| `calls/` | 通话记录筛选及号码可见性 |
| `screen/` | 无障碍服务、控件树、截图、手势和本机确认 |
| `shared/` | 能力设置、系统权限、参数解析和公共查询 |
| `transport/` | 待命、脚本绑定、请求调度、回执和分片传输 |

新增能力时，在同级新建功能目录并加入本机授权与操作分发。同步修改 [Skill](../../integrations/skills/oai-phone-control/) 支持的操作和参数，补上真机前置条件、授权拒绝和成功用例。涉及写入时验证连接中断不会导致重复执行。在 [App 回归清单](ci/app-regression.txt) 的 `phone` 分组登记测试。

## 附件导入与账号资料

- 主窗口支持系统 `ACTION_SEND` / `ACTION_SEND_MULTIPLE` 的图片、文档等 `content://` 文件分享。冷启动收到的附件在登录且目标会话选定、历史恢复完成后加入待发送区；没有会话时保留到用户创建或选择会话，旋转屏幕不会重复导入。纯文字或链接分享会明确提示复制后粘贴；`text/plain` 文件仍可作为附件分享。
- 主窗口和会话气泡共用附件选择与上传逻辑。相册支持多选；输入框的系统粘贴支持图片，同时保留普通文字和混合内容中的文字粘贴。
- 所有入口复用现有元数据解析、流式暂存、上传、校验和发送流程。处理期间切换账号、会话或发送消息，会阻止尚未处理的附件进入另一个输入草稿；读取失败的文件不阻断其余文件。
- 每批最多导入 10 个附件，超出时提示分批操作；每个输入草稿最多容纳 10 个附件，尚在准备中的附件也占用名额，防止多个导入任务绕过上限。系统相册使用相同上限。切换账号或会话时重建输入框的选区、输入法组合和撤销历史。
- 侧栏显示当前账号和头像。选择新头像时，应用只保存缩放后的图片副本，按服务地址和账号分别存储。选择途中切换账号不会覆盖另一个账号的头像。
- 工作台按实时连接状态显示在线、连接中、重连或离线。名称优先取当前工作区的端点显示名，缺失时使用当前 Agent 名。显示名不参与身份校验或授权。
