import os
import re
import subprocess

from quality.findings import Finding
from quality.git_sources import git, names, read_worktree_source

# 这些入口会被开发者、Git 或流水线直接调用，须核对 Git 中实际提交的权限。
ENTRYPOINTS = (
    ".githooks/pre-commit", "apps/android/gradlew", "tools/download-latest-apk", "tools/run-node24",
    "apps/android/tools/build_distribution_apk.sh", "apps/android/tools/distribution_apk.py",
)
PRIVATE = {
    ".worktrees/trash/item", ".toolchains/tool", ".codex/config.toml", ".claude/settings.json",
    ".codebuddy/config", ".trae/config", ".agents/skills/local", ".idea/workspace.xml", ".vscode/settings.json",
    ".env", ".env.local", "signing/release.keystore", "signing/release.jks", "apps/android/local.properties",
    "tools/node_modules/pkg/index.js", "apps/android/app/build/out", "apps/android/.gradle/cache",
    "dist/bundle.js", "artifacts/output", "preview.apk", "release.aab", ".DS_Store", "Thumbs.db",
    "trace.log", "session.tmp", "file.swp", "file.swo", "logs/out", "tmp/out", "coverage/index.html",
    "test-results/output.xml", "result.lcov", "third_party/tailscale/source", ".superpowers/cache",
}
VISIBLE = {".env.example", "module/tests/case.py", "module/oai-core/source.py", "module/runtime/source.py"}


def executable_findings(ref, base):
    # 本机 core.filemode=false 时，chmod 成功也不能说明新检出可执行。
    command = ("ls-tree", "-r", "-z", "HEAD") if ref == "HEAD" else ("ls-files", "--stage", "-z")
    prior = set(names(git("ls-tree", "-r", "-z", "--name-only", base, "--", *ENTRYPOINTS)))
    for record in names(git(*command, "--", *ENTRYPOINTS)):
        metadata, path = record.split("\t", 1)
        prior.discard(path)
        if metadata.split()[0] != "100755":
            message = f"入口缺少执行权限，请用 git add --chmod=+x -- {path} 暂存"
            yield Finding(path, 1, "executable-mode", message)
    for path in prior.intersection(ENTRYPOINTS):
        yield Finding(path, 1, "missing-entrypoint", "请恢复工程入口，迁移时同步更新调用方与入口清单")


def document_findings(ref, base):
    # 只检查新纳入版本控制的文档。保留本地草稿和历史记录，改名后按新路径判断。
    revisions = ["--cached"] if ref == ":" else [base, "HEAD"] if ref else ["HEAD"]
    changes = git("diff", "--name-only", "--no-renames", "--diff-filter=A", "-z", *revisions, "--", "*.md")
    for path in names(changes):
        if path.startswith(("docs/reports/", "docs/reviews/", "docs/plans/")) or re.search(
            r"(?:^|/)[0-9]{4}-[0-9]{2}-[0-9]{2}-[^/]+\.md$", path
        ):
            yield Finding(path, 1, "temporary-document", "请把过程记录放在 Issue 或 PR，长期约定原地更新活文档")


def ignored_paths(directory, rules):
    # 让 Git 解释例外和根目录锚点，隔离个人排除列表以及提交钩子继承的工作树。
    directory.mkdir()
    (directory / ".gitignore").write_bytes(rules)
    env = {key: value for key, value in os.environ.items() if not key.startswith("GIT_")}
    subprocess.run(["git", "init", "-q", "--template="], cwd=directory, env=env, check=True)
    probe = b"".join(os.fsencode(path) + b"\0" for path in sorted(PRIVATE | VISIBLE))
    result = subprocess.run(
        ["git", "-c", f"core.excludesFile={os.devnull}", "check-ignore", "--no-index", "-z", "--stdin"],
        input=probe, capture_output=True, cwd=directory, env=env,
    )
    if result.returncode not in (0, 1):
        result.check_returncode()
    return set(names(result.stdout))


def repository_findings(ref, base, scratch):
    yield from executable_findings(ref, base)
    yield from document_findings(ref, base)
    path = ".gitignore"
    command = ["ls-files", "-z"] if ref != "HEAD" else ["ls-tree", "--name-only", "-z", "HEAD"]
    if ref and git(*command, "--", path):
        rules = git("cat-file", "blob", ":.gitignore" if ref == ":" else "HEAD:.gitignore")
    else:
        rules = None if ref else read_worktree_source(path)
    if rules is None and not git("ls-tree", base, "--", path):
        return
    ignored = ignored_paths(scratch, rules or b"")
    for name in PRIVATE - ignored:
        yield Finding(path, 1, "ignore-private", f"请补充忽略规则，避免误提交 {name}")
    for name in VISIBLE & ignored:
        yield Finding(path, 1, "ignore-source", f"请缩小忽略范围，让 Git 能跟踪 {name}")
