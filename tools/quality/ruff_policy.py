import sys

from quality.checks import json_output, relative, ruff
from quality.findings import Finding
from quality.git_sources import language_of, write_snapshot

REQUIRED_RULE = "F401"


def ruff_policy_findings(root, config, probe):
    path = "pyproject.toml"
    if not (config / path).is_file():
        return set()
    # 使用 Ruff 解析实际配置，兼容规则前缀和追加选择，配置单独变动也能验证。
    sample = "required.py"
    write_snapshot(probe, sample, b"import oai_quality_unused_import\n")
    if any(item.rule == REQUIRED_RULE for item in ruff(root, config, probe, [sample])):
        return set()
    message = f"Ruff 配置须启用未使用导入检查（{REQUIRED_RULE}）"
    return {Finding(path, 1, "ruff-policy", message)}


def required_ruff_findings(target, sources):
    paths = [path for path in sources if language_of(path) == "python"]
    if not paths:
        return
    # 使用独立规则检查实际路径，路径例外等配置不能屏蔽这项检查。
    results = json_output([
        sys.executable, "-m", "ruff", "check", "--isolated", "--select", REQUIRED_RULE,
        "--target-version=py312", "--no-cache", "--ignore-noqa", "--output-format=json", "--", *paths,
    ], target)
    for result in results:
        if result["code"] == REQUIRED_RULE:
            path = relative(result["filename"], target)
            yield Finding(path, result["location"]["row"], REQUIRED_RULE, result["message"])
