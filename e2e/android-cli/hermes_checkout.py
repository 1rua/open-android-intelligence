import importlib
import os
import sys

PACKAGE = "open_android_intelligence_gateway"


def ensure_plugin_importable() -> None:
    """让网关插件包可导入。

    优先使用已安装的包，缺少包或依赖时尝试 HERMES_PLUGIN_ROOT 指向的检出。
    """
    previous_modules = set(sys.modules)
    try:
        importlib.import_module(PACKAGE)
    except ModuleNotFoundError as installed_error:
        _clear_incomplete_plugin(previous_modules)
        _load_plugin_checkout(installed_error, previous_modules)


def _clear_incomplete_plugin(previous_modules: set[str]) -> None:
    # Python 会保留首次导入时已经加载成功的子模块，回退前清理本次新增的插件子模块。
    for module in sys.modules.keys() - previous_modules:
        if module.startswith(f"{PACKAGE}."):
            del sys.modules[module]


def _load_plugin_checkout(installed_error: ModuleNotFoundError, previous_modules: set[str]) -> None:
    root = os.environ.get("HERMES_PLUGIN_ROOT", "").strip()
    if not root:
        # 在环境未指定检出时保留安装包的原始错误和配置说明。
        raise RuntimeError(
            "无法导入 Hermes 网关插件包。请安装 open-android-intelligence-hermes-gateway，"
            "或设置 HERMES_PLUGIN_ROOT 指向本地检出。"
        ) from installed_error
    previous_path = sys.path.copy()
    sys.path[:] = [root, *(path for path in previous_path if path != root)]
    loaded = False
    try:
        importlib.import_module(PACKAGE)
        loaded = True
    finally:
        if not loaded:
            sys.path[:] = previous_path
            _clear_incomplete_plugin(previous_modules)


def hermes_account_cli() -> str:
    """插件仓中的账号管理 CLI 命令。

    网关插件已拆为独立仓库，脚本不再位于主仓根。未提供插件仓路径时直接
    抛错，而不是让命令落空后把"网关就绪"判成通过。
    """
    root = os.environ.get("HERMES_PLUGIN_ROOT", "").strip()
    if not root:
        # 账号管理入口依赖独立插件仓的 CLI。
        raise RuntimeError(
            "需要 HERMES_PLUGIN_ROOT 指向 hermes-gateway-plugin 仓库，"
            "其中提供 tools/hermes-account.py"
        )
    return f'python3 "{root}/tools/hermes-account.py"'
