"""对话主链路冒烟 E2E 场景：引导 -> 登录/快照 -> 抽屉路由 -> 发送消息与接收回传。"""

from __future__ import annotations

from typing import TYPE_CHECKING

if TYPE_CHECKING:
    from tools.e2e.core import E2ERuntimeContext

SCENARIO_NAME = "chat_smoke"


def run(ctx: E2ERuntimeContext) -> None:
    """执行端到端对话冒烟场景。"""
    from tools.e2e.pages import ChatScreen, HomeScreen, OnboardingScreen

    # 清理策略完全遵循上下文中的 clear_app_state 标志（由 run.py 默认策略或 --no-clear-app-state 决定）
    clear_data = bool(ctx.clear_app_state)
    ctx.driver.start_app(
        ctx.package_name,
        ctx.activity_name,
        cold=True,
        clear_data=clear_data,
    )

    OnboardingScreen(ctx).complete_if_present(timeout=30.0)
    HomeScreen(ctx).connect_with_isolated_endpoint(ctx.auth)

    chat = ChatScreen(ctx)
    chat.wait_ready()
    chat.verify_drawer_route()
    chat.send_message("Hello OAI E2E")
    chat.assert_message_visible("Hello OAI E2E")
    chat.assert_message_visible(ctx.expect_reply)
