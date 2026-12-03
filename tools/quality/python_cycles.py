import ast
import json
import re
import sys
from collections import defaultdict
from io import StringIO
from keyword import iskeyword
from pathlib import Path

PYTHON_SHEBANG = re.compile(rb"^#![ \t]*(?:\S*/)?(?:env[ \t]+(?:-S[ \t]+)?)?(?:\S*/)?(?:python|pypy)[\d.]*(?:\s|$)")


def has_script_entry(source):
    content = source.read_bytes()
    if PYTHON_SHEBANG.match(content.partition(b"\n")[0]):
        return True
    if b"__main__" not in content:
        return False
    try:
        module = ast.parse(content, filename=source)
    except SyntaxError as error:
        # Ruff 已排除已知语法错误，解析器仍有分歧时报告位置和原因。
        raise RuntimeError(f"无法解析 Python 脚本入口 {source}:{error.lineno}：{error.msg}") from error
    return any(is_main_guard(statement) for statement in module.body)


def is_main_guard(statement):
    match statement:
        case ast.If(test=ast.Compare(ops=[ast.Eq()], left=left, comparators=[right])):
            return {ast.unparse(left), ast.unparse(right)} == {"__name__", "'__main__'"}
        case _:
            return False


def script_entries(target, sources):
    entries = defaultdict(set)
    for path in sources:
        if path.parent == Path(".") or path.suffix != ".py" or path.name == "__init__.py":
            continue
        # 无法用常规 import 语句导入的路径也可由文件名直接运行，例如 tools/example-cli。
        script_only = any(not name.isidentifier() or iskeyword(name) for name in (path.parent.name, path.stem))
        if script_only or has_script_entry(target / path):
            entries[path.parent].add(path.stem)
    return entries


def python_cycle_scopes(target, paths):
    # 包导入从仓库根解析，脚本才会将入口所在目录用作导入根。
    yield Path("."), paths, None
    sources = list(map(Path, paths))
    for scope, entries in sorted(script_entries(target, sources).items()):
        members = [path.relative_to(scope).as_posix() for path in sources if path.is_relative_to(scope)]
        if len(members) > 1:
            yield scope, members, entries


def reachable_modules(graph, entries):
    pending = list(entries)
    reachable = set(entries)
    while pending:
        imports = set(graph.get(pending.pop(), ())) - reachable
        pending.extend(imports)
        reachable.update(imports)
    return reachable


def pylint_report(options):
    # 复用 Pylint 已解析的导入图及循环诊断，脚本作用域只报告入口能到达的循环。
    from pylint.checkers.imports import ImportsChecker
    from pylint.lint import Run
    from pylint.reporters.json_reporter import JSONReporter

    reporter = JSONReporter(StringIO())
    linter = Run(options, reporter=reporter, exit=False).linter
    imports = next(checker for checker in linter.get_checkers() if isinstance(checker, ImportsChecker))
    graph, excluded = imports.get_map_data()
    print(json.dumps({
        "diagnostics": [reporter.serialize(message) for message in reporter.messages],
        "imports": {module: sorted(dependencies - excluded[module]) for module, dependencies in graph.items()},
    }))
    return linter.msg_status


if __name__ == "__main__":
    sys.exit(pylint_report(sys.argv[1:]))
