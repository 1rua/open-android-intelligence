import logging
import os
import subprocess
from pathlib import Path

_LOGGER = logging.getLogger(__name__)


def resolve_repo_root() -> Path:
    """从当前脚本路径相对向上推导出当前工作区仓库根目录。"""
    current = Path(__file__).resolve()
    for parent in current.parents:
        if (parent / ".git").exists() and (parent / "apps/android").is_dir():
            return parent
    # 当前模块上三级是项目根目录。
    return current.parents[3]


def resolve_main_repo_root(repo_root: Path | None = None) -> Path | None:
    """通过 `git rev-parse --git-common-dir` 推导主仓库根目录（适配 git worktree）。"""
    root = (repo_root or resolve_repo_root()).resolve()
    try:
        proc = subprocess.run(
            ["git", "-C", str(root), "rev-parse", "--git-common-dir"],
            capture_output=True,
            text=True,
            timeout=5.0,
            check=True,
        )
        common_raw = proc.stdout.strip()
        if not common_raw:
            return None
        common_path = Path(common_raw)
        if not common_path.is_absolute():
            common_path = (root / common_path).resolve()
        return common_path.resolve().parent
    except (OSError, subprocess.SubprocessError) as error:
        # 继续使用当前工作树的工具目录，并记录无法获取共有目录的类别。
        _LOGGER.debug("解析 Git 共有目录失败：%s", type(error).__name__)
        return None


def resolve_toolchains_root(repo_root: Path | None = None, component: str = "android-sdk") -> Path:
    """按环境变量 -> 当前工作区 -> 主仓库共有目录顺序解析 `.toolchains` 根目录。"""
    root = (repo_root or resolve_repo_root()).resolve()

    env_val = os.environ.get("OAI_TOOLCHAINS_ROOT", "").strip()
    if env_val:
        candidate = Path(env_val)
        if not candidate.is_absolute():
            candidate = (root / candidate).resolve()
        return candidate

    local_tc = root / ".toolchains"
    # 工作树可能只装了 Node、静态检查工具或留有上次的锁文件。
    if any(os.access(path, os.X_OK) for path in local_tc.glob(component)):
        return local_tc

    main_root = resolve_main_repo_root(root)
    if main_root is not None:
        main_tc = main_root / ".toolchains"
        if main_tc.is_dir():
            return main_tc

    return local_tc


if __name__ == "__main__":
    # 关联树可各自安装 SDK，但默认仍经同一把锁验证。显式工具目录由调用方处理。
    main = resolve_main_repo_root(Path.cwd())
    print(main / ".toolchains" if main else Path.cwd() / ".toolchains")
