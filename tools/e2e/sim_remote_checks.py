"""Android E2E 测试框架核心底座单元测试套件。"""

from __future__ import annotations

import os
import subprocess
import sys
from pathlib import Path

import pytest

# 确保直接调用 `pytest tools/e2e/test_e2e_framework.py` 时也能按相对路径找到仓库根目录
_REPO_ROOT = Path(__file__).resolve().parents[2]
if str(_REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(_REPO_ROOT))

from tools.e2e.core import (
    AuthEnvironmentManager,
    E2EAuthEnvironmentError,
    IsolatedAuthEndpoint,
    resolve_repo_root,
)


def test_auth_env_local_sim_end_to_end_protocol_and_clean_exit() -> None:
    """实测启动 fixed-server.mjs + sim_remote_host.mjs，完成真实客户端握手、发消息与优雅退出。"""
    repo_root = resolve_repo_root()

    # 未连接模拟器时 snapshot 模式应清晰报错
    with pytest.raises(E2EAuthEnvironmentError):
        AuthEnvironmentManager(mode="snapshot", driver=None, repo_root=repo_root).start()

    mgr = AuthEnvironmentManager(
        mode="local-sim",
        driver=None,
        repo_root=repo_root,
        startup_timeout=20.0,
    )
    endpoint = mgr.start()
    try:
        assert isinstance(endpoint, IsolatedAuthEndpoint)
        assert endpoint.mode == "local-sim"
        assert endpoint.origin.startswith("http://127.0.0.1:")
        assert endpoint.fixture_account == "fixture@example.test"
        assert endpoint.host_name == "E2E Sim Host"
        assert endpoint.host_id

        run_sim_probe(repo_root, endpoint)
    finally:
        fixed_proc = mgr._fixed_server_proc
        sim_proc = mgr._sim_host_proc
        mgr.close()
        if fixed_proc is not None:
            assert fixed_proc.poll() is not None
        if sim_proc is not None:
            assert sim_proc.poll() is not None



def run_sim_probe(repo_root, endpoint):
    # 启动隔离 Node 客户端进程：完整跑一遍登录、注册、WS 连接、Noise IK 握手、
    # describe/workspace/create/follow/prompt，并验证收到 "E2E_PONG: Hello OAI E2E"
    from tools.e2e.core.auth_env import _discover_fallback_node_modules, _resolve_node_binary

    node_bin = _resolve_node_binary(repo_root)
    fallback_dirs = _discover_fallback_node_modules(repo_root)
    env = os.environ.copy()
    if fallback_dirs:
        env["OAI_NODE_FALLBACK_MODULES"] = os.pathsep.join(
            str(p) for p in fallback_dirs
        )

    probe_script = Path(__file__).with_name("sim_client_probe.mjs")
    proc = subprocess.run(
        [
            node_bin,
            "--experimental-vm-modules",
            str(probe_script),
            endpoint.origin,
            endpoint.fixture_account,
            endpoint.fixture_token,
            endpoint.host_id,
        ],
        cwd=str(repo_root),
        env=env,
        capture_output=True,
        text=True,
        timeout=15.0,
        check=False,
    )
    assert proc.returncode == 0, f"stdout={proc.stdout}\nstderr={proc.stderr}"
    assert "PROBE_OK" in proc.stdout


def test_node_modules_path_list_uses_os_separator(tmp_path: Path) -> None:
    from tools.e2e.core.auth_env import _resolve_node_binary

    repo_root = resolve_repo_root()
    extra_nm_a = tmp_path / "nm_a"
    extra_nm_b = tmp_path / "nm_b"
    extra_nm_a.mkdir()
    extra_nm_b.mkdir()
    env = os.environ.copy()
    env["OAI_NODE_FALLBACK_MODULES"] = os.pathsep.join([str(extra_nm_a), str(extra_nm_b)])
    node_bin = _resolve_node_binary(repo_root)
    proc = subprocess.run(
        [
            node_bin,
            "--input-type=module",
            "-e",
            (
                "import assert from 'node:assert/strict';"
                "import { collectNodeModulesDirs } from './tools/e2e/core/sim_remote_crypto.mjs';"
                "const [a, b] = process.argv.slice(1);"
                "const dirs = collectNodeModulesDirs();"
                "assert.ok(dirs.includes(a) && dirs.includes(b));"
                "console.log('PATHSEP_OK');"
            ),
            str(extra_nm_a.resolve()),
            str(extra_nm_b.resolve()),
        ],
        cwd=str(repo_root),
        env=env,
        capture_output=True,
        text=True,
        timeout=10.0,
        check=False,
    )
    assert proc.returncode == 0, f"stdout={proc.stdout}\nstderr={proc.stderr}"
    assert "PATHSEP_OK" in proc.stdout
