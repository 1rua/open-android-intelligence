"""通话记录边界检查共用现有 Kotlin 词法扫描，忽略注释及字符串中的声明示例。"""

import re
import sys
from pathlib import Path

TOOLS = Path(__file__).resolve().parents[3] / "tools"
if str(TOOLS) not in sys.path:
    sys.path.insert(0, str(TOOLS))

from kotlin_lex import kotlin_delimiter_pairs, kotlin_non_code_spans, mask_kotlin_non_code

ALLOWED_PRODUCTION_DEPENDENCIES = {
    ("implementation", 'project(":capability-ports")'),
    ("implementation", 'project(":capability-sync-runtime")'),
    ("implementation", 'project(":core-model")'),
    ("implementation", 'project(":encrypted-store")'),
    ("implementation", '"org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0"'),
}
ALLOWED_TEST_DEPENDENCIES = {("testImplementation", '"junit:junit:4.13.2"')}
DECLARATION = re.compile(r"\b(\w+)\s*([({])")
STOP_SIGNATURE = re.compile(
    r"\boverride\s+fun\s+onStopJob\s*\(\s*\w+\s*:\s*(?:android\.app\.job\.)?JobParameters\s*\)"
    r"\s*:\s*Boolean\s*([={])"
)


def without_comments(source: str) -> str:
    """Gradle 依赖和列名需要保留真实字面量，去掉注释避免出现伪声明。"""
    masked = list(source)
    for kind, begin, end in kotlin_non_code_spans(source):
        if kind.endswith("_comment"):
            masked[begin:end] = " " * (end - begin)
    return "".join(masked)


def top_level(code, pattern):
    """只遍历当前作用域的声明，跳过嵌套块、调用和构造器默认参数。"""
    pairs = kotlin_delimiter_pairs(code)
    position = 0
    for match in pattern.finditer(code):
        while position < match.start():
            position = pairs.get(position, position) + 1
        if position == match.start():
            yield match


def class_body(code, name):
    pattern = re.compile(rf"\bclass\s+{name}\b")
    declaration = next(top_level(code, pattern), None)
    if not declaration:
        return None
    pairs = kotlin_delimiter_pairs(code)
    position = declaration.end()
    while position < len(code):
        if code[position] == "{" and position in pairs:
            return code[position + 1:pairs[position]]
        position = pairs.get(position, position) + 1
    return None


def _on_stop_job_uses_fresh_runtime_factory(source: str) -> bool:
    """停止时必须重新取得当前运行时，拒绝旁支、同名重载和拼接返回值。"""
    code = class_body(mask_kotlin_non_code(source), "CallLogSyncJobService")
    if not code:
        return False
    method = next(top_level(code, STOP_SIGNATURE), None)
    if not method:
        return False
    result = code[method.end():]
    if method[1] == "{":
        end = kotlin_delimiter_pairs(code).get(method.end() - 1)
        if end is None:
            return False
        body = code[method.end():end]
        returns = list(top_level(body, re.compile(r"\breturn\b")))
        if len(returns) != 1 or len(re.findall(r"\breturn\b", body)) != 1:
            return False
        result = body[returns[0].end():]
    return re.fullmatch(
        r"\s*retryCallLogJobAfterStop\s*\{\s*CallLogRuntimeFactoryRegistry\s*\.\s*create\s*"
        r"\(\s*applicationContext\s*\)\s*;?\s*}\s*;?\s*", result,
    ) is not None


def dependency_declarations(build: str) -> list[tuple[str, str]]:
    code = mask_kotlin_non_code(build)
    clean = without_comments(build)
    pairs = kotlin_delimiter_pairs(code)
    blocks = list(top_level(code, re.compile(r"\bdependencies\s*\{")))
    if not blocks:
        raise ValueError("缺少模块依赖块")
    declarations = []
    for block in blocks:
        end = pairs[block.end() - 1]
        body = code[block.end():end]
        for match in top_level(body, DECLARATION):
            if match[2] != "(":
                continue
            start = block.end() + match.end()
            argument = clean[start:pairs[start - 1]]
            declarations.append((match[1], " ".join(argument.split())))
    return declarations


def assert_production_dependencies_allowed(build: str) -> None:
    declared = dependency_declarations(build)
    allowed = ALLOWED_PRODUCTION_DEPENDENCIES | ALLOWED_TEST_DEPENDENCIES
    if sorted(declared) != sorted(allowed):
        raise AssertionError(f"通话记录模块依赖不符合白名单 {sorted(declared)!r}")
