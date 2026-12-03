import json
import os
import subprocess
import sys
import xml.etree.ElementTree as ET
from collections import defaultdict
from pathlib import Path
from tempfile import TemporaryDirectory

from quality.findings import Finding
from quality.git_sources import language_of
from quality.rust_checks import rust_findings
from quality.shape import bash_shape, java_shape, lizard_shape, python_shape


def run(command, target, issue_code=1, env=None):
    completed = subprocess.run(command, cwd=target, env=env, capture_output=True, text=True, check=False)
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
        yield Finding(relative(result["filename"], target), result["location"]["row"], result["code"], result["message"])


def python_findings(root, config_dir, target, paths):
    yield from ruff(root, config_dir, target, paths)
    command = [
        sys.executable, "-m", "pylint", f"--rcfile={os.devnull}", "--source-roots=.",
        "--disable=all", "--enable=cyclic-import", "--persistent=no", "--reports=no",
        "--score=no", "--output-format=json", "--", *paths,
    ]
    # Pylint 使用位掩码返回状态，8 表示重构类诊断。
    for result in json_output(command, target, issue_code=8):
        path = python_cycle_location(result, paths, target)
        yield Finding(path, 1, result["symbol"], result["message"])


def python_cycle_location(result, paths, target):
    # Pylint 在扫描结束后报告循环，原路径可能与循环无关。
    first_module = result["message"].removeprefix("Cyclic import (").split(" -> ", 1)[0]
    module_path = first_module.replace(".", "/")
    return next((path for path in paths if path in {f"{module_path}.py", f"{module_path}/__init__.py"}),
                relative(result["path"], target))


def eslint(root, config_dir, target, paths):
    results = json_output([
        "node", str(root / "node_modules/eslint/bin/eslint.js"), "--no-config-lookup",
        "--config", str(config_dir / "eslint.config.mjs"), "--format=json", "--", *paths,
    ], target, env={**os.environ, "OAI_ESLINT_CHECK_CYCLES": "1"})
    for result in results:
        path = relative(result["filePath"], target)
        for message in result["messages"]:
            yield Finding(path, message.get("line", 1), message["ruleId"] or "syntax", message["message"])


def detekt(root, config_dir, target, paths):
    jar = root / ".toolchains/code-quality/detekt-1.23.8.jar"
    config = config_dir / "tools/quality/detekt.yml"
    # Kotlin 文件已按需复制，传入根目录即可保持命令行长度稳定。
    report = f"detekt-{config_dir.name}.xml"
    run([
        "java", "-jar", str(jar), "--config", str(config), "--language-version", "2.1",
        "--base-path", str(target), "--input", ".", "--report", f"xml:{report}",
    ], target, issue_code=2)
    selected = set(paths)
    yield from (item for item in xml_findings(target, ET.parse(target / report)) if item.path in selected)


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
    java = ["java", "-jar", str(jar)]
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
SHAPE = {"python": python_shape, "rust": lizard_shape, "shell": bash_shape}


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
