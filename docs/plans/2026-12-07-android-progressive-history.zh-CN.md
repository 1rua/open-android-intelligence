# Android 长对话渐进加载实施与验收

需求见 [PRD-02](../prd/PRD-02-multi-agent-conversation-workbench.md) 和 [专项规格](../specs/2026-12-07-android-progressive-history.zh-CN.md)。设计基于 `dev@ba266de9`，实施关联 Issue #311 与 PR #312。

1. 先实现远端最近窗口与更早窗口，复用 native history 投影和会话身份校验。
2. 接入镜像部分覆盖、最近窗口索引和续拉持久化，再接入工作台首屏恢复和 Material 3 下拉。
3. 最后接入充电和 Wi-Fi 预缓存，检验所有退出条件和前台连接优先权。

| 验收项 | 证据 |
| --- | --- |
| 首屏轮次、同页补足和旧页 | 三类后端夹具，定向请求计数和真实触摸序列 |
| 镜像与会话状态 | 旧库重开、离线只读、删除与迟到写入、发送和流式回归 |
| 预缓存与选路 | 受控时钟、系统任务退出、身份切换与真机 LAN、P2P、TURN、Relay |
| 交付质量 | `npm run test:fast`、`npm run lint`、PR 门禁、独立复核与 APK CI |

真机长历史首屏耗时和 Wi-Fi、蜂窝切换需要独立验收。
