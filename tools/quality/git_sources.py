import os
import subprocess
from io import BytesIO
from pathlib import Path
from tomllib import loads

from quality.pinned_sources import pinned_sources

SHELL_ENTRYPOINTS = {"tools/download-latest-apk", "tools/run-node24"}
LANGUAGES = {
    suffix: language
    for language, suffixes in {
        "python": (".py", ".pyi"),
        "javascript": (".js", ".mjs", ".cjs", ".jsx", ".ts", ".mts", ".cts", ".tsx"),
        "kotlin": (".kt", ".kts"),
        "java": (".java",),
        "rust": (".rs",),
        "shell": (".sh", ".bash"),
    }.items()
    for suffix in suffixes
}


def rust_workspace_file(path):
    return path.startswith("plugins/") and Path(path).name in {"Cargo.toml", "Cargo.lock"}


def language_of(path):
    if rust_workspace_file(path):
        return "rust"
    if path in SHELL_ENTRYPOINTS or path.startswith(".githooks/"):
        return "shell"
    return LANGUAGES.get(Path(path).suffix)


def git(*args):
    return subprocess.check_output(["git", *args], stderr=subprocess.PIPE)


def names(raw_paths):
    return (os.fsdecode(path) for path in raw_paths.split(b"\0") if path)


def changed_paths(*refs):
    return names(git("diff", "--name-only", "-z", "--no-renames", "--diff-filter=ACDMT", *refs, "--"))


def all_sources(ref=None):
    if ref:
        return tracked_blobs(ref)
    return names(git("ls-files", "-z", "--cached", "--others", "--exclude-standard"))


def source_paths(ref, base, full, pinned, newly_unpinned):
    if full:
        return sorted({path for path in all_sources() if language_of(path)} - pinned)
    if ref == ":":
        changes = set(changed_paths("--cached"))
    elif ref == "HEAD":
        changes = set(changed_paths(base, "HEAD"))
    else:
        changes = set(changed_paths("HEAD"))
        changes.update(names(git("ls-files", "-z", "--others", "--exclude-standard")))
    selected = {path for path in (changes | newly_unpinned) - pinned if language_of(path)}
    languages = {CONFIG_LANGUAGES[path] for path in changes & CONFIG_LANGUAGES.keys()}
    # 跨文件导入检查也覆盖未直接修改的自有模块。
    languages.update({language_of(path) for path in selected} & {"javascript", "python"})
    if languages:
        selected.update(path for path in all_sources(ref) if path not in pinned and language_of(path) in languages)
    if any(path.startswith("plugins/") and language_of(path) == "rust" for path in selected):
        # 即便本次只删除模块，也要用工作区清单检查剩余 crate。
        selected.add("plugins/Cargo.toml")
    return sorted(selected)


def snapshot_pins(ref):
    blobs = tracked_blobs(ref) if ref else None
    return pinned_sources(lambda paths: snapshot_contents(paths, blobs))


def tracked_blobs(ref):
    options = ("ls-files", "--stage", "-z") if ref == ":" else ("ls-tree", "-r", "-z", ref)
    result = {}
    for record in names(git(*options)):
        metadata, path = record.split("\t", 1)
        mode, second, third = metadata.split()
        if mode in {"100644", "100755"}:
            result[path] = second if ref == ":" else third
        elif mode == "120000":
            result[path] = None
    return result


def context_files(targets, blobs):
    # 基线中独有的 Python 模块仍参与导入解析，例如遮蔽同名的命名空间包。
    languages = {language_of(path) for path in targets} & {"rust", "javascript", "python"}
    if not languages:
        return set()
    candidates = blobs if blobs is not None else all_sources()
    return {path for path in candidates if language_of(path) in languages}


CONFIG_LANGUAGES = {
    "pyproject.toml": "python",
    "eslint.config.mjs": "javascript",
    "tools/quality/detekt.yml": "kotlin",
    "tools/quality/checkstyle.xml": "java",
    "tools/quality/clippy.toml": "rust",
}


def ruff_policy_present(file):
    return "lint" in loads(file.read_text(encoding="utf-8")).get("tool", {}).get("ruff", {})


def compared_configs(current, previous):
    altered = False
    for path in CONFIG_LANGUAGES:
        latest, old = current / path, previous / path
        if not latest.is_file():
            if old.is_file():
                # 配置入口消失会使后续检查失去该语言的规则。
                raise RuntimeError(f"代码检查配置已删除：{path}")
            continue
        if old.is_file() and (path != "pyproject.toml" or ruff_policy_present(old)):
            altered |= latest.read_bytes() != old.read_bytes()
        else:
            write_snapshot(previous, path, latest.read_bytes())
    return (current, previous) if altered else (current,)


def snapshot_config(root, target, ref):
    target.mkdir()
    config = tracked_blobs(ref) if ref else None
    sources = ((path, read_worktree_source(path)) for path in CONFIG_LANGUAGES) if config is None else read_git_blobs(CONFIG_LANGUAGES, config)
    for path, contents in sources:
        if contents is not None:
            write_snapshot(target, path, contents)
    if (root / "node_modules").is_dir():
        (target / "node_modules").symlink_to(root / "node_modules", target_is_directory=True)
    return target


def write_snapshot(target, path, contents):
    destination = target / path
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_bytes(contents)


def snapshot(paths, target, ref, pinned):
    blobs = tracked_blobs(ref) if ref else None
    result = {}
    targets = set(paths) - pinned
    context = context_files(targets, blobs) - pinned
    # 循环分析按源码列表识别脚本入口，因此基线独有的入口也要纳入分析。
    targets.update(path for path in context if language_of(path) == "python")
    paths = sorted(targets | context)
    for path, contents in snapshot_contents(paths, blobs):
        write_snapshot(target, path, contents)
        if path in targets:
            result[path] = contents.decode("utf-8").splitlines()
    return result


def snapshot_contents(paths, blobs):
    if blobs is not None:
        yield from read_git_blobs(paths, blobs)
        return
    for path in paths:
        contents = read_worktree_source(path)
        if contents is not None:
            yield path, contents


def read_git_blobs(paths, blobs):
    paths = [path for path in paths if path in blobs]
    if not paths:
        return
    for path in paths:
        if blobs[path] is None:
            # 源码路径必须是仓库中独立可审查的文件。
            raise RuntimeError(f"源码路径不能是符号链接：{path}")
    requests = "".join(f"{blobs[path]}\n" for path in paths).encode()
    result = subprocess.run(["git", "cat-file", "--batch"], input=requests, capture_output=True, check=True)
    data = BytesIO(result.stdout)
    for path in paths:
        parts = data.readline().split()
        if len(parts) != 3 or parts[1] != b"blob":
            # 提交范围缺少实际内容时停止检查，防止将其误判为通过。
            raise RuntimeError(f"无法读取 Git 源文件：{path}")
        size = int(parts[2])
        contents = data.read(size)
        if len(contents) != size or data.read(1) != b"\n":
            # 报告中断或截断的源文件读取。
            raise RuntimeError(f"Git 源文件读取不完整：{path}")
        yield path, contents


def read_worktree_source(path):
    source = Path(path)
    if source.is_symlink():
        # 暂存区和本地检查遵循同一源码读取规则。
        raise RuntimeError(f"源码路径不能是符号链接：{path}")
    return source.read_bytes() if source.is_file() else None
