import json
import os
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
from collections import defaultdict
from pathlib import Path
from tempfile import TemporaryDirectory

from quality.findings import MAX_FUNCTION_LINES, Finding
from quality.git_sources import language_of
from quality.python_cycles import python_cycle_scopes, reachable_modules
from quality.rust_checks import rust_findings
from quality.shape import bash_shape, java_shape, lizard_shape, python_shape

RUFF_SYNTAX = "invalid-syntax"


def run(command, target, issue_code=1, env=None, input_text=None):
    completed = subprocess.run(command, cwd=target, env=env, input=input_text, capture_output=True, text=True, check=False)
    if completed.returncode not in {0, issue_code}:
        # 报告命令名称、退出码和工具故障原因。
        details = completed.stderr.strip() or completed.stdout.strip()
        raise RuntimeError(f"{Path(command[0]).name} 退出码 {completed.returncode}: {details}")
    return completed.stdout


def json_output(command, target, env=None, issue_code=1):
    output = run(command, target, issue_code=issue_code, env=env)
    try:
        return json.loads(output)
    except json.JSONDecodeError as error:
        # 未生成报告的检查器须给出名称和原始解析错误。
        raise RuntimeError(f"{Path(command[0]).name} 的 JSON 报告无效：{error}") from error


def relative(filename, target):
    path = Path(filename)
    return str(path.relative_to(target) if path.is_absolute() else path)


def ruff(_root, config_dir, target, paths):
    results = json_output([
        sys.executable, "-m", "ruff", "check", "--config", str(config_dir / "pyproject.toml"),
        "--no-cache", "--ignore-noqa", "--output-format=json", "--", *paths,
    ], target)
    for result in results:
        path = relative(result["filename"], target)
        yield Finding(path, result["location"]["row"], result["code"] or RUFF_SYNTAX, result["message"])


def python_findings(root, config_dir, target, paths):
    invalid = set()
    for finding in ruff(root, config_dir, target, paths):
        if finding.rule == RUFF_SYNTAX:
            invalid.add(finding.path)
        yield finding
    # 已报告语法错误的文件不再传给循环或结构检查，其他文件继续检查。
    valid = [path for path in paths if path not in invalid]
    if valid:
        yield from python_cycle_findings(target, valid)
    for path in valid:
        yield from python_shape(path, (target / path).read_text(encoding="utf-8"))


def python_cycle_findings(target, paths):
    reported = set()
    for scope, scoped_paths, entries in python_cycle_scopes(target, paths):
        directory = target / scope
        modules = python_modules(scoped_paths)
        for result in pylint_cycles(directory, scoped_paths, entries):
            finding = python_cycle_finding(result, scope, modules, directory)
            if finding in reported:
                continue
            reported.add(finding)
            yield finding


def pylint_cycles(target, paths, entries):
    # Ruff 负责语法诊断。此处避免 Pylint 在导入已报告的坏文件时重复报错并中止循环扫描。
    options = [
        f"--rcfile={os.devnull}", "--source-roots=.",
        "--disable=all,syntax-error", "--enable=cyclic-import", "--persistent=no", "--reports=no",
        "--score=no", "--", *paths,
    ]
    # Pylint 使用位掩码返回状态，8 表示重构类诊断。
    if entries is None:
        return json_output([sys.executable, "-m", "pylint", "--output-format=json", *options], target, issue_code=8)
    helper = Path(__file__).with_name("python_cycles.py")
    report = json_output([sys.executable, "-P", str(helper), *options], target, issue_code=8)
    reachable = reachable_modules(report["imports"], entries)
    return [result for result in report["diagnostics"] if reachable.intersection(cycle_module_names(result))]


def cycle_module_names(result):
    return result["message"].removeprefix("Cyclic import (").removesuffix(")").split(" -> ")


def python_cycle_finding(result, scope, modules, directory):
    chain = cycle_module_names(result)
    if not all(module in modules for module in chain):
        path = (scope / relative(result["path"], directory)).as_posix()
        return Finding(path, 1, result["symbol"], result["message"])
    # 按真实文件路径固定环起点，保留边的方向，并统一包与脚本解析下的模块别名。
    members = tuple((scope / modules[module]).as_posix() for module in chain)
    first = members.index(min(members))
    ordered = members[first:] + members[:first]
    return Finding(ordered[0], 1, result["symbol"], f"Cyclic import ({' -> '.join(ordered)})")


def python_modules(paths):
    modules = {}
    for path in paths:
        source = Path(path)
        parts = source.parent.parts if source.stem == "__init__" else source.with_suffix("").parts
        modules.setdefault(".".join(parts), path)
    return modules


def eslint(root, config_dir, target, paths):
    results = json_output([
        "node", str(root / "node_modules/eslint/bin/eslint.js"), "--no-config-lookup", "--no-warn-ignored",
        "--config", str(config_dir / "eslint.config.mjs"), "--format=json", "--", *paths,
    ], target, env={**os.environ, "OAI_ESLINT_CHECK_CYCLES": "1"})
    for result in results:
        path = relative(result["filePath"], target)
        for message in result["messages"]:
            yield Finding(path, message.get("line", 1), message["ruleId"] or "syntax", message["message"])


def detekt(root, config_dir, target, paths):
    jar = root / ".toolchains/code-quality/detekt-1.23.8.jar"
    syntax_errors = set()
    for finding in kotlin_parser_findings(jar, target, paths):
        if finding.rule == "syntax":
            syntax_errors.add(finding.path)
        yield finding
    if not syntax_errors:
        yield from detekt_report(jar, config_dir, target, paths)
        return
    valid_paths = [path for path in paths if path not in syntax_errors]
    if valid_paths:
        # Detekt 只检查已解析的文件，避免语法恢复产生噪声或掩盖同批诊断。
        with TemporaryDirectory(prefix="detekt-valid-", dir=target.parent) as directory:
            valid = Path(directory)
            for path in valid_paths:
                destination = valid / path
                destination.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(target / path, destination)
            yield from detekt_report(jar, config_dir, valid, valid_paths)


def detekt_report(jar, config_dir, target, paths):
    config = config_dir / "tools/quality/detekt.yml"
    # Kotlin 文件已按需复制，传入根目录即可保持命令行长度稳定。
    report = f"detekt-{config_dir.name}.xml"
    run([
        "java", "-jar", str(jar), "--config", str(config), "--language-version", "2.1",
        "--base-path", str(target), "--input", ".", "--report", f"xml:{report}",
    ], target, issue_code=2)
    # 历史配置仍可能启用 LongMethod，统一采用语法检查输出的长度诊断。
    selected = set(paths)
    for item in xml_findings(target, ET.parse(target / report)):
        if item.path in selected and item.rule != "LongMethod":
            yield item


def kotlin_parser_findings(jar, target, paths):
    helper = Path(__file__).with_name("KotlinFallbacks.java")
    command = ["java", "-cp", str(jar), str(helper), str(MAX_FUNCTION_LINES + 1)]
    # 路径通过标准输入传递，保持全仓扫描时的命令行长度稳定。
    output = run(command, target, issue_code=0, input_text="\0".join(paths))
    for line in output.splitlines():
        index, rule, start, end, message = line.split("\t", 4)
        yield Finding(paths[int(index)], int(start), rule, message, int(end))


def checkstyle_error(result, reason):
    details = result.stderr.strip() or result.stdout.strip() or reason
    return RuntimeError(f"Checkstyle 退出码 {result.returncode}：{details}")


def checkstyle_report(command, target, report):
    result = subprocess.run(command, cwd=target, capture_output=True, text=True, check=False)
    try:
        document = ET.parse(report)
    except (OSError, ET.ParseError) as error:
        # Java 解析失败时报告可能为空，优先保留 Checkstyle 给出的原始原因。
        raise checkstyle_error(result, f"XML 报告无效：{error}") from error
    errors = len(document.findall("./file/error[@severity='error']"))
    # Checkstyle 返回违规数，系统进程退出码可能只保留最低八位。
    if document.getroot().tag != "checkstyle" or result.returncode not in {errors, errors % 256}:
        raise checkstyle_error(result, "XML 报告与退出码不一致")
    return document


def checkstyle(root, config_dir, target, paths):
    jar = root / ".toolchains/code-quality/checkstyle-10.26.1.jar"
    config = config_dir / "tools/quality/checkstyle.xml"
    # 固定报告语言，保证历史方法长度能与本次结果比较。
    java = ["java", "-Duser.language=en", "-Duser.country=US", "-jar", str(jar)]
    # 不同配置可能依次检查同一份源码快照，每次只读取本次产生的报告。
    with TemporaryDirectory(prefix="checkstyle-", dir=target) as directory:
        report = Path(directory) / "report.xml"
        command = [*java, "-c", str(config), "-f", "xml", "-o", str(report.relative_to(target)), "--", *paths]
        document = checkstyle_report(command, target, report)
    yield from xml_findings(target, document)
    for path in paths:
        output = run([*java, "-t", "--", path], target, issue_code=0)
        yield from java_shape(path, output)


def xml_findings(target, document):
    for file_result in document.findall("file"):
        path = relative(file_result.attrib["name"], target)
        for finding in file_result.findall("error"):
            data = finding.attrib
            rule = data["source"].rsplit(".", 1)[-1]
            yield Finding(path, int(data.get("line", 1)), rule, data["message"])


def shellcheck(_root, _config_dir, target, paths):
    executable = Path(sys.executable).parent / "shellcheck"
    results = json_output([str(executable), "--norc", "--format=json", "--", *paths], target)
    for result in results:
        yield Finding(result["file"], result["line"], f"SC{result['code']}", result["message"])


LINTERS = {"python": python_findings, "javascript": eslint, "kotlin": detekt, "java": checkstyle, "shell": shellcheck, "rust": rust_findings}
SHAPE = {"rust": lizard_shape, "shell": bash_shape}


def collect_findings(root, config_dir, target, sources):
    grouped = defaultdict(list)
    for path in sources:
        grouped[language_of(path)].append(path)
    for language, paths in grouped.items():
        if language in LINTERS:
            yield from LINTERS[language](root, config_dir, target, paths)
        if language in SHAPE:
            for path in paths:
                if language == "rust" and not path.endswith(".rs"):
                    continue
                yield from SHAPE[language](path, (target / path).read_text(encoding="utf-8"))
