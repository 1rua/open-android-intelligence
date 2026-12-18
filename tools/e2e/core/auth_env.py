"""鉴权环境隔离管理器：支持 AVD 黄金快照模式与本地固定服务 + 仿真主机模式。"""

from __future__ import annotations

import json
import logging
import os
import queue
import shutil
import subprocess
import threading
import urllib.parse
from collections.abc import Callable
from contextlib import ExitStack
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from .device_driver import E2EDeviceError
from .project_paths import (
    resolve_main_repo_root,
    resolve_repo_root,
    resolve_toolchains_root,
)

# 与 tools/remote-server/fixed-server.mjs 对齐的固定本地测试凭据
DEFAULT_SIM_HOST_NAME = "E2E Sim Host"
DEFAULT_SNAPSHOT_NAME = "oai_authenticated"
_LOGGER = logging.getLogger(__name__)


class E2EAuthEnvironmentError(RuntimeError):
    """隔离鉴权环境启动、快照加载或端口反向映射异常。"""


@dataclass(frozen=True)
class IsolatedAuthEndpoint:
    """隔离认证端点配置（快照直连模式或本地仿真模式）。"""

    mode: str  # "snapshot" | "local-sim"
    origin: str
    fixture_account: str
    fixture_token: str
    host_name: str = DEFAULT_SIM_HOST_NAME
    host_id: str = ""


def _resolve_node_binary(repo_root: Path) -> str:
    """优先使用仓库固定的 Node 24.18.0，其次回退到系统 PATH 中的 node。"""
    toolchains = resolve_toolchains_root(repo_root)
    fixed_node = toolchains / "node-v24.18.0-linux-x64" / "bin" / "node"
    if fixed_node.is_file() and os.access(fixed_node, os.X_OK):
        return str(fixed_node)
    path_node = shutil.which("node")
    if path_node:
        return path_node
    raise E2EAuthEnvironmentError("未找到可用的 Node.js 运行时（需 Node 24+）")


def _discover_fallback_node_modules(repo_root: Path) -> list[Path]:
    """按仓库结构、全局 npm 和已安装 CLI 查找备选模块。"""
    paths = (
        "tools/remote-server/node_modules", "tools/remote-interop/node_modules",
        "integrations/oai-android-mcp/node_modules", "node_modules",
    )
    roots = [repo_root, resolve_main_repo_root(repo_root)]
    candidates = [root / path for root in roots if root is not None for path in paths]
    candidates.extend(_global_node_modules())
    dsh_bin = shutil.which("dsh")
    if dsh_bin:
        parents = Path(dsh_bin).resolve().parents
        dsh_modules = next((p / "node_modules" for p in parents if (p / "node_modules").is_dir()), None)
        if dsh_modules is not None:
            candidates.append(dsh_modules)
    return list(dict.fromkeys(path.resolve() for path in candidates if path.is_dir()))


def _global_node_modules() -> list[Path]:
    npm_bin = shutil.which("npm")
    if not npm_bin:
        return []
    try:
        result = subprocess.run([npm_bin, "root", "-g"], capture_output=True, text=True, timeout=3.0, check=True)
    except (OSError, subprocess.SubprocessError):
        # 本地或主工作树依赖仍可使用，全局查询失败仅记录调试信息。
        _LOGGER.debug("无法查询全局 npm 模块，继续使用其他依赖路径", exc_info=True)
        return []
    stdout = result.stdout.strip()
    if not stdout:
        return []
    global_root = Path(stdout)
    return [global_root, global_root / "@deepseek-ai/dsh/node_modules"]


def _build_esm_fallback_import_arg() -> str:
    """构造内联 Node ESM 解析钩子 `--import` 参数，仅在子目录缺少 node_modules 时辅助查找。"""
    hook_src = (
        'import path from "node:path";'
        'import { pathToFileURL } from "node:url";'
        'const dirs = (process.env.OAI_NODE_FALLBACK_MODULES || "").split(path.delimiter).filter(Boolean);'
        "export async function resolve(specifier, context, nextResolve) {"
        "  try { return await nextResolve(specifier, context); } catch (err) {"
        '    if (!specifier.startsWith(".") && !specifier.startsWith("/") && '
        '!specifier.startsWith("node:") && !specifier.startsWith("data:")) {'
        "      for (const dir of dirs) {"
        '        try { return await nextResolve(specifier, { ...context, parentURL: pathToFileURL(path.join(dir, "__probe__.mjs")).href }); } catch {}'
        "      }"
        "    }"
        "    throw err;"
        "  }"
        "}"
    )
    reg_src = (
        'import { register } from "node:module";'
        f'register("data:text/javascript," + encodeURIComponent({json.dumps(hook_src)}));'
    )
    return "data:text/javascript," + urllib.parse.quote(reg_src, safe="")


def _read_first_json_line(
    proc: subprocess.Popen[str], *, timeout: float, label: str
) -> dict[str, Any]:
    """在超时窗口内异步读取子进程输出的首条合法 JSON 行，避免阻塞卡死。"""
    q: queue.Queue[tuple[str, str | None]] = queue.Queue()

    def _reader() -> None:
        assert proc.stdout is not None
        try:
            for line in proc.stdout:
                stripped = line.strip()
                if stripped.startswith("{") and stripped.endswith("}"):
                    q.put(("line", stripped))
                    return
            q.put(("eof", None))
        except (OSError, ValueError) as exc:
            q.put(("err", str(exc)))

    thread = threading.Thread(target=_reader, daemon=True)
    thread.start()

    try:
        kind, payload = q.get(timeout=timeout)
    except queue.Empty as exc:
        stderr_out = ""
        if proc.stderr is not None and proc.poll() is not None:
            stderr_out = proc.stderr.read()
        raise E2EAuthEnvironmentError(
            f"{label} 在 {timeout:.1f}s 内未就绪{f': {stderr_out.strip()}' if stderr_out else ''}"
        ) from exc

    if kind == "err":
        raise E2EAuthEnvironmentError(f"{label} 启动消息读取失败")
    if kind != "line" or not payload:
        stderr_out = proc.stderr.read() if proc.stderr is not None else ""
        raise E2EAuthEnvironmentError(
            f"{label} 提前退出 (code={proc.poll()}): {stderr_out.strip()}"
        )
    try:
        return json.loads(payload)
    except json.JSONDecodeError as exc:
        raise E2EAuthEnvironmentError(
            f"{label} 输出非合法 JSON ({payload}): {exc}"
        ) from exc


class AuthEnvironmentManager:
    """管理 E2E 隔离鉴权生命周期（AVD 快照 / 本地仿真服务 / 自动判定）。"""

    def __init__(
        self,
        mode: str = "auto",
        driver: Any = None,
        repo_root: Path | None = None,
        snapshot_name: str = DEFAULT_SNAPSHOT_NAME,
        avd_name: str | None = None,
        host_name: str = DEFAULT_SIM_HOST_NAME,
        startup_timeout: float = 20.0,
    ) -> None:
        if mode not in {"auto", "snapshot", "local-sim"}:
            raise ValueError(f"不支持的鉴权模式: {mode!r}（仅允许 auto / snapshot / local-sim）")
        self.mode = mode
        self.driver = driver
        self.repo_root = (repo_root or resolve_repo_root()).resolve()
        self.snapshot_name = snapshot_name
        self.avd_name = avd_name
        self.host_name = host_name
        self.startup_timeout = float(startup_timeout)

        self.endpoint: IsolatedAuthEndpoint | None = None
        self._fixed_server_proc: subprocess.Popen[str] | None = None
        self._sim_host_proc: subprocess.Popen[str] | None = None
        self._emulator_proc: Any = None
        self._reversed_port: int | None = None

    def __enter__(self) -> IsolatedAuthEndpoint:
        return self.start()

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        self.close()

    def _has_online_device(self) -> bool:
        """检查当前驱动对应设备是否在线。"""
        if self.driver is None or not hasattr(self.driver, "list_connected_devices"):
            return False
        try:
            devices = self.driver.list_connected_devices()
        except (E2EDeviceError, OSError, subprocess.SubprocessError):
            _LOGGER.debug("设备探测失败，当前快照不可用", exc_info=True)
            return False
        serial = getattr(self.driver, "serial", None)
        if serial:
            return serial in devices
        return len(devices) > 0

    def _has_avd_snapshot(self) -> bool:
        """探测当前在线模拟器是否具备目标黄金快照。"""
        if self.driver is None or not hasattr(self.driver, "emu_command"):
            return False
        try:
            listing = self.driver.emu_command("avd", "snapshot", "list", timeout=8.0)
        except (E2EDeviceError, OSError, subprocess.SubprocessError):
            _LOGGER.debug("设备探测失败，当前快照不可用", exc_info=True)
            return False
        for line in listing.splitlines():
            tokens = line.strip().split()
            if self.snapshot_name in tokens:
                return True
        return False

    def _cold_start_avd_snapshot(self) -> None:
        """当尚无在线模拟器且显式配置 `avd_name` 时，无头冷启 AVD 快照。"""
        if (
            self.driver is None
            or not self.avd_name
            or not hasattr(self.driver, "start_emulator_snapshot")
        ):
            raise E2EAuthEnvironmentError("未配置可冷启的 AVD 或驱动不支持快照冷启")
        try:
            self._emulator_proc = self.driver.start_emulator_snapshot(
                self.avd_name,
                self.snapshot_name,
                timeout=max(self.startup_timeout, 60.0),
            )
        except E2EDeviceError as exc:
            self._emulator_proc = None
            raise E2EAuthEnvironmentError(
                f"冷启 AVD 快照 {self.avd_name!r}/{self.snapshot_name!r} 失败: {exc}"
            ) from exc

    def _load_avd_snapshot(self) -> None:
        """请求运行中模拟器回滚加载黄金快照，确保只读免密起始状态。"""
        if self.driver is None or not hasattr(self.driver, "emu_command"):
            raise E2EAuthEnvironmentError("snapshot 模式要求传入有效的设备驱动实例")
        if not self._has_avd_snapshot():
            raise E2EAuthEnvironmentError(
                f"当前模拟器不存在黄金快照 {self.snapshot_name!r}，请先登录建快照或改用 local-sim 模式"
            )
        try:
            self.driver.emu_command(
                "avd", "snapshot", "load", self.snapshot_name, timeout=max(self.startup_timeout, 25.0)
            )
            if hasattr(self.driver, "wait_for_device"):
                self.driver.wait_for_device(timeout=max(self.startup_timeout, 30.0))
        except E2EDeviceError as exc:
            raise E2EAuthEnvironmentError(f"加载黄金快照 {self.snapshot_name!r} 失败: {exc}") from exc

    def _start_local_sim(self) -> IsolatedAuthEndpoint:
        """启动固定服务与仿真 Host，并在设备在线时建立反向映射。"""
        node = _resolve_node_binary(self.repo_root)
        server = self.repo_root / "tools/remote-server/fixed-server.mjs"
        host = self.repo_root / "tools/e2e/core/sim_remote_host.mjs"
        for script in (server, host):
            if not script.is_file():
                # 缺少脚本时拒绝启动不完整的鉴权环境。
                raise E2EAuthEnvironmentError(f"缺少启动脚本：{script}")
        fallback = _discover_fallback_node_modules(self.repo_root)
        env = os.environ.copy()
        if fallback:
            env["OAI_NODE_FALLBACK_MODULES"] = os.pathsep.join(str(path) for path in fallback)
        origin, account, password = self._start_fixed_server(node, server, env, bool(fallback))
        self._reverse_local_port(origin)
        host_cmd = [
            node, "--experimental-vm-modules", str(host), "--origin", origin,
            "--account", account, "--password", password, "--host-name", self.host_name,
        ]
        self._sim_host_proc = self._spawn_node(host_cmd, env)
        host_info = _read_first_json_line(self._sim_host_proc, timeout=self.startup_timeout, label=host.name)
        if host_info.get("status") != "READY":
            # 启动失败只回报状态，避免把仿真凭据写入报告。
            raise E2EAuthEnvironmentError("sim_remote_host.mjs 未进入 READY 状态")
        self.endpoint = IsolatedAuthEndpoint(
            mode="local-sim", origin=origin, fixture_account=account, fixture_token=password,
            host_name=str(host_info.get("hostName") or self.host_name), host_id=str(host_info.get("hostId") or ""),
        )
        return self.endpoint

    def _spawn_node(self, command: list[str], env: dict[str, str]) -> subprocess.Popen[str]:
        return subprocess.Popen(
            command, cwd=self.repo_root, stdin=subprocess.PIPE,
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, env=env,
        )

    def _start_fixed_server(
        self, node: str, script: Path, env: dict[str, str], use_fallback: bool,
    ) -> tuple[str, str, str]:
        command = [node, "--experimental-vm-modules"]
        if use_fallback and not (script.parent / "node_modules").is_dir():
            command.extend(["--import", _build_esm_fallback_import_arg()])
        self._fixed_server_proc = self._spawn_node([*command, str(script)], env)
        info = _read_first_json_line(self._fixed_server_proc, timeout=self.startup_timeout, label=script.name)
        origin = str(info.get("origin") or "").rstrip("/")
        account = str(info.get("account") or "")
        password = str(info.get("password") or "")
        if not origin or not account or not password:
            # 禁止打印可能包含令牌的返回体。
            raise E2EAuthEnvironmentError("fixed-server.mjs 返回的地址或账号信息不完整")
        return origin, account, password

    def _reverse_local_port(self, origin: str) -> None:
        port = urllib.parse.urlparse(origin).port
        if port is None:
            # 仿真服务器必须提供显式回环端口。
            raise E2EAuthEnvironmentError("无法从仿真服务地址解析端口")
        if self.driver is None or not hasattr(self.driver, "reverse_tcp"):
            return
        try:
            if self.driver.list_connected_devices():
                self.driver.reverse_tcp(port, port)
                self._reversed_port = port
        except (E2EDeviceError, OSError) as error:
            # 反向映射失败需报告设备操作失败并回滚已启动的服务。
            raise E2EAuthEnvironmentError(f"建立 adb reverse 隧道失败: {error}") from error

    def _try_auto_snapshot(self) -> bool:
        """自动模式优先使用可用快照，捕获可以回退的快照启动错误。"""
        online = self._has_online_device()
        try:
            if online and self._has_avd_snapshot():
                self._load_avd_snapshot()
            elif not online and self.avd_name and hasattr(self.driver, "start_emulator_snapshot"):
                self._cold_start_avd_snapshot()
            else:
                return False
        except E2EAuthEnvironmentError as exc:
            _LOGGER.debug("快照不可用，回退到本地仿真：%s", exc)
            return False
        return True

    def _start_local_sim_with_rollback(self) -> IsolatedAuthEndpoint:
        try:
            return self._start_local_sim()
        except (OSError, RuntimeError, subprocess.SubprocessError, ValueError) as start_exc:
            try:
                self.close()
            except (OSError, RuntimeError, subprocess.SubprocessError) as cleanup_exc:
                start_exc.add_note(f"启动回滚失败：{cleanup_exc}")
            raise

    def start(self) -> IsolatedAuthEndpoint:
        """按既定模式启动并返回隔离认证端点信息。"""
        if self.endpoint is not None:
            return self.endpoint

        if self.mode == "snapshot":
            if self.driver is None:
                raise E2EAuthEnvironmentError("snapshot 模式要求传入有效的设备驱动实例")
            if not self._has_online_device() and self.avd_name:
                self._cold_start_avd_snapshot()
            else:
                self._load_avd_snapshot()
        elif self.mode != "auto" or not self._try_auto_snapshot():
            return self._start_local_sim_with_rollback()

        self.endpoint = IsolatedAuthEndpoint(
            mode="snapshot", origin="", fixture_account="", fixture_token="", host_name=self.host_name,
        )
        return self.endpoint

    @staticmethod
    def _wait_for_shutdown(proc: subprocess.Popen[str], timeout: float) -> None:
        """等待子进程退出，超时后逐级终止。"""
        if proc.poll() is not None:
            return
        try:
            proc.wait(timeout=timeout)
        except subprocess.TimeoutExpired:
            proc.terminate()
            try:
                proc.wait(timeout=2.0)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=2.0)

    @staticmethod
    def _shutdown_process(proc: subprocess.Popen[str], timeout: float = 5.0) -> None:
        """通过关闭 stdin 通知子进程安全退出，超时后再温和终止。"""
        with ExitStack() as cleanup:
            for stream in (proc.stdout, proc.stderr):
                if stream is not None:
                    cleanup.callback(stream.close)
            cleanup.callback(AuthEnvironmentManager._wait_for_shutdown, proc, timeout)
            try:
                if proc.stdin is not None and not proc.stdin.closed:
                    proc.stdin.close()
            except BrokenPipeError:
                _LOGGER.debug("子进程已关闭输入管道，继续等待退出", exc_info=True)

    def close(self) -> None:
        """安全关闭全部子进程、移除端口映射，并关闭由本管理器冷启的模拟器。"""
        self.endpoint = None

        def release(name: str, cleanup: Callable[[Any], None]) -> None:
            resource = getattr(self, name)
            if resource is not None:
                cleanup(resource)
                setattr(self, name, None)

        # 即使某个清理操作失败，也要尝试释放其余资源，并保留失败的句柄供重试。
        with ExitStack() as cleanup:
            if self._emulator_proc is not None:
                cleanup.callback(release, "_emulator_proc", self.driver.stop_emulator)
            cleanup.callback(release, "_fixed_server_proc", self._shutdown_process)
            cleanup.callback(release, "_sim_host_proc", self._shutdown_process)
            if self._reversed_port is not None:
                cleanup.callback(release, "_reversed_port", self.driver.remove_reverse_tcp)
