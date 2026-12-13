"""核验 Android 界面测试报告和迁移期的存量清单。"""

import argparse
import subprocess
from collections import Counter
from pathlib import Path

from android_app_performance import parse_xml_results


def check_report(directory, classname):
    cases = parse_xml_results(directory)["manifest"]["identities"]
    if not any(case["classname"] == classname for case in cases):
        raise ValueError(f"没有执行要求的测试类 {classname}")
    if any(case["status"] != "passed" for case in cases):
        raise ValueError("界面测试存在未执行或失败的用例")
    print(f"测试报告包含 {len(cases)} 项，要求执行 {classname}")


def check_baseline(base):
    paths = subprocess.check_output(
        ["git", "ls-tree", "-r", "--name-only", base, "--", "apps/android"], text=True,
    ).splitlines()
    source = "apps/android/ci/material-token-baseline.txt"
    # 首次接入以前没有清单。后续只允许从已经登记的文件中移除违规。
    if source not in paths:
        return
    files = [Path(source), *Path("apps/android").glob("*/compose-baseline.xml")]
    for path in files:
        previous = []
        if str(path) in paths:
            previous = subprocess.check_output(["git", "show", f"{base}:{path}"], text=True).splitlines()
        added = Counter(path.read_text(encoding="utf-8").splitlines()) - Counter(previous)
        if added:
            raise ValueError(f"{path} 新增了未获准的豁免行：{list(added)[:3]}")


def main():
    parser = argparse.ArgumentParser()
    commands = parser.add_subparsers(dest="mode", required=True)
    report = commands.add_parser("report")
    report.add_argument("directory", type=Path)
    report.add_argument("classname")
    baseline = commands.add_parser("baseline")
    baseline.add_argument("base")
    args = parser.parse_args()
    if args.mode == "baseline":
        check_baseline(args.base)
    if args.mode == "report":
        check_report(args.directory, args.classname)


if __name__ == "__main__":
    main()
