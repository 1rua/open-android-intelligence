"""失败演练 E2E 场景：故意断言不存在的语义标签以验证优雅中断与标红报告。"""

from __future__ import annotations

from typing import TYPE_CHECKING

from tools.e2e.core import BySemantics, SmartWaitTimeoutError

if TYPE_CHECKING:
    from tools.e2e.core import E2ERuntimeContext

SCENARIO_NAME = "failure_drill"


class IntentionalDrillTimeoutError(SmartWaitTimeoutError):
    """首屏稳定后，故意查询不存在的标签而触发的超时。"""


def run(ctx: E2ERuntimeContext) -> None:
    """执行失败留痕与优雅退出自检场景。"""
    from tools.e2e.pages import BasePage

    clear_data = bool(ctx.clear_app_state)
    ctx.driver.start_app(
        ctx.package_name,
        ctx.activity_name,
        cold=True,
        clear_data=clear_data,
    )

    page = BasePage(ctx)
    first_screen_locators = (
        BySemantics(tag_prefix="onboarding-"),
        BySemantics(tag="remote-login-root"),
        BySemantics(tag="chat-workbench-root"),
    )
    matched_loc, _ = page.wait_any(first_screen_locators)
    page.assert_visible(matched_loc, "确认首屏已加载并进入稳定态")

    missing = BySemantics(tag="intentional-missing-tag-drill")
    try:
        page.assert_visible(missing, "故意触发缺失语义断言", timeout=2.0)
    except SmartWaitTimeoutError as exc:
        if exc.locator_desc != missing.describe():
            raise
        raise IntentionalDrillTimeoutError(exc.locator_desc, exc.timeout, exc.last_layout_summary, str(exc)) from exc
    raise AssertionError(f"失败演练应查询不到目标，但界面上已找到 {missing.describe()}")
