import os
import select
import shutil
import signal
import subprocess
import sys
import unittest
from contextlib import suppress
from pathlib import Path
from tempfile import mkdtemp

ROOT = Path(__file__).resolve().parents[1]


class DeveloperToolsTest(unittest.TestCase):
    def setUp(self):
        # 钩子用例需要真实切换执行位，工作区所在的共享挂载盘可能强制所有文件可执行。
        self.repo = Path(mkdtemp(prefix="oai-developer-"))
        self.env = {key: value for key, value in os.environ.items() if not key.startswith("GIT_")}
        self.env.update(GIT_CONFIG_NOSYSTEM="1", GIT_CONFIG_GLOBAL=os.devnull)
        self.command("git", "init", "-q", "--template=", "-b", "dev", check=True)
        for name in (
            "Makefile", ".githooks/pre-commit", "pyproject.toml", "tools/run-smart-test.sh",
            "tools/e2e/core/project_paths.py",
        ):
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

    def test_status_reports_real_host_prerequisites_without_disclosing_local_values(self):
        secret = self.repo / "private-test-path"
        self.env.update(OAI_E2E_HOST_PLUGIN=str(secret), OAI_E2E_DSH_MANIFEST=str(secret))
        before = self.command("bash", "tools/run-smart-test.sh", "status", check=True).stdout
        self.assertIn("真实会话验收", before)
        self.assertIn("OAI_E2E_HOST_PLUGIN", before)
        self.assertIn("OAI_E2E_DSH_MANIFEST", before)
        self.assertNotIn(str(secret), before)
        secret.write_text("不得打印测试内容", encoding="utf-8")
        after = self.command("bash", "tools/run-smart-test.sh", "status", check=True).stdout
        self.assertNotIn("OAI_E2E_HOST_PLUGIN", after)
        self.assertNotIn("OAI_E2E_DSH_MANIFEST", after)
        self.assertNotIn("不得打印测试内容", after)
        self.assertNotIn(str(secret), after)

    def test_status_checks_the_selected_pythons_version_against_the_project_minimum(self):
        # 使用真实解释器和可发现的模块，调整声明以覆盖低于和达到最低版本的情况。
        python = self.repo / ".venv/remote-e2e/bin/python"
        python.parent.mkdir(parents=True)
        python.symlink_to(sys.executable)
        self.env.pop("VIRTUAL_ENV", None)
        modules = self.repo / "python-modules"
        modules.mkdir()
        for module in ("uiautomator2", "PIL"):
            (modules / f"{module}.py").touch()
        self.install("selected-sdk/platform-tools/adb", "exit 8")
        self.install("tools/bin/ffprobe", "exit 8")
        self.install("tools/bin/python3", "exit 8")
        config = self.repo / "local-config"
        config.touch()
        self.env.update(
            ANDROID_HOME="selected-sdk", OAI_E2E_HOST_PLUGIN=str(config), OAI_E2E_DSH_MANIFEST=str(config),
            PATH=str(self.repo / "tools/bin") + os.pathsep + self.env["PATH"], PYTHONPATH=str(modules),
        )
        project = self.repo / "pyproject.toml"
        major, minor = sys.version_info[:2]
        project.write_text(f'[project]\nrequires-python = ">={major}.{minor + 1}"\n', encoding="utf-8")
        run = ("bash", "tools/run-smart-test.sh", "status")
        pending = self.command(*run, check=True).stdout
        self.assertIn(f"真实会话验收 | 待准备 Python >={major}.{minor + 1}", pending)
        project.write_text(f'[project]\nrequires-python = ">={major}.{minor}"\n', encoding="utf-8")
        ready = self.command(*run, check=True).stdout
        self.assertIn("真实会话验收 | 本地依赖已找到，设备及服务未探测", ready)

    def test_status_requires_the_selected_sdks_adb_even_if_path_has_one(self):
        self.install("tools/bin/adb", "exit 8")
        self.env.update(ANDROID_HOME="selected-sdk", PATH=str(self.repo / "tools/bin") + os.pathsep + self.env["PATH"])
        report = self.command("bash", "tools/run-smart-test.sh", "status", check=True).stdout
        self.assertIn("adb", report)
        self.install("selected-sdk/platform-tools/adb", "exit 8")
        ready = self.command("bash", "tools/run-smart-test.sh", "status", check=True).stdout
        self.assertNotIn("adb", ready)
        # 同名目录也有执行位，但不是可启动的 adb。
        (self.repo / "directory-sdk/platform-tools/adb").mkdir(parents=True)
        self.env["ANDROID_HOME"] = "directory-sdk"
        report = self.command("bash", "tools/run-smart-test.sh", "status", check=True).stdout
        self.assertIn("adb", report)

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
        if shutil.which("flock"):
            self.assertIn("开始", first.stderr)
        self.assertNotIn("等待", first.stderr)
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
        # 隔离 PATH，验证系统没有 flock 时仍可直接启动。
        self.env["PATH"] = str(self.repo / "missing-bin")
        fallback = self.command(shutil.which("bash"), *run[1:])
        self.assertEqual(fallback.returncode, 23, fallback.stderr)
        self.assertEqual(fallback.stdout.splitlines(), [java, "", sdk, *run[-2:]])
        self.assertEqual(fallback.stderr, "")

    def test_linked_worktree_reuses_android_tools_and_lock_after_local_node_setup(self):
        for name in ("JAVA_HOME", "ANDROID_HOME", "ANDROID_SDK_ROOT", "OAI_TOOLCHAINS_ROOT"):
            self.env.pop(name, None)
        self.install(".toolchains/jdk-21-extract/local/bin/javac", "exit 0")
        self.install(".toolchains/android-sdk/platform-tools/adb", "exit 0")
        self.command("git", "worktree", "add", "--detach", "新工作树", check=True)
        shared = self.repo / ".toolchains"
        self.repo /= "新工作树"
        # 只装过 Node 和静态工具的工作树仍须找到主仓库的 Android 环境。
        self.install(".toolchains/node-v24.18.0-linux-x64/bin/node", "exit 0")
        self.install("apps/android/gradlew", 'printf "%s\\n" "$JAVA_HOME" "$ANDROID_HOME"')
        run = ["bash", "tools/run-smart-test.sh", "gradle", ":app:testFullDebugUnitTest"]
        result = self.command(*run, check=True)
        self.assertEqual(result.stdout.splitlines(), [str(shared / "jdk-21-extract/local"), str(shared / "android-sdk")])
        if shutil.which("flock"):
            self.assertTrue((shared / "android-gradle-validation.lock").exists())
            (self.repo / ".toolchains/android-sdk").symlink_to(shared / "android-sdk")
            self.command(*run, check=True)
            self.assertFalse((self.repo / ".toolchains/android-gradle-validation.lock").exists())
        # 工作树内的开发依赖应继续生效，主仓库可能只准备了 Android SDK。
        self.install(".toolchains/code-quality/venv/bin/python", 'if [ "$1" = "-c" ]; then exit 0; fi\nexit 72')
        self.assertEqual(self.command("bash", "tools/run-smart-test.sh", "fast").returncode, 72)
        self.env["OAI_TOOLCHAINS_ROOT"] = "指定目录"
        self.install("指定目录/android-sdk/platform-tools/adb", "exit 0")
        self.assertEqual(self.command(*run, check=True).stdout.splitlines(), ["", str(self.repo / "指定目录/android-sdk")])

    @unittest.skipUnless(shutil.which("flock"), "本机没有 flock")
    def test_gradle_reports_lock_contention_and_releases_lock_with_daemon_running(self):
        import fcntl

        self.env["OAI_TOOLCHAINS_ROOT"] = "shared toolchains"
        lock_file = self.repo / "shared toolchains/android-gradle-validation.lock"
        lock_file.parent.mkdir()
        # 用一个仍在运行的子进程模拟 Gradle daemon。
        self.install("apps/android/gradlew", 'sleep 30 </dev/null >/dev/null 2>&1 &\nprintf "%s\\n" "$!"\nexit 23')
        private_argument = "-Pprivate=private-value"
        run = ["bash", "tools/run-smart-test.sh", "gradle", private_argument]
        with lock_file.open("a") as holder:
            fcntl.flock(holder, fcntl.LOCK_EX)
            with subprocess.Popen(
                run, cwd=self.repo, env=self.env, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
            ) as process:
                try:
                    ready, _, _ = select.select([process.stderr], [], [], 3)
                    waiting = os.read(process.stderr.fileno(), 4096).decode() if ready else ""
                    fcntl.flock(holder, fcntl.LOCK_UN)
                    output, started = process.communicate(timeout=10)
                finally:
                    if process.poll() is None:
                        process.kill()
        daemon_pid = int(output.strip())
        try:
            self.assertIn("等待", waiting)
            self.assertNotIn("开始", waiting)
            self.assertIn("开始", started)
            self.assertNotIn("private-value", waiting + started)
            self.assertNotIn(str(self.repo), waiting + started)
            self.assertEqual(process.returncode, 23)
            os.kill(daemon_pid, 0)
            self.assertEqual(self.command("flock", "-n", str(lock_file), "true").returncode, 0)
        finally:
            with suppress(ProcessLookupError):
                os.kill(daemon_pid, signal.SIGTERM)

    def test_gradle_wrapper_preserves_arguments_and_jvm_options(self):
        android = self.repo / "Android project's $data"
        android.mkdir()
        shutil.copy2(ROOT / "apps/android/gradlew", android / "gradlew")
        # 只替换 Java，记录包装脚本实际传给 JVM 的每个参数。
        self.install("custom java/bin/java", 'printf "%s\\0" "$@"\nexit 23')
        self.env.update(
            JAVA_HOME=str(self.repo / "custom java"),
            JAVA_OPTS='-Djava.label="Local JVM" -Xmx384m',
            GRADLE_OPTS='-Dgradle.label="Local Gradle"',
        )
        arguments = [
            ":app:testFullDebugUnitTest",
            "-Dorg.gradle.jvmargs=-Xmx5g -Dfile.encoding=UTF-8 -XX:+UseParallelGC",
            "-p", "../Android project",
            "--tests", "Example Test",
            '-Pmessage=literal * $data "quotes"',
            "",
        ]
        result = self.command(f"./{android.name}/gradlew", *arguments)
        self.assertEqual(result.returncode, 23, result.stderr)
        java_arguments = result.stdout.removesuffix("\0").split("\0")
        main = java_arguments.index("org.gradle.wrapper.GradleWrapperMain")
        self.assertEqual(java_arguments[main + 1:], arguments)
        self.assertEqual(java_arguments[main - 3:main], [
            "-Dorg.gradle.appname=gradlew", "-classpath", str(android / "gradle/wrapper/gradle-wrapper.jar"),
        ])
        self.assertEqual(java_arguments[:5], [
            "-Xmx64m", "-Xms64m", "-Djava.label=Local JVM", "-Xmx384m", "-Dgradle.label=Local Gradle",
        ])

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
