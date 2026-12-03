import os
import subprocess
from io import BytesIO
from pathlib import Path

# 保留按上游摘要固定的原文和 KaTeX 离线发行产物。
PINNED_SOURCES = (
    "apps/android/conversation-ui/src/main/assets/katex/",
    "integrations/oai-android-mcp/test/fixtures/dsh-remote/",
    "tools/remote/fixtures/",
    "tools/remote-interop/fixtures/",
    "tools/remote-interop/harness-fixtures/",
    "tools/remote-interop/release-fixtures/",
    "tools/remote-server/fixtures/",
)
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
    if path.startswith(PINNED_SOURCES):
        return None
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
    return names(git("diff", "--name-only", "-z", "--no-renames", "--diff-filter=ACMT", *refs, "--"))


def source_paths(staged, base, full):
    if staged:
        candidates = changed_paths("--cached")
    elif base:
        candidates = changed_paths(base, "HEAD")
    elif full:
        candidates = names(git("ls-files", "-z", "--cached", "--others", "--exclude-standard"))
    else:
        untracked = names(git("ls-files", "-z", "--others", "--exclude-standard"))
        candidates = (*changed_paths("HEAD"), *untracked)
    return sorted({path for path in candidates if language_of(path)})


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
    languages = {language_of(path) for path in targets} & {"rust", "javascript"}
    if not languages:
        return set()
    candidates = blobs if blobs is not None else names(git("ls-files", "-z", "--cached", "--others", "--exclude-standard"))
    return {path for path in candidates if language_of(path) in languages}


CONFIG_FILES = (
    "pyproject.toml",
    "eslint.config.mjs",
    "tools/quality/detekt.yml",
    "tools/quality/checkstyle.xml",
    "tools/quality/clippy.toml",
)


def snapshot_config(root, target, ref):
    target.mkdir()
    config = tracked_blobs(ref) if ref else None
    sources = ((path, read_worktree_source(path)) for path in CONFIG_FILES) if config is None else read_git_blobs(CONFIG_FILES, config)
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


def snapshot(paths, target, ref=None):
    blobs = tracked_blobs(ref) if ref else None
    result = {}
    targets = set(paths)
    context = context_files(targets, blobs)
    paths = sorted(targets | context)
    sources = ((path, read_worktree_source(path)) for path in paths) if blobs is None else read_git_blobs(paths, blobs)
    for path, contents in sources:
        if contents is None:
            continue
        write_snapshot(target, path, contents)
        if path in targets:
            result[path] = contents.decode("utf-8").splitlines()
    return result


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
