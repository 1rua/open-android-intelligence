import json
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


class PythonCycleTest(unittest.TestCase):
    def setUp(self):
        self.repo = Path(self.enterContext(tempfile.TemporaryDirectory(prefix="oai-python-cycles-")))
        shutil.copyfile(ROOT / "pyproject.toml", self.repo / "pyproject.toml")
        self.git("init", "-q")

    def git(self, *args):
        subprocess.run(["git", *args], cwd=self.repo, check=True, capture_output=True)

    def commit_baseline(self):
        self.git("add", ".")
        # 在独立测试仓库中提交门禁所需的基线。
        self.git("-c", "user.name=Quality Test", "-c", "user.email=quality@example.invalid", "commit", "-m", "测试: 提交基线")

    def write(self, path, source):
        file = self.repo / path
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text(source, encoding="utf-8")

    def lint(self, *args, expected):
        result = subprocess.run(
            [sys.executable, str(ROOT / "tools/code_quality.py"), "--json", *args],
            cwd=self.repo, check=False, capture_output=True, text=True,
        )
        self.assertEqual(result.returncode, expected, result.stdout + result.stderr)
        return json.loads(result.stdout)

    def test_package_absolute_imports_resolve_to_root_modules(self):
        self.write("pkg/__init__.py", "")
        self.write("pkg/consumer.py", "from helper import NUMBER\n\nVALUE = NUMBER\n")
        self.write("pkg/helper.py", "NUMBER = 3\n")
        self.write("helper.py", "NUMBER = 1\n")
        self.write("consumer.py", "DEFAULT = 2\n")
        self.commit_baseline()
        self.write("pkg/helper.py", "from consumer import DEFAULT\n\nNUMBER = DEFAULT\n")
        self.git("add", "pkg/helper.py")

        command = "from pkg.consumer import VALUE; from pkg.helper import NUMBER; print(VALUE, NUMBER)"
        result = subprocess.run([sys.executable, "-c", command], cwd=self.repo, check=True, capture_output=True, text=True)
        self.assertEqual(result.stdout, "1 2\n")
        self.assertEqual(self.lint("--staged", expected=0), [])

    def test_package_relative_cycle_is_reported_once(self):
        self.write("pkg/__init__.py", "")
        self.write("pkg/first.py", "from .second import read_value\n\nVALUE = read_value()\n")
        self.write("pkg/second.py", "def read_value():\n    return 2\n")
        self.commit_baseline()
        self.write("pkg/second.py", "from .first import VALUE\n\n\ndef read_value():\n    return VALUE\n")
        self.git("add", "pkg/second.py")

        rows = self.lint("--staged", expected=1)
        self.assertEqual([(row["path"], row["rule"]) for row in rows], [("pkg/first.py", "cyclic-import")])

    def test_script_context_only_reports_cycles_reachable_from_entries(self):
        self.write("pkg/__init__.py", "")
        for name in ("shebang", "guard", "unused"):
            self.write(f"{name}_first.py", "VALUE = 1\n")
            self.write(f"{name}_second.py", "VALUE = 2\n")
            self.write(f"pkg/{name}_first.py", f"from {name}_second import VALUE\n\nRESULT = VALUE\n")
            self.write(f"pkg/{name}_second.py", f"from {name}_first import RESULT\n\nVALUE = RESULT\n")
        self.write("pkg/shebang_cli.py", "#!/usr/bin/env -S python3 -u\nfrom shebang_first import RESULT\n\nprint(RESULT)\n")
        self.write("pkg/guard_cli.py", 'if __name__ == "__main__":\n    from guard_first import RESULT\n\n    print(RESULT)\n')
        self.commit_baseline()

        for name in ("shebang", "guard"):
            script = f"pkg/{name}_cli.py"
            with self.subTest(name=name):
                result = subprocess.run([sys.executable, script], cwd=self.repo, check=False, capture_output=True, text=True)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("ImportError: cannot import name 'RESULT'", result.stderr)
                self.assertIn(f"{name}_first.py", result.stderr)
                self.assertIn(f"{name}_second.py", result.stderr)

        rows = self.lint("--all", expected=1)
        self.assertEqual([(row["path"], row["rule"]) for row in rows], [
            ("pkg/guard_first.py", "cyclic-import"), ("pkg/shebang_first.py", "cyclic-import"),
        ])

    def test_existing_cycle_keeps_identity_after_docstring_and_import_scope_change(self):
        self.write("pkg/__init__.py", "")
        self.write("pkg/run.py", "#!/usr/bin/env python3\nfrom third import VALUE\n\nprint(VALUE)\n")
        edges = {"first": "third", "third": "second", "second": "first"}
        for module, dependency in edges.items():
            self.write(f"pkg/{module}.py", f"from {dependency} import VALUE as IMPORTED\n\nVALUE = IMPORTED\n")
        self.commit_baseline()
        script_report = self.lint("--all", expected=1)

        first = self.repo / "pkg/first.py"
        first.write_text('"""导入环成员。"""\n\n' + first.read_text(encoding="utf-8"), encoding="utf-8")
        self.git("add", "pkg/first.py")
        self.assertEqual(self.lint("--staged", expected=0), [])

        for module, dependency in edges.items():
            self.write(f"pkg/{module}.py", f"from .{dependency} import VALUE as IMPORTED\n\nVALUE = IMPORTED\n")
        self.git("add", "pkg")
        self.assertEqual(self.lint("--staged", expected=0), [])
        self.assertEqual(self.lint("--all", expected=1), script_report)
        (cycle,) = script_report
        self.assertEqual(cycle["message"], "Cyclic import (pkg/first.py -> pkg/third.py -> pkg/second.py)")

    def test_invalid_script_entry_preserves_structured_syntax_error(self):
        self.commit_baseline()
        self.write("pkg/__init__.py", "")
        self.write("pkg/consumer.py", "from .invalid import VALUE\n\nRESULT = VALUE\n")
        self.write("pkg/invalid.py", 'if __name__ == "__main__"\n    print("broken")\n')
        self.write("pkg/first.py", "from .second import VALUE\n\nRESULT = VALUE\n")
        self.write("pkg/second.py", "from .first import RESULT\n\nVALUE = RESULT\n")
        self.git("add", "pkg")

        cycle, syntax = self.lint("--staged", expected=1)
        self.assertEqual((cycle["path"], cycle["rule"]), ("pkg/first.py", "cyclic-import"))
        self.assertEqual((syntax["path"], syntax["line"], syntax["rule"]), ("pkg/invalid.py", 1, "invalid-syntax"))
        self.assertIn("Expected ':'", syntax["message"])
