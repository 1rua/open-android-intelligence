import json
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from textwrap import indent

ROOT = Path(__file__).resolve().parent.parent
READ = """\
export function readOld(
  load,
) {
  try {
    return load();
  } catch (error) {
    return 0;
  }
}
"""


def java_method(parameter, increments):
    return (
        f"    int count(\n        {parameter}\n    ) {{\n"
        "        int total = 0;\n"
        + "        total++;\n" * increments
        + "        return total;\n    }\n"
    )


def java_class(*methods):
    return "class Counter {\n" + "\n".join(methods) + "}\n"


def java_nested_class(owner, method):
    inner = java_class(method).replace("class Counter", "static class Counter", 1)
    return f"class {owner}\n{{\n" + indent(inner, "    ") + "}\n"


class QualityBaselineTest(unittest.TestCase):
    def setUp(self):
        # 临时 Git 仓库留在忽略的回收目录，便于复查失败现场。
        trash = ROOT / ".worktrees/trash"
        trash.mkdir(parents=True, exist_ok=True)
        self.repo = Path(tempfile.mkdtemp(prefix="quality-baseline-", dir=trash))
        self.git("init", "-q")

    def git(self, *args):
        subprocess.run(["git", *args], cwd=self.repo, check=True, capture_output=True)

    def write(self, path, source):
        (self.repo / path).write_text(source, encoding="utf-8")

    def commit(self, message):
        self.git(
            "-c", "user.name=Quality Test", "-c", "user.email=quality@example.invalid",
            "-c", "core.hooksPath=.githooks", "commit", "-qm", message,
        )

    def baseline(self, path, source, config, dependency):
        if dependency:
            target = (ROOT / dependency).relative_to(self.repo, walk_up=True)
            (self.repo / dependency).symlink_to(target, target_is_directory=True)
        (self.repo / config).parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(ROOT / config, self.repo / config)
        self.write(path, source)
        self.git("add", "--", config, path)
        self.commit("测试: 提交诊断基线")

    def lint(self, *mode):
        entry = (ROOT / "tools/code_quality.py").relative_to(self.repo, walk_up=True)
        result = subprocess.run(
            [sys.executable, str(entry), "--json", *mode],
            cwd=self.repo, capture_output=True, text=True, check=False,
        )
        self.assertIn(result.returncode, (0, 1), result.stdout + result.stderr)
        findings = json.loads(result.stdout)
        self.assertEqual(result.returncode, int(bool(findings)), result.stdout + result.stderr)
        return findings

    def compare(self, path, source):
        self.write(path, source)
        self.git("add", "--", path)
        staged = self.lint("--staged")
        self.commit("测试: 提交候选源码")
        ci = self.lint("--base", "HEAD^")
        self.assertEqual(staged, ci)
        return ci

    def java_baseline(self, source):
        self.baseline("Counter.java", source, "tools/quality/checkstyle.xml", ".toolchains")

    def test_identical_catch_in_new_function_cannot_inherit_baseline(self):
        self.baseline("read.mjs", READ, "eslint.config.mjs", "node_modules")
        fixed = READ.replace("return 0;", "throw error;")
        source = fixed + "\n" + READ.replace("readOld", "readNew")
        self.assertEqual(
            [(row["path"], row["line"], row["rule"]) for row in self.compare("read.mjs", source)],
            [("read.mjs", 17, "no-restricted-syntax")],
        )

    def test_catch_on_arrow_body_line_cannot_inherit_from_another_assignment(self):
        arrow = "export const readOld =\n  load => { try { return load(); } catch (error) { return 0; } };\n"
        self.baseline("read.mjs", arrow, "eslint.config.mjs", "node_modules")
        fixed = arrow.replace("return 0;", "throw error;")
        source = fixed + "\n" + arrow.replace("readOld", "readNew")
        self.assertEqual(
            [(row["line"], row["rule"]) for row in self.compare("read.mjs", source)],
            [(5, "no-restricted-syntax")],
        )

    def test_promise_catch_uses_its_multiline_assignment(self):
        arrow = "export const readOld =\n  load => load().catch(() => 0);\n"
        self.baseline("read.mjs", arrow, "eslint.config.mjs", "node_modules")
        fixed = arrow.replace("() => 0", "error => { throw error; }")
        source = fixed + "\n" + arrow.replace("readOld", "readNew")
        self.assertEqual(
            [(row["line"], row["rule"]) for row in self.compare("read.mjs", source)],
            [(5, "no-restricted-syntax")],
        )

    def test_python_diagnostic_range_uses_multiline_def_owner(self):
        old = """\
def read_old(
    load,
):
    try:
        return load()
    except ValueError:
        return 0
"""
        self.baseline("read.py", old, "pyproject.toml", None)
        fixed = old.replace("except ValueError:", "except KeyError:").replace("return 0", "raise")
        source = fixed + "\n" + old.replace("read_old", "read_new")
        self.assertEqual(
            [(row["line"], row["end"], row["rule"]) for row in self.compare("read.py", source)],
            [(14, 15, "silent-except")],
        )

    def test_python_silent_except_survives_signature_reflow(self):
        old = """\
def read(load):
    try:
        return load()
    except ValueError:
        return 0
"""
        self.baseline("read.py", old, "pyproject.toml", None)
        source = old.replace("def read(load):", "def read(\n    load,  # 读取函数。\n):")
        self.assertEqual(self.compare("read.py", source), [])

    def test_python_changed_multiline_signature_cannot_inherit_baseline(self):
        old = """\
def read(
    load,
    default=1,
):
    try:
        return load(default)
    except ValueError:
        return 0
"""
        self.baseline("read.py", old, "pyproject.toml", None)
        source = old.replace("default=1", "default=2")
        self.assertEqual(
            [(row["line"], row["end"], row["rule"]) for row in self.compare("read.py", source)],
            [(7, 8, "silent-except")],
        )

    def test_long_python_function_can_shrink_after_signature_reflow(self):
        body = "    return [\n" + "        value,\n" * 52 + "    ]\n"
        self.baseline("read.py", "def read(\n    value,\n):\n" + body, "pyproject.toml", None)
        self.assertEqual(self.compare("read.py", "def read(value):\n" + body), [])

    def test_catch_in_same_function_survives_a_line_shift(self):
        self.baseline("read.mjs", READ, "eslint.config.mjs", "node_modules")
        shifted = "// 文件头说明。\n\n" + READ.replace("  try {", "\n  try {")
        self.assertEqual(self.compare("read.mjs", shifted), [])

    def test_existing_long_java_overload_can_shrink(self):
        short = java_method("String first", 1)
        self.java_baseline(java_class(java_method("int first", 56), short))
        self.assertEqual(self.compare("Counter.java", java_class(java_method("int first", 55), short)), [])

    def test_java_overload_matches_after_reflowing_the_header(self):
        short = java_method("String first", 1)
        self.java_baseline(java_class(java_method("int first", 56), short))
        long = java_method("int first", 55).replace("int count(\n        int first\n    )", "int count(int first)")
        self.assertEqual(self.compare("Counter.java", java_class(short, long)), [])

    def test_new_long_java_overload_cannot_borrow_from_shortened_overload(self):
        self.java_baseline(java_class(java_method("int first", 56), java_method("String first", 1)))
        source = java_class(java_method("String first", 54), java_method("int first", 55))
        self.assertEqual(
            [(row["line"], row["rule"]) for row in self.compare("Counter.java", source)],
            [(2, "MethodLengthCheck")],
        )

    def test_existing_long_java_overload_cannot_grow(self):
        short = java_method("String first", 1)
        self.java_baseline(java_class(java_method("int first", 56), short))
        self.assertEqual(
            [(row["line"], row["rule"]) for row in self.compare("Counter.java", java_class(java_method("int first", 57), short))],
            [(2, "MethodLengthCheck")],
        )

    def test_java_method_cannot_inherit_from_same_named_class_in_another_scope(self):
        short = java_method("int first", 1)
        old = java_nested_class("First", java_method("int first", 56))
        self.java_baseline(old + java_nested_class("Second", short))
        first = java_nested_class("First", short)
        source = first + java_nested_class("Second", java_method("int first", 55))
        self.assertEqual(
            [(row["line"], row["rule"]) for row in self.compare("Counter.java", source)],
            [(first.count("\n") + 4, "MethodLengthCheck")],
        )


if __name__ == "__main__":
    unittest.main()
