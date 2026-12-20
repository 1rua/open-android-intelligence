import argparse
import json
import subprocess
import sys
from collections import defaultdict
from dataclasses import asdict
from itertools import chain
from pathlib import Path
from tempfile import TemporaryDirectory

from quality.checks import collect_findings
from quality.findings import added_findings, file_length
from quality.git_sources import compared_configs, git, snapshot, snapshot_config, snapshot_pins, source_paths
from quality.repository import repository_findings
from quality.ruff_policy import required_ruff_findings, ruff_policy_findings


def parse_args():
    # 默认检查未提交改动，也提供暂存区、提交区间和全仓审计三种模式。
    parser = argparse.ArgumentParser(description="检查自有源码和测试的代码质量")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--staged", action="store_true", help="比较暂存区和 HEAD")
    mode.add_argument("--base", help="比较指定提交和 HEAD")
    mode.add_argument("--all", action="store_true", help="完整扫描，不扣除历史违规")
    parser.add_argument("--json", action="store_true", help="输出结构化诊断")
    return parser.parse_args()


def findings_by_path(root, config, target, sources):
    findings = defaultdict(list)
    for path, lines in sources.items():
        findings[path].extend(file_length(path, lines))
    required = set(required_ruff_findings(target, sources))
    configured = collect_findings(root, config, target, sources)
    for finding in chain(required, (item for item in configured if item not in required)):
        if finding.path not in sources:
            # 上下文文件中的编译错误需阻止检查并显示实际位置。
            raise RuntimeError(f"{finding.path}:{finding.line}: {finding.message}")
        findings[finding.path].append(finding)
    return findings


def compare_sources(root, config, before_dir, before, after_dir, after):
    current = findings_by_path(root, config, after_dir, after)
    previous = findings_by_path(root, config, before_dir, before)
    return [
        finding
        for path, diagnostics in current.items()
        for finding in added_findings(diagnostics, previous[path], before.get(path, []), after[path])
    ]


def inspect_sources(options):
    root = Path.cwd()
    base = git("rev-parse", "--verify", "--end-of-options", f"{options.base or 'HEAD'}^{{commit}}").decode().strip()
    ref = ":" if options.staged else "HEAD" if options.base else None
    current_pins = snapshot_pins(ref)
    previous_pins = set() if options.all else snapshot_pins(base)
    paths = source_paths(ref, base, options.all, current_pins, previous_pins - current_pins)
    with TemporaryDirectory(prefix="oai-quality-") as directory:
        scratch = Path(directory)
        after_dir = scratch / "after"
        config = snapshot_config(root, scratch / "config", ref)
        policy_findings = ruff_policy_findings(root, config, scratch / "ruff-probe")
        policy_findings.update(repository_findings(ref, base, scratch / "repository-probe"))
        if not paths:
            return policy_findings
        after = snapshot(paths, after_dir, ref, current_pins)
        if options.all:
            current = findings_by_path(root, config, after_dir, after)
            return policy_findings.union(*current.values())
        before_dir = scratch / "before"
        before = snapshot(after, before_dir, base, previous_pins)
        previous_config = snapshot_config(root, scratch / "previous-config", base)
        # 规则变化时也以基线规则检查本次改动，防止放宽规则掩盖新增违规。
        return policy_findings.union(
            item
            for policy in compared_configs(config, previous_config)
            for item in compare_sources(root, policy, before_dir, before, after_dir, after)
        )


def report(findings, as_json):
    if as_json:
        print(json.dumps([asdict(finding) for finding in sorted(findings)], ensure_ascii=False))
        return
    for finding in sorted(findings):
        print(f"{finding.path}:{finding.line}: {finding.rule}: {finding.message}")
    # 区分检查通过和有待处理的诊断数。
    print(f"代码质量检查发现 {len(findings)} 项。" if findings else "代码质量检查通过。")


def main():
    options = parse_args()
    try:
        findings = inspect_sources(options)
    except (OSError, ValueError, RuntimeError, subprocess.CalledProcessError) as error:
        # 检查器故障须阻止继续提交，并保留故障原因。
        details = getattr(error, "stderr", None)
        if isinstance(details, bytes):
            details = details.decode(errors="replace").strip()
        print(f"代码质量检查未能完成：{details or error}", file=sys.stderr)
        return 2
    report(findings, options.json)
    return int(bool(findings))


if __name__ == "__main__":
    sys.exit(main())
