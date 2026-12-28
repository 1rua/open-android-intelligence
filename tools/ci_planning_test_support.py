"""CI 规划测试共用仓库路径与脚本加载入口。"""

import importlib.util
import os
import re
import subprocess
from pathlib import Path

import pytest
import yaml

TOOLS = Path(__file__).resolve().parent
REPO_ROOT = TOOLS.parent


def load(name):
    spec = importlib.util.spec_from_file_location(name, TOOLS / "ci" / f"{name}.py")
    module = importlib.util.module_from_spec(spec)
    assert spec.loader is not None
    spec.loader.exec_module(module)
    return module


@pytest.fixture(scope="module")
def impact():
    return load("impact")


@pytest.fixture(scope="module")
def tasks():
    return load("android_tasks")


def active_lanes(result):
    return {lane for lane, enabled in result["lanes"].items() if enabled}


def run_app_lane(tmp_path, flags, lane="app-compile", *, failed_task=""):
    """执行组合动作里的真实规划脚本，仅用替身记录 Gradle 收到的每次调用。"""
    android = tmp_path / "apps/android"
    android.mkdir(parents=True, exist_ok=True)
    if not (tmp_path / "tools").exists():
        (tmp_path / "tools").symlink_to(os.path.relpath(REPO_ROOT / "tools", tmp_path))
    wrapper = android / "gradlew"
    wrapper.write_text(
        '#!/usr/bin/env bash\nprintf "调用 %s\\n" "$*"\nif [[ "$1" == "$FAILED_TASK" ]]; then exit 37; fi\n',
        encoding="utf-8",
    )
    wrapper.chmod(0o700)
    action = yaml.safe_load((REPO_ROOT / ".github/actions/android-lane/action.yml").read_text(encoding="utf-8"))
    step = next(step for step in action["runs"]["steps"] if "./gradlew" in step.get("run", ""))
    inputs = {key: data.get("default", "") for key, data in action["inputs"].items()}
    inputs.update({"app-sections": flags["app_sections"], "app-checks": flags.get("app_checks", "")})
    inputs["app-tests"] = flags.get("app_tests", "")
    env = dict(os.environ, FAILED_TASK=failed_task)
    for key, value in step["env"].items():
        match = re.fullmatch(r"\$\{\{ inputs\.([\w-]+) }}", value)
        env[key] = inputs[match[1]] if match else value
    script = step["run"].replace("${{ inputs.lane }}", lane)
    result = subprocess.run(["bash", "-ec", script], cwd=android, env=env, text=True, capture_output=True)
    assert result.returncode == (37 if failed_task else 0), result.stdout + result.stderr
    return [line.split()[1:] for line in result.stdout.splitlines() if line.startswith("调用 ")]
