"""CI 规划测试共用仓库路径与脚本加载入口。"""

import importlib.util
from pathlib import Path

import pytest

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
