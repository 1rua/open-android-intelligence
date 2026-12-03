import json
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ENTRY = ROOT / "tools/code_quality.py"

JAVA_BLOCKS = """\
class Example {
    void check(boolean ready, Runnable action) {
        if (ready) {
            for (int index = 0; index < 1; index++) {
                while (ready) {
                    try {
                        synchronized (this) {
                            action.run();
                        }
                    } finally {
                        action.run();
                    }
                }
            }
        }
    }
}
"""
SHELL_BLOCKS = """\
#!/usr/bin/env bash
if true; then
  if true; then
    if true; then
      if true; then
        if true; then
          :
        fi
      fi
    fi
  fi
fi
"""


class JavaShellQualityTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory(prefix="oai-java-shell-quality-")
        self.addCleanup(directory.cleanup)
        self.repo = Path(directory.name)
        config = Path("tools/quality/checkstyle.xml")
        (self.repo / config.parent).mkdir(parents=True)
        shutil.copyfile(ROOT / config, self.repo / config)
        (self.repo / ".toolchains").symlink_to(ROOT / ".toolchains", target_is_directory=True)
        self.git("init", "-q")
        self.commit(str(config))

    def commit(self, *paths):
        self.git("add", "--", *paths)
        self.git(
            "-c", "user.name=Quality Test", "-c", "user.email=quality@example.invalid",
            "-c", "core.hooksPath=.githooks", "commit", "-qm", "测试: 提交门禁基线",
        )

    def git(self, *args):
        subprocess.run(["git", *args], cwd=self.repo, capture_output=True, check=True)

    def write(self, path, source):
        (self.repo / path).write_text(source, encoding="utf-8")

    def run_lint(self, expected):
        result = subprocess.run(
            [sys.executable, str(ENTRY), "--json"], cwd=self.repo, capture_output=True, text=True, check=False,
        )
        self.assertEqual(result.returncode, expected, result.stdout + result.stderr)
        return result

    def test_java_reports_mixed_control_nesting(self):
        self.write("Example.java", JAVA_BLOCKS)
        findings = json.loads(self.run_lint(1).stdout)
        self.assertEqual(
            [(item["path"], item["line"], item["end"], item["rule"]) for item in findings],
            [("Example.java", 3, 15, "max-nesting")],
        )

    def test_shell_reports_top_level_nested_if(self):
        self.write("example.sh", SHELL_BLOCKS)
        findings = json.loads(self.run_lint(1).stdout)
        self.assertEqual(
            [(item["path"], item["line"], item["end"], item["rule"]) for item in findings],
            [("example.sh", 2, 12, "max-nesting")],
        )

    def test_java_parse_failure_reports_checkstyle_error(self):
        self.write("Example.java", "class Example { void check() { if (true { } } }\n")
        result = self.run_lint(2)
        self.assertIn("Checkstyle", result.stderr)
        self.assertIn("Example.java", result.stderr)
        self.assertIn("1:40: mismatched input '{' expecting ')'", result.stderr)
        self.assertEqual(result.stdout, "")

    def test_java_checkstyle_violations_remain_findings(self):
        self.write("Example.java", "import java.util.List;\nimport java.util.Map;\nclass Example {}\n")
        findings = json.loads(self.run_lint(1).stdout)
        self.assertEqual(
            [(item["line"], item["rule"]) for item in findings],
            [(1, "UnusedImportsCheck"), (2, "UnusedImportsCheck")],
        )

    def test_four_layers_and_independent_functions_are_accepted(self):
        java = """\
class Example {
    synchronized void check(boolean ready, Runnable action) {
        if (!ready) {
            return;
        } else if (ready) {
            for (int index = 0; index < 1; index++) {
                while (ready) {
                    try {
                        Runnable task = () -> {
                            if (ready) {
                                action.run();
                            }
                        };
                        task.run();
                    } finally {
                        action.run();
                    }
                }
            }
        }
    }
}
"""
        self.write("Example.java", java)
        shell = SHELL_BLOCKS.replace(
            "        if true; then\n          :\n        fi",
            "        check() {\n          if true; then :; fi\n        }\n        check",
        )
        self.write("example.sh", shell)
        self.assertEqual(json.loads(self.run_lint(0).stdout), [])

    def test_existing_control_blocks_survive_shifts_but_report_edits_to_the_block(self):
        self.write("Example.java", JAVA_BLOCKS)
        self.write("example.sh", SHELL_BLOCKS)
        self.commit("Example.java", "example.sh")

        # 块外插入一行只移动位置，已有诊断应被基线抵消。
        java = "// 类说明。\n" + JAVA_BLOCKS
        shell = SHELL_BLOCKS.replace("#!/usr/bin/env bash\n", "#!/usr/bin/env bash\n# 脚本说明。\n")
        self.write("Example.java", java)
        self.write("example.sh", shell)
        self.assertEqual(json.loads(self.run_lint(0).stdout), [])

        # 块内改动属于本次检查范围，即使嵌套深度本身未变。
        self.write("Example.java", java.replace("action.run();", "action.run(); // 调用任务。", 1))
        self.write("example.sh", shell.replace("          :\n", "          : # 空操作。\n"))
        findings = json.loads(self.run_lint(1).stdout)
        self.assertEqual(
            [(item["path"], item["line"], item["end"], item["rule"]) for item in findings],
            [("Example.java", 4, 16, "max-nesting"), ("example.sh", 3, 13, "max-nesting")],
        )

if __name__ == "__main__":
    unittest.main()
