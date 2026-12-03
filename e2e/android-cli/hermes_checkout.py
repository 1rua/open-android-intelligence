import importlib
import os
import sys


def ensure_plugin_importable() -> None:
    """让网关插件包可导入。

    插件已拆为独立仓库，主仓不再持有其源码。优先使用已安装的包；只有在未
    安装时才回退到 HERMES_PLUGIN_ROOT 指向的 checkout，方便本地开发。两者都
    不可用时明确报错，不让"缺少插件"伪装成后续步骤的其它失败。
    """
    package = "open_android_intelligence_gateway"
    try:
        importlib.import_module(package)
        return
    except ModuleNotFoundError as error:
        if error.name != package:
            raise
        _add_plugin_checkout(package, error)


def _add_plugin_checkout(package: str, missing: ModuleNotFoundError) -> None:
    root = os.environ.get("HERMES_PLUGIN_ROOT", "").strip()
    if root and root not in sys.path:
        sys.path.insert(0, root)
        try:
            importlib.import_module(package)
            return
        except ModuleNotFoundError as error:
            sys.path.remove(root)
            if error.name != package:
                raise
    # 提示已知的两种插件安装途径，并保留原始导入失败。
    raise RuntimeError(
        "无法导入 Hermes 网关插件包。请安装它"
        "（pip install open-android-intelligence-hermes-gateway），"
        "或设置 HERMES_PLUGIN_ROOT 指向 hermes-gateway-plugin 仓库的本地检出。"
    ) from missing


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
