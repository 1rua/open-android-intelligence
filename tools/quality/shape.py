import ast

import lizard
import tree_sitter_bash
from quality.findings import MAX_COMPLEXITY, MAX_FUNCTION_LINES, MAX_NESTING, Finding
from tree_sitter import Language, Parser

PYTHON_BLOCKS = (ast.If, ast.For, ast.AsyncFor, ast.While, ast.Try, ast.TryStar, ast.With, ast.AsyncWith, ast.Match)
BASH_BLOCKS = {"if_statement", "for_statement", "c_style_for_statement", "while_statement", "case_statement"}


def over_limit(path, start, end, rule, value, maximum):
    if value > maximum:
        # 对超限的函数报告实际值和阈值。
        yield Finding(path, start, rule, f"实际为 {value}，上限为 {maximum}", end)


def python_depth(node):
    if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)):
        return 0
    return int(isinstance(node, PYTHON_BLOCKS)) + max(map(python_depth, ast.iter_child_nodes(node)), default=0)


def exception_shape(path, handler):
    types = handler.type.elts if isinstance(handler.type, ast.Tuple) else [handler.type]
    broad = {"Exception", "BaseException", "builtins.Exception", "builtins.BaseException"}
    if any(error is None or ast.unparse(error) in broad for error in types):
        # 即使有日志，也不能用语言的顶层异常类型掩盖真正的错误边界。
        yield Finding(path, handler.lineno, "broad-except", "请捕获此操作可处理的具体异常")
    if len(handler.body) != 1:
        return
    action = handler.body[0]
    if isinstance(action, ast.Return) and (action.value is None or ast.unparse(action.value) == "None"):
        # 空结果无法说明失败原因，应记录或转交明确的错误。
        yield Finding(path, handler.lineno, "silent-except", "捕获异常后直接返回空值会丢失失败原因")


def python_shape(path, source):
    try:
        tree = ast.parse(source, filename=path)
    except SyntaxError as error:
        yield Finding(path, error.lineno or 1, "python-syntax", error.msg)
        return
    for node in ast.walk(tree):
        if isinstance(node, ast.ExceptHandler):
            yield from exception_shape(path, node)
        if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)):
            start, end = node.lineno, node.end_lineno
            yield from over_limit(path, start, end, "function-length", end - start + 1, MAX_FUNCTION_LINES)
            depth = max(map(python_depth, node.body), default=0)
            yield from over_limit(path, start, end, "max-nesting", depth, MAX_NESTING)


def lizard_shape(path, source):
    for function in lizard.analyze_file.analyze_source_code(path, source).function_list:
        start, end = function.start_line, function.end_line
        yield from over_limit(path, start, end, "function-length", end - start + 1, MAX_FUNCTION_LINES)
        yield from over_limit(path, start, end, "complexity", function.cyclomatic_complexity, MAX_COMPLEXITY)


def bash_functions(node):
    if node.type == "function_definition":
        yield node
    for child in node.named_children:
        yield from bash_functions(child)


def bash_metrics(node):
    if node.type == "function_definition":
        return 0, 0
    children = [bash_metrics(child) for child in node.named_children]
    branches = node.type in (BASH_BLOCKS - {"case_statement"}) | {"case_item", "elif_clause"}
    branches += sum(child.type in {"&&", "||"} for child in node.children)
    depth = int(node.type in BASH_BLOCKS) + max((item[1] for item in children), default=0)
    return branches + sum(item[0] for item in children), depth


def bash_shape(path, source):
    parser = Parser(Language(tree_sitter_bash.language()))
    tree = parser.parse(source.encode("utf-8"))
    for function in bash_functions(tree.root_node):
        start, end = function.start_point.row + 1, function.end_point.row + 1
        branches, depth = bash_metrics(function.child_by_field_name("body"))
        yield from over_limit(path, start, end, "function-length", end - start + 1, MAX_FUNCTION_LINES)
        yield from over_limit(path, start, end, "complexity", branches + 1, MAX_COMPLEXITY)
        yield from over_limit(path, start, end, "max-nesting", depth, MAX_NESTING)
