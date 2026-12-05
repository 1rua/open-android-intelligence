import json
import shutil
import subprocess
import sys
import tempfile
import unittest
from hashlib import sha256
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ENTRY = ROOT / "tools/code_quality.py"


def git(repo, *args):
    subprocess.run(["git", *args], cwd=repo, check=True, capture_output=True)


def write(repo, path, text):
    file = repo / path
    file.parent.mkdir(parents=True, exist_ok=True)
    file.write_text(text, encoding="utf-8")


class CodeQualityTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory(prefix="oai-quality-test-")
        self.addCleanup(directory.cleanup)
        self.repo = Path(directory.name)
        shutil.copyfile(ROOT / "pyproject.toml", self.repo / "pyproject.toml")
        git(self.repo, "init", "-q")
        git(self.repo, "config", "user.email", "quality@example.invalid")
        git(self.repo, "config", "user.name", "Quality Test")
        git(self.repo, "config", "core.hooksPath", ".githooks")

    def enable_hook(self):
        hooks = self.repo / ".githooks"
        hooks.mkdir()
        shutil.copy2(ROOT / ".githooks/pre-commit", hooks / "pre-commit")
        shutil.copytree(ROOT / "tools/quality", self.repo / "tools/quality", ignore=shutil.ignore_patterns("__pycache__"))
        shutil.copy2(ENTRY, self.repo / "tools/code_quality.py")
        tools_path = self.repo / ".toolchains/code-quality"
        tools_path.mkdir(parents=True)
        (tools_path / "venv").symlink_to(Path(sys.executable).parent.parent, target_is_directory=True)

    def commit(self, *paths):
        git(self.repo, "add", "pyproject.toml", *paths)
        git(self.repo, "commit", "-m", "测试: 提交基线")

    def run_lint(self, *args, expected):
        result = subprocess.run(
            [sys.executable, str(ENTRY), "--json", *args], cwd=self.repo, capture_output=True, text=True,
        )
        self.assertEqual(result.returncode, expected, result.stdout + result.stderr)
        return json.loads(result.stdout)

    def test_staged_content_cannot_be_hidden_by_worktree(self):
        write(self.repo, "example.py", "def value():\n    return 1\n")
        self.commit("example.py")
        write(self.repo, "example.py", "import os\n\ndef value():\n    return 2\n")
        git(self.repo, "add", "example.py")
        write(self.repo, "example.py", "def value():\n    return 3\n")

        self.assertEqual(self.run_lint(expected=0), [])
        diagnostics = self.run_lint("--staged", expected=1)
        self.assertIn(("example.py", "F401"), {(item["path"], item["rule"]) for item in diagnostics})

    def test_python_cycle_can_include_an_unchanged_module(self):
        write(self.repo, "first.py", "from second import read_value\n\nVALUE = read_value()\n")
        write(self.repo, "second.py", "def read_value():\n    return 2\n")
        self.commit("first.py", "second.py")
        write(self.repo, "second.py", "from first import VALUE\n\n\ndef read_value():\n    return VALUE\n")
        git(self.repo, "add", "second.py")

        diagnostics = self.run_lint("--staged", expected=1)
        self.assertTrue(any(row["rule"] == "cyclic-import" and "first" in row["message"] for row in diagnostics))

    def test_python_script_sibling_cycle_blocks_incremental_and_full_checks(self):
        first = "tools/example-cli/first.py"
        second = "tools/example-cli/second.py"
        write(self.repo, first, "from second import read_value\n\nVALUE = read_value()\n")
        write(self.repo, second, "def read_value():\n    return 2\n")
        write(self.repo, "first.py", "VALUE = 3\n")
        self.commit(first, second, "first.py")
        write(self.repo, second, "from first import VALUE\n\n\ndef read_value():\n    return VALUE\n")
        git(self.repo, "add", second)

        for mode in ("--staged", "--all"):
            with self.subTest(mode=mode):
                rows = self.run_lint(mode, expected=1)
                cycles = [row for row in rows if row["rule"] == "cyclic-import"]
                self.assertEqual(len(cycles), 1, rows)
                self.assertIn(cycles[0]["path"], (first, second))
                self.assertIn("first", cycles[0]["message"])
                self.assertIn("second", cycles[0]["message"])

    def test_git_commit_hook_blocks_the_staged_violation(self):
        write(self.repo, "example.py", "VALUE = 1\n")
        self.commit("example.py")
        self.enable_hook()
        write(self.repo, "example.py", "import os\n\nVALUE = 2\n")
        git(self.repo, "add", "example.py")
        write(self.repo, "example.py", "VALUE = 3\n")

        result = subprocess.run(
            ["git", "commit", "-m", "测试: 验证钩子拦截"],
            cwd=self.repo, capture_output=True, text=True,
        )
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("example.py:1: F401:", result.stdout + result.stderr)

    def test_staged_rules_are_used_for_staged_source(self):
        write(self.repo, "example.py", "VALUE = 1\n")
        self.commit("example.py")
        config = self.repo / "pyproject.toml"
        original = config.read_text(encoding="utf-8")
        config.write_text(original.replace('"E722",', '"E722", "E741",'), encoding="utf-8")
        write(self.repo, "example.py", "def value():\n    l = 2\n    return l\n")
        git(self.repo, "add", "example.py", "pyproject.toml")
        config.write_text(original, encoding="utf-8")

        self.run_lint(expected=0)
        diagnostics = self.run_lint("--staged", expected=1)
        self.assertIn("E741", {item["rule"] for item in diagnostics})

    def test_staged_rule_changes_cannot_hide_an_unused_import(self):
        write(self.repo, "example.py", "VALUE = 1\n")
        self.commit("example.py")
        write(self.repo, "example.py", "import os\n\nVALUE = 2\n")
        write(self.repo, "pyproject.toml", "[tool.ruff.lint]\nselect = []\n")
        git(self.repo, "add", "example.py", "pyproject.toml")
        diagnostics = self.run_lint("--staged", expected=1)
        self.assertIn("F401", {item["rule"] for item in diagnostics})

    def test_staged_symlink_cannot_replace_a_source_file(self):
        write(self.repo, "example.py", "VALUE = 1\n")
        self.commit("example.py")
        (self.repo / "example.py").rename(self.repo / "original")
        (self.repo / "example.py").symlink_to("original")
        git(self.repo, "add", "example.py")

        result = subprocess.run(
            [sys.executable, str(ENTRY), "--staged"], cwd=self.repo, capture_output=True, text=True,
        )
        self.assertEqual(result.returncode, 2, result.stdout + result.stderr)
        self.assertIn("example.py", result.stderr)

    def test_typescript_cycle_is_checked_through_an_unchanged_import(self):
        shutil.copyfile(ROOT / "eslint.config.mjs", self.repo / "eslint.config.mjs")
        (self.repo / "node_modules").symlink_to(ROOT / "node_modules", target_is_directory=True)
        write(self.repo, "first.ts", "import { second } from './second.js';\nexport const first = second;\n")
        write(self.repo, "second.ts", "export const second = 2;\n")
        self.commit("first.ts", "second.ts", "eslint.config.mjs")
        write(self.repo, "second.ts", "import { first } from './first.js';\nexport const second = first;\n")
        git(self.repo, "add", "second.ts")
        write(self.repo, "second.ts", "export const second = 2;\n")

        diagnostics = self.run_lint("--staged", expected=1)
        self.assertIn(("second.ts", "import-x/no-cycle"), {(row["path"], row["rule"]) for row in diagnostics})

    def test_deleting_javascript_target_can_introduce_typescript_cycle(self):
        shutil.copyfile(ROOT / "eslint.config.mjs", self.repo / "eslint.config.mjs")
        (self.repo / "node_modules").symlink_to(ROOT / "node_modules", target_is_directory=True)
        write(self.repo, "first.ts", "import { second } from './second.js';\nexport const first = second;\n")
        write(self.repo, "second.js", "export const second = 2;\n")
        write(self.repo, "second.ts", "import { first } from './first.js';\nexport const second = first;\n")
        self.commit("first.ts", "second.js", "second.ts", "eslint.config.mjs")
        (self.repo / "second.js").rename(self.repo / "previous")
        git(self.repo, "add", "--update", "second.js")

        diagnostics = self.run_lint("--staged", expected=1)
        self.assertIn(("first.ts", "import-x/no-cycle"), {(row["path"], row["rule"]) for row in diagnostics})

    def test_javascript_catch_cannot_hide_a_failure_with_a_zero_count(self):
        shutil.copyfile(ROOT / "eslint.config.mjs", self.repo / "eslint.config.mjs")
        (self.repo / "node_modules").symlink_to(ROOT / "node_modules", target_is_directory=True)
        self.commit("eslint.config.mjs")
        write(self.repo, "count.mjs", "export function count(load) { try { return load(); } catch { return 0; } }\n")
        diagnostics = self.run_lint(expected=1)
        self.assertIn("no-restricted-syntax", {item["rule"] for item in diagnostics})

    def test_existing_diagnostic_survives_a_line_shift_but_cannot_be_duplicated(self):
        original = "import os\n\ndef value():\n    return 1\n"
        write(self.repo, "example.py", original)
        self.commit("example.py")
        write(self.repo, "example.py", '"""模块说明。"""\n\n' + original)
        self.run_lint(expected=0)

        write(self.repo, "example.py", "import os\nimport sys\n\ndef value():\n    return 1\n")
        diagnostics = self.run_lint(expected=1)
        unused = [item["line"] for item in diagnostics if item["rule"] == "F401"]
        self.assertEqual(unused, [2])

    def test_full_audit_counts_unchanged_debt_and_blocks_growth(self):
        original = "VALUE = 1\n" + "\n" * 500
        write(self.repo, "example.py", original)
        self.commit("example.py")
        self.run_lint(expected=0)
        self.assertEqual([item["rule"] for item in self.run_lint("--all", expected=1)], ["file-length"])

        write(self.repo, "example.py", original + "\n")
        self.assertEqual([item["rule"] for item in self.run_lint(expected=1)], ["file-length"])

    def test_staged_historical_function_can_shrink_but_cannot_grow(self):
        prefix = "def values():\n    return [\n"
        original = prefix + "        1,\n" * 57 + "    ]\n"
        write(self.repo, "example.py", original)
        self.commit("example.py")
        shrunk = original.replace("        1,\n", "", 1)
        # 修改声明行的说明不改变函数的身份。
        write(self.repo, "example.py", shrunk.replace("def values():", "def values():  # 返回所有值。"))
        git(self.repo, "add", "example.py")
        self.assertEqual(self.run_lint("--staged", expected=0), [])
        self.assertEqual([row["rule"] for row in self.run_lint("--all", expected=1)], ["function-length"])

        grown = original.replace("    ]\n", "        2,\n    ]\n")
        write(self.repo, "example.py", grown)
        git(self.repo, "add", "example.py")
        self.assertEqual([row["rule"] for row in self.run_lint("--staged", expected=1)], ["function-length"])

    def test_new_long_function_cannot_use_removed_functions_baseline(self):
        body = "    return [\n" + "        1,\n" * 57 + "    ]\n"
        write(self.repo, "example.py", "def previous_values():\n" + body)
        self.commit("example.py")
        write(self.repo, "example.py", "def new_values():\n" + body)

        self.assertEqual([row["rule"] for row in self.run_lint(expected=1)], ["function-length"])

    def test_same_method_name_in_another_class_cannot_use_history(self):
        (self.repo / ".toolchains").symlink_to(ROOT / ".toolchains", target_is_directory=True)
        config = "tools/quality/checkstyle.xml"
        write(self.repo, config, (ROOT / config).read_text(encoding="utf-8"))
        # Java 的类作用域由花括号决定，源码没有缩进也要区分同名方法。
        prefix = "int values() {\nint count = 0;\n"
        repeated = "count++;\n"
        suffix = "return count;\n}\n"
        short = "int values() { return 0; }\n"
        long = prefix + repeated * 57 + suffix
        original = f"class First {{\n{long}}}\nclass Second {{\n{short}}}\n"
        write(self.repo, "Example.java", original)
        self.commit(config, "Example.java")

        shrunk = prefix + repeated * 52 + suffix
        write(self.repo, "Example.java", f"class First {{\n{shrunk}}}\nclass Second {{\n{short}}}\n")
        self.assertEqual(self.run_lint(expected=0), [])

        write(self.repo, "Example.java", f"class First {{\n{short}}}\nclass Second {{\n{shrunk}}}\n")
        git(self.repo, "add", "Example.java")
        rows = self.run_lint("--staged", expected=1)
        self.assertEqual([(row["rule"], row["line"]) for row in rows], [("MethodLengthCheck", 5)])

    def test_shrinking_reported_methods_is_allowed_in_java_kotlin_and_javascript(self):
        (self.repo / ".toolchains").symlink_to(ROOT / ".toolchains", target_is_directory=True)
        (self.repo / "node_modules").symlink_to(ROOT / "node_modules", target_is_directory=True)
        configs = ("eslint.config.mjs", "tools/quality/detekt.yml", "tools/quality/checkstyle.xml")
        for path in configs:
            write(self.repo, path, (ROOT / path).read_text(encoding="utf-8"))
        java = "class Example {\n    int count() {\n        int count = 0;\n" + "        count++;\n" * 57 + "        return count;\n    }\n}\n"
        kotlin = "fun count(): Int {\n    var count = 0\n" + "    count++\n" * 57 + "    return count\n}\n"
        javascript = "export function count() {\n  let count = 0;\n" + "  count++;\n" * 57 + "  return count;\n}\n"
        sources = {"Example.java": java, "Example.kt": kotlin, "example.mjs": javascript}
        for path, source in sources.items():
            write(self.repo, path, source)
        self.commit(*configs, *sources)

        for path, source in sources.items():
            repeated_line = next(line for line in source.splitlines(keepends=True) if "count++" in line)
            write(self.repo, path, source.replace(repeated_line, "", 1))
        self.assertEqual(self.run_lint(expected=0), [])
        diagnostics = self.run_lint("--all", expected=1)
        self.assertEqual({(row["path"], row["rule"]) for row in diagnostics}, {
            ("Example.java", "MethodLengthCheck"), ("Example.kt", "LongMethod"),
            ("example.mjs", "max-lines-per-function"),
        })

    def test_only_digest_matched_fixture_is_exempt_from_lint(self):
        directory = "tools/remote-server/fixtures"
        manifest = f"{directory}/source.json"
        locked, unregistered = (f"{directory}/{name}.mjs" for name in ("upstream", "local"))
        config = "eslint.config.mjs"
        shutil.copyfile(ROOT / config, self.repo / config)
        (self.repo / "node_modules").symlink_to(ROOT / "node_modules", target_is_directory=True)
        source = "const unused = 1;\n" + "\n" * 500
        digest = sha256(source.encode()).hexdigest()
        entries = [{"path": "upstream.mjs", "sha256": digest}]
        write(self.repo, locked, source)
        write(self.repo, manifest, json.dumps({"files": entries}))
        self.commit(config, locked, manifest)
        write(self.repo, unregistered, source)
        git(self.repo, "add", unregistered)
        # 工作区的清单变动不能豁免已暂存且尚未登记的源码。
        write(self.repo, manifest, json.dumps({"files": [*entries, {"path": "local.mjs", "sha256": digest}]}))
        rows = self.run_lint("--staged", expected=1)
        self.assertEqual({(row["path"], row["rule"]) for row in rows}, {
            (unregistered, "file-length"), (unregistered, "no-unused-vars"),
        })
        self.assertEqual(self.run_lint("--all", expected=0), [])

        write(self.repo, locked, source.replace("unused = 1", "unused = 2"))
        rows = self.run_lint("--all", expected=1)
        self.assertEqual({(row["path"], row["rule"]) for row in rows}, {
            (locked, "file-length"), (locked, "no-unused-vars"),
        })

    def test_committed_range_uses_head_instead_of_working_copy(self):
        write(self.repo, "example.py", "VALUE = 1\n")
        self.commit("example.py")
        write(self.repo, "example.py", "import os\n\nVALUE = 2\n")
        self.commit("example.py")
        write(self.repo, "example.py", "VALUE = 3\n")

        diagnostics = self.run_lint("--base", "HEAD^", expected=1)
        self.assertIn("F401", {item["rule"] for item in diagnostics})

    def test_empty_catches_report_in_kotlin_and_java(self):
        cache = self.repo / ".toolchains"
        cache.mkdir()
        (cache / "code-quality").symlink_to(ROOT / ".toolchains/code-quality", target_is_directory=True)
        quality = self.repo / "tools/quality"
        quality.mkdir(parents=True)
        for name in ("detekt.yml", "checkstyle.xml"):
            shutil.copyfile(ROOT / "tools/quality" / name, quality / name)
        write(self.repo, "example.py", "VALUE = 1\n")
        self.commit("example.py")
        write(self.repo, "Example.kt", "fun example(action: () -> Unit) { try { action() } catch (ignored: Exception) {} }\n")
        write(self.repo, "Example.java", "class Example { void check(Runnable action) { try { action.run(); } catch (Exception bad) {} } }\n")
        diagnostics = self.run_lint(expected=1)
        rules = {(item["path"], item["rule"]) for item in diagnostics}
        self.assertTrue({("Example.kt", "EmptyCatchBlock"), ("Example.java", "EmptyCatchBlockCheck")} <= rules, rules)

    def test_function_span_and_exception_rules_are_active_in_python(self):
        write(self.repo, "example.py", "VALUE = 1\n")
        self.commit("example.py")
        function = "def values():\n    return [\n" + "        1,\n" * 50 + "    ]\n"
        swallowed = "\ndef cleanup():\n    try:\n        values()\n    except Exception:\n        pass\n"
        write(self.repo, "example.py", function + swallowed)
        rules = {item["rule"] for item in self.run_lint(expected=1)}
        self.assertTrue({"function-length", "BLE001", "S110"} <= rules, rules)


if __name__ == "__main__":
    unittest.main()
