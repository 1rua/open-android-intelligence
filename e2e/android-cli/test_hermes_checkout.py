import os
import subprocess
import sys
from pathlib import Path

HELPER = Path(__file__).resolve().parent
PACKAGE = "open_android_intelligence_gateway"


def plugin(root, prefix, imports=""):
    package = root / PACKAGE
    package.mkdir(parents=True)
    (package / "__init__.py").write_text(f"from .identity import origin\n{imports}", encoding="utf-8")
    (package / "identity.py").write_text(f"origin = {prefix!r}\n", encoding="utf-8")


def resolve_plugin(root):
    env = {
        **os.environ,
        "HERMES_PLUGIN_ROOT": str(root / "checkout"),
        "PYTHONPATH": os.pathsep.join(map(str, (HELPER, root / "installed"))),
    }
    command = (
        "from hermes_checkout import ensure_plugin_importable; ensure_plugin_importable(); "
        f"from {PACKAGE} import origin; print(origin)"
    )
    return subprocess.run([sys.executable, "-B", "-c", command], cwd=root, env=env, capture_output=True, text=True, check=False)


def test_working_installed_plugin_keeps_priority(tmp_path):
    plugin(tmp_path / "installed", "installed")
    plugin(tmp_path / "checkout", "checkout")

    result = resolve_plugin(tmp_path)

    assert result.returncode == 0, result.stderr
    assert result.stdout == "installed\n"


def test_checkout_replaces_installed_plugin_with_a_missing_dependency(tmp_path):
    plugin(tmp_path / "installed", "installed", "import incomplete_install_dependency\n")
    plugin(tmp_path / "checkout", "checkout")

    result = resolve_plugin(tmp_path)

    assert result.returncode == 0, result.stderr
    assert result.stdout == "checkout\n"


def test_both_unavailable_sources_report_their_missing_dependencies(tmp_path):
    plugin(tmp_path / "installed", "installed", "import incomplete_install_dependency\n")
    plugin(tmp_path / "checkout", "checkout", "import incomplete_checkout_dependency\n")

    result = resolve_plugin(tmp_path)

    assert result.returncode != 0
    assert "incomplete_install_dependency" in result.stderr
    assert "incomplete_checkout_dependency" in result.stderr
