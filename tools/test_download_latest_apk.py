import errno
import os
import shutil
import subprocess
import unittest
from pathlib import Path
from tempfile import mkdtemp

CLI = Path(__file__).resolve().with_name("download-latest-apk")
APK_NAME = "app-full-debug.apk"
APK_BYTES = b"new APK payload"
APK_SHA256 = "6920b50578882e48bafcced4e03b207a60fb057b11c9a8e1639639bb9e7209c0"
UPDATE_METADATA = b'{"channel":"preview"}\n'

# 只替换 GitHub 服务边界，下载到 CLI 给定的目录后由真实文件操作完成发布和回收。
GH_STUB = r'''#!/usr/bin/env bash
set -euo pipefail
case "$1 $2" in
  "auth status") ;;
  "run view")
    [[ "$3" == 42 && "$4" == --json ]]
    case "$5" in
      status,url) printf 'completed\thttps://example.invalid/runs/42\n' ;;
      conclusion) printf 'success\n' ;;
      *) exit 2 ;;
    esac
    ;;
  "api repos/{owner}/{repo}/actions/runs/42/artifacts") printf '1\n' ;;
  "run download")
    [[ "$3" == 42 && "$4" == --name && "$5" == app-full-debug && "$6" == --dir ]]
    cp -a -- "$APK_TEST_PAYLOAD/." "$7/"
    if [[ -n "${APK_TEST_TRASH_LINK:-}" ]]; then
      ln -s -- "$7" "$APK_TEST_TRASH_LINK"
    fi
    exit "${APK_TEST_DOWNLOAD_STATUS:-0}"
    ;;
  *) printf '测试替身收到未预期的 gh 参数：%s\n' "$*" >&2; exit 2 ;;
esac
'''


def create_scratch():
    workspace_trash = CLI.parent.parent / ".worktrees" / "trash"
    temporary_trash = Path(os.environ.get("TMPDIR") or "/tmp") / "open-android-intelligence-trash"
    # 部分挂载忽略 chmod，只在工作区无法复现权限时使用系统临时回收目录。
    for trash in (workspace_trash, temporary_trash):
        try:
            trash.mkdir(mode=0o700, parents=True, exist_ok=True)
            scratch = Path(mkdtemp(prefix="test-download-apk-", dir=trash)).resolve()
        except OSError as error:
            if error.errno not in {errno.EACCES, errno.EROFS}:
                raise
            continue
        scratch.chmod(0o555)
        read_only = (scratch.stat().st_mode & 0o222) == 0
        scratch.chmod(0o700)
        if read_only:
            return scratch
    raise RuntimeError("测试现场无法设置目录写权限")


class TestDownloadLatestApk(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.scratch = create_scratch()

    def setUp(self):
        scratch = Path(mkdtemp(prefix="case-", dir=self.scratch))
        self.checkout = scratch / "source checkout"
        self.output = scratch / "apk output"
        self.payload = scratch / "payload"
        bin_dir = scratch / "bin"
        for directory in (self.checkout / "tools", self.output, self.payload, bin_dir):
            directory.mkdir(parents=True)
        shutil.copyfile(CLI, self.checkout / "tools" / CLI.name)
        gh = bin_dir / "gh"
        gh.write_text(GH_STUB, encoding="utf-8")
        gh.chmod(0o755)
        self.env = {
            "PATH": f"{bin_dir}{os.pathsep}{os.defpath}",
            "APK_TEST_PAYLOAD": str(self.payload),
            "LC_ALL": "C",
        }
        (self.payload / APK_NAME).write_bytes(APK_BYTES)
        (self.payload / "oai-update.json").write_bytes(UPDATE_METADATA)

    def run_download(self):
        command = ["bash", "tools/download-latest-apk", "--run", "42", "--out", "../apk output"]
        if os.geteuid() == 0:
            # root 运行测试时也遵守真实目录写权限。
            command[:0] = ["setpriv", "--bounding-set=-dac_override,-dac_read_search"]
        return subprocess.run(
            command, cwd=self.checkout, env=self.env, capture_output=True,
            encoding="utf-8", timeout=10, check=False,
        )

    def assert_published(self, result):
        apk = self.output / APK_NAME
        self.assertEqual(apk.read_bytes(), APK_BYTES)
        self.assertEqual((self.output / "oai-update.json").read_bytes(), UPDATE_METADATA)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn(f"已下载：{apk}\n", result.stdout)
        self.assertRegex(result.stdout, r"(?m)^大小：\S+$")
        self.assertIn(f"SHA256：{APK_SHA256}\n", result.stdout)
        self.assertIn(f'安装：adb install -r "{apk}"\n', result.stdout)

    def assert_staging_retained(self, result):
        staging = [path for path in self.output.iterdir() if path.is_dir()]
        self.assertEqual(len(staging), 1, result.stdout + result.stderr)
        self.assertIn(f"警告：无法回收暂存目录，已保留在：{staging[0]}\n", result.stderr)

    def make_read_only(self, path):
        self.addCleanup(path.chmod, path.stat().st_mode & 0o777)
        path.chmod(0o555)

    def test_read_only_checkout_preserves_download_and_reports_retained_staging(self):
        self.make_read_only(self.checkout)

        result = self.run_download()

        self.assert_published(result)
        self.assert_staging_retained(result)

    def test_read_only_trash_preserves_download_and_reports_retained_staging(self):
        trash = self.checkout / ".worktrees" / "trash" / "apk-download"
        trash.mkdir(parents=True)
        self.make_read_only(trash)

        result = self.run_download()

        self.assert_published(result)
        self.assert_staging_retained(result)

    def test_trash_move_failure_preserves_download_and_reports_retained_staging(self):
        # 让回收路径指向本次暂存目录，真实 mv 会拒绝把目录移到自身下面。
        self.env["TRASH_DIR"] = self.env["APK_TEST_TRASH_LINK"] = str(self.checkout / "回收链接")

        result = self.run_download()

        self.assert_published(result)
        self.assert_staging_retained(result)

    def test_preferred_apk_and_metadata_are_published_to_writable_output(self):
        (self.output / APK_NAME).write_bytes(b"old APK payload")
        (self.payload / "a-other.apk").write_bytes(b"another APK payload")
        (self.payload / ".metadata").write_bytes(b"extra metadata")

        result = self.run_download()

        self.assert_published(result)
        self.assertEqual((self.output / "a-other.apk").read_bytes(), b"another APK payload")
        self.assertEqual((self.output / ".metadata").read_bytes(), b"extra metadata")
        trash = self.checkout / ".worktrees" / "trash" / "apk-download"
        self.assertTrue(any(path.is_dir() for path in trash.rglob(".staging.*")))
        self.assertEqual(sorted(path.name for path in self.output.iterdir()), [
            ".metadata", "a-other.apk", APK_NAME, "oai-update.json",
        ])
        self.assertEqual(result.stderr, "")

    def test_configured_trash_is_used_with_read_only_checkout(self):
        trash = self.checkout.parent / "custom trash"
        self.env["TRASH_DIR"] = str(trash)
        self.make_read_only(self.checkout)

        result = self.run_download()

        self.assert_published(result)
        self.assertTrue(any(path.is_dir() for path in trash.rglob(".staging.*")))
        self.assertEqual(result.stderr, "")

    def test_missing_apk_does_not_report_an_old_output_as_downloaded(self):
        (self.payload / APK_NAME).rename(self.payload / "not-an-apk.txt")
        (self.output / APK_NAME).write_bytes(b"old APK payload")

        result = self.run_download()

        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("本次产物中未找到 APK 文件", result.stderr)
        self.assertNotIn("已下载：", result.stdout)
        self.assertEqual((self.output / APK_NAME).read_bytes(), b"old APK payload")
        self.assertFalse((self.output / "oai-update.json").exists())

    def test_failed_download_does_not_publish_partially_downloaded_files(self):
        self.env["APK_TEST_DOWNLOAD_STATUS"] = "1"

        result = self.run_download()

        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("产物下载失败", result.stderr)
        self.assertNotIn("已下载：", result.stdout)
        self.assertFalse((self.output / APK_NAME).exists())

    def test_publish_failure_does_not_report_success(self):
        (self.output / APK_NAME).mkdir()
        existing = self.output / APK_NAME / "existing file"
        existing.write_bytes(b"do not replace")

        result = self.run_download()

        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertNotIn("已下载：", result.stdout)
        self.assertEqual(existing.read_bytes(), b"do not replace")


if __name__ == "__main__":
    unittest.main()
