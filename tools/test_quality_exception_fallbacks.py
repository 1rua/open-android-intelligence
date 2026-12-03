import json
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from textwrap import dedent

ROOT = Path(__file__).resolve().parent.parent
PYTHON_FALLBACK = """\
    def read_count(text):
        try:
            return int(text)
        except ValueError:
            return 0
    """
JAVA_FALLBACK = """\
    import java.io.BufferedReader;
    import java.io.IOException;

    class Read {
        String line(BufferedReader reader) {
            try {
                return reader.readLine();
            } catch (IOException error) {
                return null;
            }
        }
    }
    """
KOTLIN_FALLBACK = """\
    fun readCount(text: String): Int = runCatching { text.toInt() }.getOrDefault(0)
    """


class ExceptionFallbackTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory(prefix="oai-quality-fallback-")
        self.addCleanup(directory.cleanup)
        self.repo = Path(directory.name)
        shutil.copyfile(ROOT / "pyproject.toml", self.repo / "pyproject.toml")
        (self.repo / ".toolchains").symlink_to(ROOT / ".toolchains", target_is_directory=True)
        quality = self.repo / "tools/quality"
        quality.mkdir(parents=True)
        for name in ("detekt.yml", "checkstyle.xml"):
            shutil.copyfile(ROOT / "tools/quality" / name, quality / name)
        self.git("init", "-q")
        self.commit("pyproject.toml", "tools/quality")

    def git(self, *args):
        subprocess.run(["git", *args], cwd=self.repo, check=True, capture_output=True)

    def commit(self, *paths):
        self.git("add", *paths)
        # 为独立测试仓库建立可比较的提交。
        self.git(
            "-c", "user.email=quality@example.invalid", "-c", "user.name=Quality Test",
            "commit", "-m", "测试: 建立质量检查基线",
        )

    def write(self, path, source):
        (self.repo / path).write_text(dedent(source), encoding="utf-8")

    def lint(self, *args, expected):
        result = subprocess.run(
            [sys.executable, str(ROOT / "tools/code_quality.py"), "--json", *args],
            cwd=self.repo, capture_output=True, text=True, check=False,
        )
        self.assertEqual(result.returncode, expected, result.stdout + result.stderr)
        return [(item["path"], item["rule"]) for item in json.loads(result.stdout)]

    def test_python_catch_cannot_replace_failure_with_zero(self):
        self.write("count.py", PYTHON_FALLBACK)
        self.assertEqual(self.lint(expected=1), [("count.py", "silent-except")])

    def test_python_catch_cannot_assign_and_return_a_default(self):
        source = PYTHON_FALLBACK.replace("return 0", "count = 0\n            return count")
        self.write("count.py", source)
        self.assertEqual(self.lint(expected=1), [("count.py", "silent-except")])

    def test_java_catch_cannot_replace_failure_with_null(self):
        self.write("Read.java", JAVA_FALLBACK)
        self.assertEqual(self.lint(expected=1), [("Read.java", "silent-except")])

    def test_java_catch_cannot_replace_failure_with_an_empty_string(self):
        self.write("Read.java", JAVA_FALLBACK.replace("return null;", 'return "";'))
        self.assertEqual(self.lint(expected=1), [("Read.java", "silent-except")])

    def test_kotlin_run_catching_cannot_replace_failure_with_zero(self):
        self.write("Read.kt", KOTLIN_FALLBACK)
        self.assertEqual(self.lint(expected=1), [("Read.kt", "silent-except")])

    def test_kotlin_get_or_else_cannot_replace_failure_with_zero(self):
        self.write("Read.kt", KOTLIN_FALLBACK.replace(".getOrDefault(0)", ".getOrElse { 0 }"))
        self.assertEqual(self.lint(expected=1), [("Read.kt", "silent-except")])

    def test_kotlin_empty_failure_callback_does_not_handle_the_error(self):
        self.write("Read.kt", """\
            fun readCount(text: String): Int = runCatching { text.toInt() }
                .onFailure { /* no handling */ }
                .getOrDefault(defaultValue = -1)
            """)
        self.assertEqual(self.lint(expected=1), [("Read.kt", "silent-except")])

    def test_kotlin_fallback_in_crlf_source_is_reported(self):
        source = dedent(KOTLIN_FALLBACK).replace("\n", "\r\n")
        (self.repo / "Read.kt").write_bytes(source.encode("utf-8"))
        self.assertEqual(self.lint(expected=1), [("Read.kt", "silent-except")])

    def test_python_feedback_and_typed_failure_are_allowed(self):
        self.write("read.py", """\
            import logging
            from dataclasses import dataclass


            @dataclass
            class ReadFailure:
                error: ValueError


            def read_with_log(text):
                try:
                    return int(text)
                except ValueError:
                    logging.exception("Count could not be read")
                    count = 0
                    return count


            def read_or_raise(text):
                try:
                    return int(text)
                except ValueError:
                    raise


            def read_or_fail(text):
                try:
                    return int(text)
                except ValueError as error:
                    result = ReadFailure(error)
                    return result
            """)
        self.assertEqual(self.lint(expected=0), [])

    def test_java_feedback_and_typed_failure_are_allowed(self):
        self.write("Read.java", """\
            import java.io.BufferedReader;
            import java.io.IOException;
            import java.util.logging.Logger;

            class Read {
                record ReadFailure(IOException error) {}

                String readWithLog(BufferedReader reader, Logger logger) {
                    try { return reader.readLine(); }
                    catch (IOException error) { logger.warning(error.toString()); return ""; }
                }

                String readOrThrow(BufferedReader reader) throws IOException {
                    try { return reader.readLine(); }
                    catch (IOException error) { throw error; }
                }

                Object readOrFail(BufferedReader reader) {
                    try { return reader.readLine(); }
                    catch (IOException error) { return new ReadFailure(error); }
                }
            }
            """)
        self.assertEqual(self.lint(expected=0), [])

    def test_kotlin_feedback_and_typed_failure_are_allowed(self):
        self.write("Read.kt", """\
            import java.util.logging.Logger

            sealed interface ReadResult {
                data class Count(val value: Int) : ReadResult
                data object InvalidCount : ReadResult
            }

            fun readWithLog(text: String, logger: Logger): Int = runCatching { text.toInt() }
                .onFailure { logger.warning(it.toString()) }
                .getOrDefault(0)

            fun readOrThrow(text: String): Int = runCatching { text.toInt() }.getOrThrow()

            fun readOrFail(text: String): ReadResult = runCatching<ReadResult> { ReadResult.Count(text.toInt()) }
                .getOrDefault(ReadResult.InvalidCount)

            fun readOrLogElse(text: String, logger: Logger): Int = runCatching { text.toInt() }.getOrElse {
                logger.warning(it.toString())
                0
            }

            fun readOrThrowElse(text: String): Int = runCatching { text.toInt() }.getOrElse { throw it }

            fun readOrFailElse(text: String): ReadResult = runCatching<ReadResult> { ReadResult.Count(text.toInt()) }
                .getOrElse { ReadResult.InvalidCount }
            """)
        self.assertEqual(self.lint(expected=0), [])

    def test_historical_fallbacks_are_reported_only_in_the_full_audit(self):
        files = {"count.py": PYTHON_FALLBACK, "Read.java": JAVA_FALLBACK, "Read.kt": KOTLIN_FALLBACK}
        for path, source in files.items():
            self.write(path, source)
        self.commit(*files)

        for path, source in files.items():
            self.write(path, "\n" + dedent(source))
        self.assertEqual(self.lint(expected=0), [])
        self.assertEqual(set(self.lint("--all", expected=1)), {(path, "silent-except") for path in files})

        self.write("count.py", PYTHON_FALLBACK.replace("return 0", "return -1"))
        self.assertEqual(self.lint(expected=1), [("count.py", "silent-except")])


if __name__ == "__main__":
    unittest.main()
