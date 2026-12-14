"""核验 Android 界面测试报告并禁止静态检查豁免。"""

import argparse
import xml.etree.ElementTree as ET
from pathlib import Path

from android_app_performance import parse_xml_results


def check_report(directory, classname, required):
    cases = parse_xml_results(directory)["manifest"]["identities"]
    if not any(case["classname"] == classname for case in cases):
        raise ValueError(f"没有执行要求的测试类 {classname}")
    missing = set(required) - {case["name"] for case in cases if case["classname"] == classname}
    if missing:
        raise ValueError(f"缺少必测的页面操作 {sorted(missing)}")
    if any(case["status"] != "passed" for case in cases):
        raise ValueError("界面测试存在未执行或失败的用例")
    print(f"测试报告包含 {len(cases)} 项，要求执行 {classname}")


def check_baseline():
    android = Path("apps/android")
    source = android / "ci/material-token-baseline.txt"
    for line in source.read_text(encoding="utf-8").splitlines():
        if line.strip() and not line.startswith("#"):
            raise ValueError(f"{source} 不得豁免源码违规：{line}")
    for path in android.glob("*/compose-baseline.xml"):
        if ET.parse(path).getroot().findall(".//issue"):
            raise ValueError(f"{path} 不得豁免 Compose 诊断")


def main():
    parser = argparse.ArgumentParser()
    commands = parser.add_subparsers(dest="mode", required=True)
    report = commands.add_parser("report")
    report.add_argument("directory", type=Path)
    report.add_argument("classname")
    report.add_argument("--require", nargs="+", default=[])
    commands.add_parser("baseline")
    args = parser.parse_args()
    if args.mode == "baseline":
        check_baseline()
    if args.mode == "report":
        check_report(args.directory, args.classname, args.require)


if __name__ == "__main__":
    main()
