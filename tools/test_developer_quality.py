import os
import shutil
import subprocess
import unittest
from pathlib import Path
from tempfile import mkdtemp

ROOT = Path(__file__).resolve().parents[1]


class DeveloperToolsTest(unittest.TestCase):
    def setUp(self):
        trash = ROOT / ".worktrees/trash"
        trash.mkdir(parents=True, exist_ok=True)
        self.repo = Path(mkdtemp(prefix="developer-", dir=trash))
        self.env = {key: value for key, value in os.environ.items() if not key.startswith("GIT_")}
        self.env.update(GIT_CONFIG_NOSYSTEM="1", GIT_CONFIG_GLOBAL=os.devnull)
        self.command("git", "init", "-q", "--template=", "-b", "dev", check=True)
        for name in ("Makefile", ".githooks/pre-commit", "tools/run-smart-test.sh"):
            (self.repo / name).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(ROOT / name, self.repo / name)
        self.command("git", "add", ".", check=True)
        self.command("git", "-c", "user.name=OAI", "-c", "user.email=dev@example.invalid",
                     "commit", "-qm", "测试: 准备开发目录", check=True)

    def command(self, *args, check=False):
        return subprocess.run(args, cwd=self.repo, env=self.env, text=True, capture_output=True, check=check, timeout=10)

    def test_hooks_only_enable_repo_checks_and_status_omits_paths(self):
        before = self.command("bash", "tools/run-smart-test.sh", "status", check=True)
        self.assertIn("make hooks", before.stdout)
        for _ in range(2):
            self.command("make", "hooks", check=True)
        self.assertEqual(self.command("git", "config", "--get", "core.hooksPath").stdout.strip(), ".githooks")
        (self.repo / "private\nfile").write_text("secret", encoding="utf-8")
        report = self.command("bash", "tools/run-smart-test.sh", "status", check=True).stdout
        self.assertIn("dev", report)
        self.assertIn("变更 1", report)
        self.assertIn("已启用", report)
        self.assertNotIn("private", report)

    def test_hooks_preserve_custom_paths_and_default_hooks(self):
        hook = self.repo / ".git/hooks/commit-msg"
        hook.parent.mkdir(exist_ok=True)
        hook.write_text("#!/bin/sh\nexit 1\n", encoding="utf-8")
        hook.chmod(0o755)
        self.assertNotEqual(self.command("make", "hooks").returncode, 0)
        self.assertEqual(self.command("git", "config", "--get", "core.hooksPath").returncode, 1)
        self.command("git", "config", "core.hooksPath", "custom", check=True)
        self.assertNotEqual(self.command("make", "hooks").returncode, 0)
        self.assertEqual(self.command("git", "config", "--get", "core.hooksPath").stdout.strip(), "custom")
        self.install("custom/pre-commit", "exec .githooks/pre-commit")
        report = self.command("bash", "tools/run-smart-test.sh", "status", check=True).stdout
        self.assertIn("自定义", report)
        self.assertNotIn("未启用", report)

    def test_hooks_reject_non_executable_entry(self):
        (self.repo / ".githooks/pre-commit").chmod(0o644)
        self.assertNotEqual(self.command("make", "hooks").returncode, 0)
        self.assertEqual(self.command("git", "config", "--get", "core.hooksPath").returncode, 1)

    def test_gradle_rejects_mixed_filtered_runs_before_execution(self):
        self.install("apps/android/gradlew", "exit 0")
        run = ["bash", "tools/run-smart-test.sh", "gradle", ":app:testFullDebugUnitTest"]
        for args in (["--tests=Class", ":app:testPlayDebugUnitTest"],
                     [":gateway-client:testDebugUnitTest", "--tests", "Class"]):
            result = self.command(*run, *args)
            self.assertEqual(result.returncode, 2)
            self.assertIn("分开", result.stderr)
        self.assertEqual(self.command(*run, "--tests", "Class", "--tests=Other").returncode, 0)
        self.assertEqual(self.command(*run, ":app:testPlayDebugUnitTest").returncode, 0)

    def test_local_gradle_uses_available_tools_and_preserves_arguments_and_exit_status(self):
        for name in ("JAVA_HOME", "ANDROID_HOME", "ANDROID_SDK_ROOT", "OAI_TOOLCHAINS_ROOT"):
            self.env.pop(name, None)
        self.install("apps/android/gradlew", 'printf "%s\\n" "$JAVA_HOME" "$ANDROID_HOME" "$ANDROID_SDK_ROOT" "$@"\nexit 23')
        self.install(".toolchains/jdk-21-extract/local/bin/javac", "exit 0")
        self.install(".toolchains/android-sdk/platform-tools/adb", "exit 0")
        run = ["bash", "tools/run-smart-test.sh", "gradle", ":app:testFullDebugUnitTest", "--tests=My Test"]
        first = self.command(*run)
        self.assertEqual(first.returncode, 23, first.stderr)
        self.assertEqual(first.stdout.splitlines(), [
            str(self.repo / ".toolchains/jdk-21-extract/local"), str(self.repo / ".toolchains/android-sdk"), "", *run[-2:],
        ])
        # 以仓库根目录为基准解析显式路径，进入 Android 子目录后仍使用开发者指定的环境。
        self.env.update(JAVA_HOME="./custom java", ANDROID_HOME="custom-sdk", ANDROID_SDK_ROOT="custom-sdk")
        java = f"{self.repo}/./custom java"
        sdk = str(self.repo / "custom-sdk")
        self.assertEqual(self.command(*run).stdout.splitlines(), [java, sdk, sdk, *run[-2:]])
        self.env.update(JAVA_HOME=java, ANDROID_HOME=sdk, ANDROID_SDK_ROOT=sdk)
        self.assertEqual(self.command(*run).stdout.splitlines(), [java, sdk, sdk, *run[-2:]])
        self.env.pop("ANDROID_HOME")
        self.env["ANDROID_SDK_ROOT"] = "custom-sdk"
        self.assertEqual(self.command(*run).stdout.splitlines(), [java, "", sdk, *run[-2:]])

    def test_smart_test_uses_shared_python_and_falls_back_when_dependencies_are_missing(self):
        # 仅替换 Python 可执行文件，检查真正的验证入口如何选择环境和传递参数。
        self.install(".toolchains/code-quality/venv/bin/python", 'if [ "$1" = "-c" ]; then exit 0; fi\nexit 72')
        shared = "shared toolchains/code-quality/venv/bin/python"
        self.install(shared, 'if [ "$1" = "-c" ]; then exit 0; fi\nprintf "%s\\n" "$@"\nexit 23')
        run = ["bash", "tools/run-smart-test.sh", "fast", "--since", "dev"]
        expected = ["tools/smart-test.py", "--level", "fast", "--since", "dev"]
        for root in ("shared toolchains", str(self.repo / "shared toolchains")):
            self.env["OAI_TOOLCHAINS_ROOT"] = root
            result = self.command(*run)
            self.assertEqual(result.returncode, 23, result.stderr)
            self.assertEqual(result.stdout.splitlines(), expected)
        self.install(shared, "exit 1")
        self.install("bin/python3", 'printf "%s\\n" "$@"\nexit 37')
        self.env["PATH"] = str(self.repo / "bin") + os.pathsep + self.env["PATH"]
        result = self.command(*run)
        self.assertEqual(result.returncode, 37, result.stderr)
        self.assertEqual(result.stdout.splitlines(), expected)

    def test_status_reports_missing_node_without_stopping_or_leaking_errors(self):
        # PATH 只提供状态检查需要的基础命令，确保不会误用系统中已安装的 Node。
        binary_dir = self.repo / "bin"
        binary_dir.mkdir()
        for name in ("bash", "git", "tr", "wc"):
            (binary_dir / name).symlink_to(shutil.which(name))
        self.env.update(PATH=str(binary_dir), OAI_TOOLCHAINS_ROOT="missing-toolchains",
                        JAVA_HOME="missing-java", ANDROID_HOME="missing-sdk")
        result = self.command("bash", "tools/run-smart-test.sh", "status")
        self.assertEqual(result.returncode, 0)
        self.assertEqual(result.stderr, "")
        self.assertIn("Node 未发现 | 缺少 JDK | Android SDK 未发现", result.stdout)

    def install(self, name, body):
        entry = self.repo / name
        entry.parent.mkdir(parents=True, exist_ok=True)
        entry.write_text("#!/bin/sh\n" + body + "\n", encoding="utf-8")
        entry.chmod(0o755)
