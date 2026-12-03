import json
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ENTRY = ROOT / "tools/code_quality.py"

JAVA_CATCH = """\
class Example {
    void check(Runnable action) {
        try {
            action.run();
        } catch (IllegalStateException ignored) {
            %s
        }
    }
}
"""


def kotlin_function(body_lines):
    return "fun emit(action: () -> Unit) {\n" + "    action()\n" * body_lines + "}\n"


class ParserDiagnosticsTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory(prefix="oai-parser-diagnostics-")
        self.addCleanup(directory.cleanup)
        self.repo = Path(directory.name)
        (self.repo / ".toolchains").symlink_to(ROOT / ".toolchains", target_is_directory=True)
        config = Path("tools/quality")
        (self.repo / config).mkdir(parents=True)
        for name in ("detekt.yml", "checkstyle.xml"):
            shutil.copyfile(ROOT / config / name, self.repo / config / name)
        self.git("init", "-q")
        self.commit(str(config))

    def git(self, *args):
        subprocess.run(["git", *args], cwd=self.repo, capture_output=True, check=True)

    def commit(self, *paths):
        self.git("add", "--", *paths)
        self.git(
            "-c", "user.name=Quality Test", "-c", "user.email=quality@example.invalid",
            "-c", "core.hooksPath=.githooks", "commit", "-qm", "测试: 建立解析诊断基线",
        )

    def write(self, path, source):
        (self.repo / path).write_text(source, encoding="utf-8")

    def lint(self, *args, expected):
        result = subprocess.run(
            [sys.executable, str(ENTRY), "--json", *args], cwd=self.repo, capture_output=True, text=True, check=False,
        )
        self.assertEqual(result.returncode, expected, result.stdout + result.stderr)
        return json.loads(result.stdout)

    def test_kotlin_suppression_cannot_hide_a_55_line_function(self):
        self.write("Example.kt", '@Suppress("LongMethod")\n' + kotlin_function(53))
        self.write("build.gradle.kts", '@file:Suppress("detekt:LongMethod")\n\n' + kotlin_function(53))
        self.write("Plain.kt", kotlin_function(53))
        findings = self.lint(expected=1)
        self.assertEqual(
            [(row["path"], row["line"], row["rule"]) for row in findings],
            [("Example.kt", 2, "LongMethod"), ("Plain.kt", 1, "LongMethod"), ("build.gradle.kts", 3, "LongMethod")],
        )
        for row in findings:
            self.assertIn("(55)", row["message"])

    def test_kotlin_50_lines_and_unrelated_suppressions_are_allowed(self):
        source = kotlin_function(48).replace("fun emit", "fun Emit")
        self.write("Example.kt", '@Suppress("FunctionNaming", "UNCHECKED_CAST")\n' + source)
        self.assertEqual(self.lint(expected=0), [])

    def test_kotlin_existing_suppressed_length_can_shrink_but_cannot_grow(self):
        annotation = '@Suppress("LongMethod")\n'
        self.write("Example.kt", annotation + kotlin_function(53))
        self.commit("Example.kt")

        self.write("Example.kt", "// 保留历史函数。\n\n" + annotation + kotlin_function(53))
        self.assertEqual(self.lint(expected=0), [])
        self.write("Example.kt", annotation + kotlin_function(52))
        self.assertEqual(self.lint(expected=0), [])

        self.write("Example.kt", annotation + kotlin_function(54))
        self.git("add", "--", "Example.kt")
        self.write("Example.kt", annotation + kotlin_function(53))
        findings = self.lint("--staged", expected=1)
        self.assertEqual([(row["path"], row["line"], row["rule"]) for row in findings], [("Example.kt", 2, "LongMethod")])
        self.assertIn("(56)", findings[0]["message"])

    def test_kotlin_missing_delimiters_report_structured_syntax_errors(self):
        self.write("Parenthesis.kt", "fun broken(value: Int {\n    println(value)\n}\n")
        self.write("Brace.kt", "fun broken() {\n    println(1)\n")
        self.write(
            "Valid.kt",
            "fun Parse(text: String): Int = runCatching { text.toInt() }.getOrDefault(0)\n",
        )
        findings = self.lint(expected=1)
        actual = {(row["path"], row["line"], row["rule"]) for row in findings}
        self.assertIn(("Parenthesis.kt", 1, "syntax"), actual)
        self.assertIn(("Brace.kt", 2, "syntax"), actual)
        self.assertIn(("Valid.kt", 1, "silent-except"), actual)
        self.assertIn(("Valid.kt", 1, "FunctionNaming"), actual)
        messages = {row["path"]: row["message"] for row in findings if row["rule"] == "syntax"}
        self.assertIn("')'", messages["Parenthesis.kt"])
        self.assertIn("'}'", messages["Brace.kt"])

    def test_java_comments_do_not_count_as_exception_handling(self):
        for comment in ("// 记录说明不会处理异常。", "/* 记录说明不会处理异常。 */"):
            with self.subTest(comment=comment):
                self.write("Example.java", JAVA_CATCH % comment)
                findings = self.lint(expected=1)
                self.assertEqual(
                    [(row["path"], row["line"], row["rule"]) for row in findings],
                    [("Example.java", 5, "EmptyCatchBlockCheck")],
                )

    def test_java_throw_with_comment_handles_the_exception(self):
        self.write("Example.java", JAVA_CATCH % "/* 向调用方传播异常。 */ throw ignored;")
        self.assertEqual(self.lint(expected=0), [])
