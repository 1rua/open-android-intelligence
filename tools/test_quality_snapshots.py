import json
import shutil
import subprocess
import sys
import unittest
from pathlib import Path
from tempfile import mkdtemp

ROOT = Path(__file__).resolve().parents[1]
ENTRY = ROOT / "tools/code_quality.py"


class QualitySnapshotTest(unittest.TestCase):
    def setUp(self):
        trash = ROOT / ".worktrees/trash"
        trash.mkdir(parents=True, exist_ok=True)
        self.scratch = Path(mkdtemp(prefix="quality-snapshots-", dir=trash))
        self.repo = self.scratch / "repo"
        self.repo.mkdir()
        shutil.copyfile(ROOT / "pyproject.toml", self.repo / "pyproject.toml")
        self.git("init", "-q", "--template=")
        self.git("config", "user.name", "Quality Test")
        self.git("config", "user.email", "quality@example.invalid")
        self.git("config", "core.hooksPath", ".git/hooks")

    def run_command(self, *args, check=False):
        return subprocess.run(args, cwd=self.repo, check=check, capture_output=True, text=True)

    def git(self, *args):
        return self.run_command("git", *args, check=True).stdout.strip()

    def commit(self, message):
        self.git("commit", "-qm", message)
        return self.git("rev-parse", "HEAD")

    def write(self, path, text):
        source = self.repo / path
        source.parent.mkdir(parents=True, exist_ok=True)
        source.write_text(text, encoding="utf-8")

    def lint(self, *args, expected):
        result = self.run_command(sys.executable, str(ENTRY), "--json", *args)
        self.assertEqual(result.returncode, expected, result.stdout + result.stderr)
        return json.loads(result.stdout)

    def test_entrypoint_must_remain_executable_in_git_even_when_disk_mode_is_ignored(self):
        entry = "apps/android/gradlew"
        self.write(entry, "#!/bin/sh\nexit 0\n")
        self.git("config", "core.filemode", "false")
        self.git("add", "pyproject.toml")
        self.git("add", "--chmod=+x", entry)
        base = self.commit("测试: 提交可执行的构建入口")
        self.git("update-index", "--chmod=-x", entry)
        (self.repo / entry).chmod(0o755)
        (row,) = self.lint("--staged", expected=1)
        self.assertEqual((row["path"], row["rule"]), (entry, "executable-mode"))
        self.assertIn("git add --chmod=+x", row["message"])
        self.commit("测试: 模拟提交后丢失执行权限")
        self.git("add", "--chmod=+x", entry)
        self.assertEqual(self.lint("--staged", expected=0), [])
        self.assertEqual(self.lint("--base", base, expected=1), [row])

    def test_ignore_policy_checks_staged_secrets_and_nested_source_visibility(self):
        rules = (ROOT / ".gitignore").read_text(encoding="utf-8")
        self.write(".gitignore", rules)
        self.git("add", "pyproject.toml", ".gitignore")
        base = self.commit("测试: 提交工程忽略规则")
        self.assertEqual(self.lint("--all", expected=0), [])
        self.write(".gitignore", rules + "\n!.env.local\ntests/\n")
        self.git("add", ".gitignore")
        self.write(".gitignore", rules)
        self.assertEqual(self.lint(expected=0), [])
        rows = self.lint("--staged", expected=1)
        self.assertEqual({row["rule"] for row in rows}, {"ignore-private", "ignore-source"})
        self.commit("测试: 误放行本机环境并屏蔽子模块测试")
        self.assertEqual(self.lint("--base", base, expected=1), rows)

    def test_moving_a_required_hook_out_of_the_index_cannot_disable_its_check(self):
        entry = ".githooks/pre-commit"
        self.write(entry, "#!/bin/sh\nexit 0\n")
        self.git("add", "pyproject.toml")
        self.git("add", "--chmod=+x", entry)
        base = self.commit("测试: 登记提交钩子")
        (self.repo / entry).rename(self.scratch / "saved-hook")
        self.git("add", "-u", entry)
        (self.scratch / "saved-hook").rename(self.repo / entry)
        (row,) = self.lint("--staged", expected=1)
        self.assertEqual((row["path"], row["rule"]), (entry, "missing-entrypoint"))
        self.commit("测试: 仅在工作区保留钩子")
        self.assertEqual(self.lint("--base", base, expected=1), [row])

    def test_review_notes_stay_local_and_only_staged_paths_block_submission(self):
        self.git("add", "pyproject.toml")
        base = self.commit("测试: 初始化文档目录")
        self.write("docs/README.md", "# 入口\n")
        self.write("docs/reviews/notes.md", "# 审查记录\n")
        self.write("2026-12-20-steps.md", "# 过程\n")
        self.write("docs/contracts/feature-v1.md", "# 协议\n")
        self.git("add", "docs")
        (review,) = self.lint("--staged", expected=1)
        self.assertEqual(review["path"], "docs/reviews/notes.md")
        self.git("add", "2026-12-20-steps.md")
        self.commit("测试: 模拟提交临时复盘记录")
        rows = self.lint("--base", base, expected=1)
        self.assertEqual({row["path"] for row in rows}, {"docs/reviews/notes.md", "2026-12-20-steps.md"})

    def test_removing_module_that_shadows_namespace_package_reveals_new_cycle(self):
        shadow = "from types import SimpleNamespace\n\nleaf = SimpleNamespace(VALUE=1)\n"
        self.write("shadowed.py", shadow)
        self.write("shadowed/leaf.py", "from consumer import VALUE as IMPORTED\n\nVALUE = IMPORTED\n")
        self.write("consumer.py", "from shadowed import leaf\n\nVALUE = leaf.VALUE\n")
        self.git("add", ".")
        base = self.commit("测试: 记录无循环的导入关系")
        command = (sys.executable, "-B", "-c", "from consumer import VALUE; print(VALUE)")
        self.assertEqual(self.run_command(*command, check=True).stdout, "1\n")
        self.assertEqual(self.lint("--all", expected=0), [])

        (self.repo / "shadowed.py").rename(self.scratch / "shadowed.py")
        result = self.run_command(*command)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("ImportError: cannot import name 'VALUE'", result.stderr)
        self.assertIn("'consumer'", result.stderr)
        self.assertIn("shadowed/leaf.py", result.stderr)
        with self.subTest(mode="工作区"):
            rows = self.lint(expected=1)
            self.assertEqual([(row["path"], row["rule"]) for row in rows], [("consumer.py", "cyclic-import")])

        self.git("add", "-u", "shadowed.py")
        # 在工作区恢复遮蔽，确保暂存区和提交范围仍以各自的版本解析导入。
        self.write("shadowed.py", shadow)
        self.assertEqual(self.run_command(*command, check=True).stdout, "1\n")
        with self.subTest(mode="暂存区"):
            rows = self.lint("--staged", expected=1)
            self.assertEqual([(row["path"], row["rule"]) for row in rows], [("consumer.py", "cyclic-import")])

        self.commit("测试: 移开遮蔽包的模块")
        with self.subTest(mode="提交范围"):
            rows = self.lint("--base", base, expected=1)
            self.assertEqual([(row["path"], row["rule"]) for row in rows], [("consumer.py", "cyclic-import")])

    def test_replacing_a_script_entry_does_not_report_its_existing_cycle_as_new(self):
        entry = "#!/usr/bin/env python3\nfrom first import VALUE\n\nprint(VALUE)\n"
        self.write("app/__init__.py", "")
        self.write("app/first.py", "from second import RESULT\n\nVALUE = RESULT\n")
        self.write("app/second.py", "from first import VALUE\n\nRESULT = VALUE\n")
        self.write("app/old_entry.py", entry)
        self.git("add", ".")
        self.commit("测试: 记录旧脚本入口可达的循环")
        (history,) = self.lint("--all", expected=1)
        self.assertEqual((history["path"], history["rule"]), ("app/first.py", "cyclic-import"))

        (self.repo / "app/old_entry.py").rename(self.scratch / "old_entry.py")
        self.write("app/new_entry.py", entry)
        self.git("add", "app")
        self.assertEqual(self.lint("--staged", expected=0), [])
        self.assertEqual(self.lint("--all", expected=1), [history])

    def test_config_only_removal_of_required_rule_is_rejected(self):
        config = (self.repo / "pyproject.toml").read_text(encoding="utf-8")
        self.git("add", "pyproject.toml")
        base = self.commit("测试: 记录启用未用导入检查的配置")
        self.write("pyproject.toml", config.replace('"F401", ', ""))
        with self.subTest(mode="工作区"):
            self.assert_missing_unused_import_rule(self.lint(expected=1))

        self.git("add", "pyproject.toml")
        self.write("pyproject.toml", config)
        self.assertEqual(self.lint(expected=0), [])
        with self.subTest(mode="暂存区"):
            self.assert_missing_unused_import_rule(self.lint("--staged", expected=1))

        weakened = self.commit("测试: 仅移除未用导入规则")
        with self.subTest(mode="提交范围"):
            self.assert_missing_unused_import_rule(self.lint("--base", base, expected=1))

        self.write("source.py", "import sys\n\nVALUE = 1\n")
        self.git("add", "source.py")
        self.commit("测试: 在规则缺失的基线上新增未用导入")
        rows = self.lint("--base", weakened, expected=1)
        self.assertIn(("source.py", "F401"), [(row["path"], row["rule"]) for row in rows])

    def assert_missing_unused_import_rule(self, rows):
        (row,) = rows
        self.assertEqual(row["path"], "pyproject.toml")
        self.assertIn("F401", row["message"])

    def test_required_rule_still_reports_new_imports_after_a_file_specific_ignore(self):
        config_path = self.repo / "pyproject.toml"
        config = config_path.read_text(encoding="utf-8")
        ignores = '\n[tool.ruff.lint.per-file-ignores]\n"source.py" = ["F401"]\n'
        self.write("pyproject.toml", config + ignores)
        self.write("source.py", "import os\n\nVALUE = 1\n")
        self.git("add", ".")
        base = self.commit("测试: 记录已配置路径例外的历史未用导入")
        self.assertEqual(self.lint("--base", base, expected=0), [])
        rows = self.lint("--all", expected=1)
        self.assertEqual([(row["path"], row["rule"], row["line"]) for row in rows], [("source.py", "F401", 1)])

        self.write("source.py", "import os\nimport sys\n\nVALUE = 1\n")
        self.git("add", "source.py")
        self.commit("测试: 在后续提交中引入新的未用导入")
        rows = self.lint("--base", base, expected=1)
        self.assertEqual([(row["path"], row["rule"], row["line"]) for row in rows], [("source.py", "F401", 2)])

    def test_extended_config_preserves_history_from_before_policy_adoption(self):
        config = (self.repo / "pyproject.toml").read_text(encoding="utf-8")
        self.write("pyproject.toml", config.split("[tool.ruff.lint]", 1)[0])
        self.write("old.py", "import os\n\nVALUE = 1\n")
        self.git("add", ".")
        base = self.commit("测试: 记录门禁启用前的历史未用导入")

        extended = config.replace('"F401"', '"F4"').replace(
            "[tool.ruff.lint]\n", '[tool.ruff.lint]\nextend-select = ["E741"]\n',
        )
        self.write("pyproject.toml", extended)
        self.write("new.py", "def value():\n    l = 2\n    return l\n")
        self.git("add", "pyproject.toml", "new.py")
        self.commit("测试: 扩展规则并使用等价规则前缀")

        rows = self.lint("--base", base, expected=1)
        self.assertEqual([(row["path"], row["rule"]) for row in rows], [("new.py", "E741")])
        rows = self.lint("--all", expected=1)
        self.assertEqual([(row["path"], row["rule"]) for row in rows], [("new.py", "E741"), ("old.py", "F401")])


if __name__ == "__main__":
    unittest.main()
