"""读取 Git 差异并保留文件路径及重命名前后的归属。"""

import os
import subprocess
import sys
from pathlib import Path


class GitInspectionError(RuntimeError):
    """Git 无法提供完整的变更信息。"""


def _run_git(args: list[str], repository: Path) -> str:
    try:
        result = subprocess.run(["git", *args], cwd=repository, capture_output=True)
    except OSError as error:
        raise GitInspectionError(f"无法执行 git {args[0]}: {error}") from error
    if result.returncode != 0:
        detail = os.fsdecode(result.stderr).strip() or f"退出码 {result.returncode}"
        raise GitInspectionError(f"git {args[0]} 失败: {detail}")
    # 文本模式会把文件名内的回车转成换行，直接解码字节才能保留文件系统路径。
    return os.fsdecode(result.stdout)


def _diff_paths(revisions: list[str], repository: Path) -> list[tuple[str, str]]:
    # Git 的换行输出会转义中文、制表符和换行；以 NUL 分隔才能保留原始路径。
    output = _run_git(["diff", "--name-status", "-z", "-M", *revisions, "--"], repository)
    if not output:
        return []
    if not output.endswith("\0"):
        raise GitInspectionError("Git 差异缺少结尾，无法确认变更范围")
    fields = iter(output[:-1].split("\0"))
    pairs = []
    try:
        for field in fields:
            status = field[:1]
            path = next(fields)
            if status in {"R", "C"}:
                pairs.append(("D", path))
                pairs.append(("A", next(fields)))
            else:
                pairs.append((status, path))
    except StopIteration as error:
        raise GitInspectionError("Git 差异缺少路径，无法确认变更范围") from error
    return pairs


def _untracked_paths(repository: Path) -> list[tuple[str, str]]:
    output = _run_git(["ls-files", "-z", "--others", "--exclude-standard"], repository)
    return [("A", path) for path in output.split("\0") if path]


def changed_paths(repository: Path, base: str | None, head: str | None, staged: bool = False) -> list[tuple[str, str]]:
    """读取 CI 差异及未跟踪文件，读取不完整时交给分类器扩大范围。"""
    if base == "0" * 40:
        return []
    revision = f"{base}...{head or 'HEAD'}" if base else head or "HEAD"
    revisions = ["--cached", revision] if staged else [revision]
    try:
        return list(dict.fromkeys(_diff_paths(revisions, repository) + _untracked_paths(repository)))
    except GitInspectionError as error:
        print(f"警告: {error}，扩大验证范围。", file=sys.stderr)
        return []


def _local_base(repository: Path, since_ref: str | None) -> str:
    if since_ref:
        return _run_git(["rev-parse", "--verify", "--end-of-options", f"{since_ref}^{{commit}}"], repository).strip()
    try:
        return _run_git(["merge-base", "origin/dev", "HEAD"], repository).strip()
    except GitInspectionError as error:
        print(f"警告: {error}，尝试使用 HEAD~1。", file=sys.stderr)
    return _run_git(["rev-parse", "--verify", "HEAD~1"], repository).strip()


def local_changed_paths(repository: Path, since_ref: str | None) -> list[tuple[str, str]]:
    """合并已提交、暂存、未暂存和未跟踪路径，各层保留重命名前后的归属。"""
    base = _local_base(repository, since_ref)
    committed = _diff_paths([base, "HEAD"], repository)
    staged = _diff_paths(["--cached", "HEAD"], repository)
    unstaged = _diff_paths([], repository)
    return list(dict.fromkeys(committed + staged + unstaged + _untracked_paths(repository)))
