#!/usr/bin/env python3
"""历史 Android CLI 验证入口，保留网关契约、配对、回执与隔离修复场景。"""

from __future__ import annotations

import argparse
import datetime
import json
import logging
import os
import re
import socket
import sys
import time
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

from cli_device import AndroidCliBridge, CommandRunner
from cli_gateway import GatewayStages
from cli_models import (
    PROJECT_ROOT,
    AgentRole,
    DiagnosticTicket,
    E2EStage,
    StageResult,
    TestStatus,
    WorktreePriority,
    module_to_priority,
)
from cli_receipts import send_and_verify
from cli_repair import MultiAgentWorktreeManager, RepairFlow
from cli_report import RunReport

__all__ = [
    "AgentRole", "AndroidCliBridge", "CommandRunner", "DiagnosticTicket", "E2EOrchestrator",
    "E2EStage", "MultiAgentWorktreeManager", "StageResult", "TestStatus", "WorktreePriority",
    "detect_gateway_port", "is_port_listening", "module_to_priority",
]

DEFAULT_STORAGE_ROOT = Path.home() / ".hermes" / "open_android_intelligence_storage"


def is_port_listening(port: int, host: str = "127.0.0.1", timeout: float = 0.3) -> bool:
    """检查指定 IP 与端口是否处于活跃监听状态"""
    try:
        with socket.create_connection((host, port), timeout=timeout):
            return True
    except OSError:
        logging.getLogger(__name__).debug("网关端口 %s 不可达", port)
        return False


def detect_gateway_port(
    explicit_port: Optional[int] = None,
    candidate_ports: Optional[List[int]] = None,
    host: str = "127.0.0.1",
) -> Tuple[int, bool]:
    """
    动态检测当前运行的 Hermes Gateway 端口。
    优先级：
    1. 显式指定的 explicit_port
    2. 环境变量 OPEN_ANDROID_GATEWAY_PORT（若处于监听状态）
    3. 候选端口探针：11451 (Hermes 常用端口), 8045 (Gateway v2 默认端口)
    4. 若均未在监听（如离线模拟演练模式），优先回退至环境变量或 8045
    返回: (port, is_active)
    """
    if explicit_port and explicit_port > 0:
        return explicit_port, is_port_listening(explicit_port, host)

    env_port_str = os.environ.get("OPEN_ANDROID_GATEWAY_PORT")
    env_port = int(env_port_str) if (env_port_str and env_port_str.isdigit()) else None

    if env_port and is_port_listening(env_port, host):
        return env_port, True

    candidates = list(candidate_ports or [11451, 8045])
    if env_port and env_port not in candidates:
        candidates = [env_port] + candidates

    for p in candidates:
        if is_port_listening(p, host):
            return p, True

    default_port = env_port or 8045
    return default_port, False


class E2EOrchestrator(GatewayStages, RepairFlow, RunReport):
    """端到端测试与多 Agent 协同主调度器"""
    def __init__(
        self,
        batch_id: Optional[str] = None,
        dry_run: bool = False,
        storage_root: Path = DEFAULT_STORAGE_ROOT,
        port: Optional[int] = None,
        gateway_url: Optional[str] = None,
    ):
        self.batch_id = batch_id or datetime.datetime.now().strftime("%Y%m%d_%H%M%S")
        self.dry_run = dry_run
        self.storage_root = storage_root
        self.port = port
        self.gateway_url = gateway_url
        self.runner = CommandRunner()
        # 严格隔离存储目录环境变量
        self.runner.env["HERMES_STORAGE_ROOT"] = str(self.storage_root)

        self.android_cli = AndroidCliBridge(self.runner)
        self.worktree_mgr = MultiAgentWorktreeManager(self.runner, root_dir=PROJECT_ROOT, mock_mode=self.dry_run)

        self.run_artifacts_dir = PROJECT_ROOT / "artifacts" / "test-runs" / self.batch_id
        self.screenshots_dir = self.run_artifacts_dir / "screenshots"
        self.logs_dir = self.run_artifacts_dir / "logs"
        self.results_dir = self.run_artifacts_dir / "results"

        for d in (self.screenshots_dir, self.logs_dir, self.results_dir):
            d.mkdir(parents=True, exist_ok=True)

        self.stage_results: List[StageResult] = []
        self.tickets: List[DiagnosticTicket] = []

    def log(self, agent: AgentRole, message: str):
        ts = datetime.datetime.now().strftime("%H:%M:%S")
        print(f"[{ts}] [{agent.value}] {message}")

    def record_stage(self, stage, name, started, commands, metrics, details, ticket):
        if ticket is not None:
            self.tickets.append(ticket)
        result = StageResult(
            stage=stage, name=name, status=TestStatus.FAILED if ticket else TestStatus.PASSED,
            duration_seconds=round(time.time() - started, 2), details=details,
            commands_executed=commands, metrics=metrics, ticket=ticket,
        )
        self.stage_results.append(result)
        self.log(AgentRole.RUNNER, f"{name}结束，状态 {result.status.value}，耗时 {result.duration_seconds} 秒")
        return result

    def _target(self, gateway_url, port):
        active_port, listening = detect_gateway_port(explicit_port=port or self.port, candidate_ports=[11451, 8045])
        resolved = gateway_url or self.gateway_url or f"http://127.0.0.1:{active_port}"
        match = re.search(r":(\d+)(?:/|$)", resolved)
        return resolved, int(match.group(1)) if match else active_port, listening

    def _fill_login(self, layout, values):
        fields = self.android_cli.find_nodes_by_class(layout, "android.widget.EditText")
        if len(fields) >= 3:
            targets = fields[:3]
            offset = 0
        else:
            targets = []
            for labels in (("网关地址",), ("用户名", "账号"), ("密码",)):
                matches = []
                for label in labels:
                    matches = self.android_cli.find_nodes_by_text(layout, label)
                    if matches:
                        break
                targets.append(matches[0] if matches else None)
            offset = 115
        for field, value in zip(targets, values):
            center = self.android_cli.get_node_center(field) if field else None
            if center:
                self.android_cli.clear_and_input(center[0], center[1] + offset, value)
        self.android_cli.hide_keyboard()
        updated = self.android_cli.get_layout(no_idle=True)
        buttons = self.android_cli.find_nodes_by_text(updated, "连接至网关") or self.android_cli.find_nodes_by_text(updated, "登录")
        center = self.android_cli.get_node_center(buttons[0]) if buttons else None
        if center:
            self.android_cli.tap(*center)

    def _pair(self, port, values, start, commands, metrics):
        for candidate in dict.fromkeys([port, 11451, 8045]):
            reverse = f"adb reverse tcp:{candidate} tcp:{candidate}"
            self.runner.run(reverse)
            commands.append(reverse)
        # 只启动应用，保留用户已有设置和登录数据。
        launch = "adb shell am start -n com.openandroidintelligence.mobile/.MainActivity"
        self.runner.run(launch)
        commands.append(launch)
        time.sleep(2.5)
        layout = self.android_cli.get_layout(no_idle=True)
        metrics["layoutNodeCount"] = len(layout)
        self.android_cli.capture_screen(self.screenshots_dir / "stage_3_before_login.png")
        self._fill_login(layout, values)
        time.sleep(3.0)
        after = self.android_cli.get_layout(no_idle=True)
        self.android_cli.capture_screen(self.screenshots_dir / "stage_3_after_login.png")
        composer = self.android_cli.find_nodes_by_text(after, "输入消息") or self.android_cli.find_nodes_by_text(after, "命令")
        session = any(e.get("type") == "session.ready" and e.get("accountId") and e.get("deviceId")
                      and e.get("sessionId") and e.get("at", 0) >= int(start * 1000) for e in self.protocol_evidence())
        passed = bool(session and composer and after)
        metrics.update(handshakeLatencyMs=round((time.time() - start) * 1000, 2),
                       layoutElementsMatched=len(after), workbenchReached=passed)
        return passed

    def run_stage_3(
        self,
        gateway_url: Optional[str] = None,
        username: str = "e2e_tester",
        password: str = "GatewaySecretPass2026!",
        port: Optional[int] = None,
    ) -> StageResult:
        stage = E2EStage.STAGE_3_PAIRING_HANDSHAKE
        resolved_url, active_port, is_active = self._target(gateway_url, port)
        self.log(AgentRole.RUNNER, "开始验证手机启动与配对握手")
        start_t = time.time()
        cmds = []
        metrics = {"gatewayPort": active_port, "portListening": is_active}
        if self.dry_run:
            metrics.update(simulated=True, handshakeLatencyMs=None, layoutElementsMatched=None, workbenchReached=True)
            passed = True
        elif not self.android_cli.is_device_connected():
            metrics["error"] = "NO_DEVICE_CONNECTED"
            passed = False
        else:
            passed = self._pair(active_port, (resolved_url, username, password), start_t, cmds, metrics)
        ticket = None
        if not passed:
            self.log(AgentRole.DIAGNOSTIC, "⚠ 阶段 3 配对握手异常，生成工单...")
            ticket = DiagnosticTicket(
                ticket_id=f"TICKET-{self.batch_id}-S3",
                stage=stage,
                severity="P0",
                error_summary="Android CLI 无法完成表单注入或握手跃迁超时",
                root_cause_module="apps/android/gateway-client",
                evidence_paths=[str(self.screenshots_dir / "stage_3_after_login.png")],
                suggested_fix="检查 GatewayLoginScreen 状态机、网络连通性与 ADB 端口映射",
                assigned_agent=AgentRole.FIX.value,
                priority=WorktreePriority.CLIENT.value,
            )
        return self.record_stage(stage, "手机 App 启动与配对握手", start_t, cmds, metrics,
                                 {"gatewayUrl": resolved_url, "port": active_port, "username": username}, ticket)

    def protocol_evidence(self) -> List[Dict[str, Any]]:
        rc, stdout, _ = self.runner.run(["adb", "logcat", "-d", "-v", "raw", "OaiE2E:D", "*:S"], timeout=10)
        if rc != 0:
            return []
        events = []
        for line in stdout.splitlines():
            try:
                event = json.loads(line[line.index("{"):])
                if isinstance(event, dict) and isinstance(event.get("at"), int):
                    events.append(event)
            except (ValueError, json.JSONDecodeError):
                continue
        return events

    def run_stage_4(self, message_text: str = "Hello Agent E2E Test") -> StageResult:
        stage = E2EStage.STAGE_4_BIDIRECTIONAL_MSG
        self.log(AgentRole.RUNNER, "开始验证消息发送、接收及界面渲染")
        start_t = time.time()
        if self.dry_run:
            metrics = dict(simulated=True, outboundAckLatencyMs=None, sseTimeToFirstTokenMs=None, messageDelivered=True)
        elif not self.android_cli.is_device_connected():
            metrics = {"messageDelivered": False, "error": "NO_DEVICE_CONNECTED"}
        else:
            metrics = send_and_verify(self.android_cli, self.protocol_evidence, message_text, start_t)
            self.android_cli.capture_screen(self.screenshots_dir / "stage_4_message_sent.png")
        passed = metrics["messageDelivered"]
        ticket = None
        if not passed:
            self.log(AgentRole.DIAGNOSTIC, "⚠ 阶段 4 消息收发异常，生成工单...")
            ticket = DiagnosticTicket(
                ticket_id=f"TICKET-{self.batch_id}-S4",
                stage=stage,
                severity="P1",
                error_summary="双向消息发送后未能完成界面渲染或上行 ACK 异常",
                root_cause_module="apps/android/gateway-client",
                evidence_paths=[str(self.screenshots_dir / "stage_4_message_sent.png")],
                suggested_fix="检查 ComposerBar 发送拦截与 SSE 长连接事件接收",
                assigned_agent=AgentRole.FIX.value,
                priority=WorktreePriority.CLIENT.value,
            )
        return self.record_stage(stage, "双向消息发送与接收", start_t, [], metrics, {}, ticket)


def main():
    parser = argparse.ArgumentParser(description="Open Android Intelligence 端到端测试与多 Agent 协同调度流水线")
    parser.add_argument("--dry-run", action="store_true", help="模拟测试流程（用于离线或无 Android 设备环境）")
    parser.add_argument("--run-all", action="store_true", help="执行完整全流程测试")
    parser.add_argument("--stage", choices=["1", "2", "3", "4"], help="单独执行某个阶段")
    parser.add_argument("--port", type=int, default=None, help="指定 Hermes 网关监听端口 (如 11451 或 8045)")
    parser.add_argument("--gateway-url", type=str, default=None, help="指定网关完整 URL (如 http://127.0.0.1:11451)")
    parser.add_argument("--worktree-demo", action="store_true", help="演练多 Agent 多 Worktree 并行修复与拓扑合并流程")

    args = parser.parse_args()

    # 如果既未显式传入 --run-all 且未单独指定 --stage，则默认 dry-run 保护
    is_dry = args.dry_run or (not args.run_all and not args.stage)
    orchestrator = E2EOrchestrator(
        dry_run=is_dry,
        port=args.port,
        gateway_url=args.gateway_url,
    )

    if args.worktree_demo:
        orchestrator.log(AgentRole.RUNNER, "=== 启动多 Agent 多 Worktree 并行修复与拓扑合并演练 ===")
        orchestrator.run_multi_agent_worktree_repair_flow()
        return

    stages = {
        "1": orchestrator.run_stage_1,
        "2": orchestrator.run_stage_2,
        "3": orchestrator.run_stage_3,
        "4": orchestrator.run_stage_4,
    }
    if args.stage:
        stages[args.stage]()
    else:
        for run in stages.values():
            run()
    orchestrator.generate_final_report()
    return int(any(result.status == TestStatus.FAILED for result in orchestrator.stage_results))


if __name__ == "__main__":
    sys.exit(main())
