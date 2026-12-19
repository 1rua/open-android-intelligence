"""按工单隔离修复和复验，保留各阶段工作树供用户复核。"""

from __future__ import annotations

import dataclasses
import json
import os
import re
import subprocess
import tempfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from typing import List, Optional, Tuple

from cli_device import CommandRunner
from cli_models import PROJECT_ROOT, AgentRole, DiagnosticTicket, E2EStage


class MultiAgentWorktreeManager:
    """管理多 Git Worktree 并行修复工作区，支持拓扑分层合并"""
    def __init__(self, runner: Optional[CommandRunner] = None, root_dir: Path = PROJECT_ROOT, mock_mode: bool = False):
        self.root_dir = root_dir
        self.runner = runner if (runner and runner.cwd == root_dir) else CommandRunner(cwd=root_dir)
        self.mock_mode = mock_mode
        self.agent_command = json.loads(os.environ.get("OAI_FIX_AGENT_ARGV", '["codex", "exec", "--full-auto", "-"]'))
        self.regression_command = json.loads(os.environ.get("OAI_REGRESSION_ARGV", '["tools/run-node24", "npm", "test"]'))
        if not all(isinstance(v, list) and v and all(isinstance(a, str) for a in v)
                   for v in (self.agent_command, self.regression_command)):
            raise ValueError("Worker and regression commands must be nonempty JSON argv arrays")
        self.worktree_base = root_dir / ".worktrees"
        self.worktree_base.mkdir(parents=True, exist_ok=True)

    def allocate_worktree(self, ticket: DiagnosticTicket) -> Tuple[Path, str]:
        """为特定工单在 .worktrees/ 下分配独立的 Git 工作区与分支"""
        if not re.fullmatch(r"[A-Za-z0-9_-]{1,80}",ticket.ticket_id): raise ValueError("TICKET_ID_INVALID")
        clean_id = ticket.ticket_id.lower().replace("-", "_")
        branch_name = f"fix/e2e_{clean_id}"
        target_dir = self.worktree_base / f"e2e-fix-{clean_id}"

        if self.mock_mode:
            target_dir.mkdir(parents=True, exist_ok=True)
            ticket.worktree_path = str(target_dir.relative_to(self.root_dir))
            ticket.branch_name = branch_name
            ticket.resolution_status = "IN_PROGRESS"
            return target_dir, branch_name

        if target_dir.exists():
            raise RuntimeError("WORKTREE_ALREADY_EXISTS: previous work is retained")
        rc, status, _ = self.runner.run(["git","status","--porcelain"])
        if rc != 0 or status.strip():
            raise RuntimeError("MAIN_WORKTREE_NOT_CLEAN")
        rc, head, _ = self.runner.run(["git","rev-parse","HEAD"])
        if rc != 0 or not re.fullmatch(r"[0-9a-f]{40,64}",head.strip()):
            raise RuntimeError("MAIN_HEAD_UNAVAILABLE")
        rc, _, err = self.runner.run(["git","worktree","add","-b",branch_name,str(target_dir),head.strip()])
        if rc != 0:
            raise RuntimeError("WORKTREE_ALLOCATION_FAILED: "+err[:300])

        ticket.worktree_path = str(target_dir.relative_to(self.root_dir))
        ticket.branch_name = branch_name
        ticket.resolution_status = "IN_PROGRESS"
        return target_dir, branch_name

    def commit_fix(
        self,
        worktree_dir: Path,
        commit_msg: str,
        patch_content: Optional[str] = None,
        patch_rel_path: str = "artifacts/fixes/patch.md",
    ) -> bool:
        """在工作区内落地修复补丁并提交（中文 commit message）"""
        if self.mock_mode:
            return True
        # 修复必须包含实际源码，不能用说明文件代替。
        runner = CommandRunner(cwd=worktree_dir)
        if patch_content:
            if not patch_content.startswith("diff --git "):
                return False
            trash = self.worktree_base / "trash"
            trash.mkdir(parents=True, exist_ok=True)
            patch_file = Path(tempfile.mkdtemp(prefix="worker-", dir=trash)) / "worker.patch"
            patch_file.write_text(patch_content, encoding="utf-8")
            if runner.run(["git", "apply", str(patch_file)])[0] != 0:
                return False
        rc, status, _ = runner.run(["git", "status", "--porcelain"])
        changed = [line[3:] for line in status.splitlines() if len(line) > 3]
        if rc != 0 or not changed or all(path.startswith(("artifacts/", "docs/")) or Path(path).suffix in {".md",".log"} for path in changed):
            return False
        if not self.verify(worktree_dir):
            return False
        if runner.run(["git", "add", "-A"])[0] != 0:
            return False
        return runner.run(["git", "commit", "-m", commit_msg])[0] == 0

    def verify(self, worktree_dir: Path) -> bool:
        runner = CommandRunner(cwd=worktree_dir)
        rc, out, err = runner.run(self.regression_command, timeout=1800)
        log_dir = self.root_dir / "artifacts" / "e2e" / "worker-regressions"
        log_dir.mkdir(parents=True, exist_ok=True)
        (log_dir / f"{worktree_dir.name}.log").write_text(out + "\n" + err, encoding="utf-8")
        return rc == 0

    def fix_ticket(self, ticket: DiagnosticTicket, worktree_dir: Path) -> bool:
        if self.mock_mode:
            return True
        prompt = ("Repair this defect in the checked out repository. Implement the actual source change, "
                  "add meaningful regression coverage, and run the relevant tests. Do not commit or merge. "
                  "Do not mark a defect fixed by writing an evidence note.\n" + json.dumps(dataclasses.asdict(ticket), default=str))
        try:
            result = subprocess.run(self.agent_command, input=prompt, text=True, capture_output=True,
                                    cwd=worktree_dir, env=self.runner.env, timeout=1800)
        except (OSError, subprocess.TimeoutExpired):
            ticket.resolution_status = "WORKER_FAILED"
            return False
        worker_log = self.root_dir / "artifacts" / "e2e" / "worker-regressions" / f"{worktree_dir.name}-worker.log"
        worker_log.parent.mkdir(parents=True, exist_ok=True)
        worker_log.write_text(result.stdout + "\n" + result.stderr, encoding="utf-8")
        ticket.evidence_paths.append(str(worker_log))
        success = result.returncode == 0 and self.commit_fix(worktree_dir, f"修复: {ticket.ticket_id} {ticket.error_summary}")
        ticket.resolution_status = "RESOLVED" if success else "REGRESSION_FAILED"
        return success


    def _integrate(self, ticket: DiagnosticTicket, worktree: Path, target: str) -> str:
        clean_id = ticket.ticket_id.lower().replace("-", "_")
        expected = self.worktree_base / f"e2e-fix-{clean_id}"
        if worktree.resolve() != expected.resolve() or ticket.branch_name != f"fix/e2e_{clean_id}":
            return "WORKTREE_IDENTITY_INVALID"
        rc, status, _ = self.runner.run(["git", "status", "--porcelain"])
        if rc or status.strip():
            return "MAIN_WORKTREE_NOT_CLEAN"
        runner = CommandRunner(cwd=worktree)
        rc, status, _ = runner.run(["git", "status", "--porcelain"])
        if rc or status.strip():
            return "WORKTREE_NOT_CLEAN"
        if runner.run(["git", "rebase", target])[0]:
            runner.run(["git", "rebase", "--abort"])
            return "CONFLICT"
        if not self.verify(worktree):
            return "REGRESSION_FAILED"
        return self._merge_verified(ticket)

    def _merge_verified(self, ticket: DiagnosticTicket) -> str:
        rc, _, _ = self.runner.run(["git", "merge", "--no-ff", "-m",
            f"合并: 解决工单 {ticket.ticket_id}", ticket.branch_name])
        if rc:
            self.runner.run(["git", "merge", "--abort"])
            return "CONFLICT"
        if self.verify(self.root_dir):
            return "VERIFIED"
        reverted = self.runner.run(["git", "revert", "--no-edit", "-m", "1", "HEAD"])[0] == 0
        return "REGRESSION_FAILED" if reverted else "REVERT_FAILED"

    def merge_in_topological_order(self, tickets: List[DiagnosticTicket]) -> List[DiagnosticTicket]:
        """按照架构拓扑顺序（契约层 ➔ 网关适配层 ➔ 客户端内核 ➔ 测试资产）串行安全合并各 Worktree 分支"""
        # 按 priority 升序排序 (1 -> 2 -> 3 -> 4)
        sorted_tickets = sorted(tickets, key=lambda t: t.priority)

        # 确定目标主干分支
        rc_b, cur_branch, _ = self.runner.run(["git","symbolic-ref","--short","HEAD"])
        if not self.mock_mode and (rc_b != 0 or self.runner.run(["git","check-ref-format","--branch",cur_branch.strip()])[0] != 0):
            raise RuntimeError("TARGET_BRANCH_UNAVAILABLE")
        target_branch = cur_branch.strip()

        for ticket in sorted_tickets:
            if not ticket.branch_name or not ticket.worktree_path:
                continue
            if not self.mock_mode and ticket.resolution_status != "RESOLVED":
                continue
            worktree = self.root_dir / ticket.worktree_path
            if self.mock_mode:
                if worktree.exists():
                    trash = self.worktree_base / "trash"
                    trash.mkdir(parents=True, exist_ok=True)
                    worktree.rename(Path(tempfile.mkdtemp(prefix="mock-", dir=trash)) / worktree.name)
                ticket.resolution_status = "VERIFIED"
            else:
                ticket.resolution_status = self._integrate(ticket, worktree, target_branch)
        return sorted_tickets


def demo_tickets() -> list[DiagnosticTicket]:
    cases = [
        (E2EStage.STAGE_1_PLUGIN_INSTALL, "P0", "修复协议契约 negotiate 响应字段校验", "gateway-contract/schemas", "补充 limits 字段严格校验"),
        (E2EStage.STAGE_2_ACCOUNT_PROVISION, "P1", "网关适配器账号沙箱权限与连接池安全", "hermes-gateway-plugin", "确保 0700 权限与独立连接"),
        (E2EStage.STAGE_3_PAIRING_HANDSHAKE, "P0", "Android 客户端登录握手超时与重试退避", "apps/android/gateway-client", "状态机增加重连退避"),
        (E2EStage.STAGE_4_BIDIRECTIONAL_MSG, "P2", "更新 E2E-01 端到端测试用例断言清单", "apps/android/journeys", "更新 test_plan_manifest.json"),
    ]
    return [
        DiagnosticTicket(f"TICKET-DEMO-{i:03d}", stage, severity, summary, module, [], fix, AgentRole.FIX.value)
        for i, (stage, severity, summary, module, fix) in enumerate(cases, 1)
    ]


class RepairFlow:
    def run_multi_agent_worktree_repair_flow(
        self,
        tickets: Optional[List[DiagnosticTicket]] = None,
    ) -> List[DiagnosticTicket]:
        """多 Agent 调度执行：分配多独立 Worktree -> 并行代码修复 -> 拓扑分层有序合并"""
        tickets = tickets or demo_tickets()
        self.log(AgentRole.DIAGNOSTIC, f"总共捕获 {len(tickets)} 个缺陷，准备派发至多 Worktree 并行修复队列")

        # 1. 并行分配 Worktrees
        allocated: List[Tuple[DiagnosticTicket, Path, str]] = []
        for t in tickets:
            self.log(AgentRole.FIX, f"为工单 {t.ticket_id} (模块: {t.root_cause_module}, 优先级: P{t.priority}) 申请独立 Worktree...")
            try: wt_dir, branch = self.worktree_mgr.allocate_worktree(t)
            except (OSError, RuntimeError, ValueError, subprocess.SubprocessError) as error:
                t.resolution_status="ALLOCATION_FAILED"
                self.log(AgentRole.FIX,f"工单 {t.ticket_id} 分配失败: {error}")
                continue
            allocated.append((t, wt_dir, branch))
            self.log(AgentRole.FIX, f"工单 {t.ticket_id} 已在独立分支 {branch} 就绪 (路径: {wt_dir})")

        # 每个工单在独立目录执行修复。
        with ThreadPoolExecutor(max_workers=min(4, max(1, len(allocated)))) as workers:
            futures = [(t, workers.submit(self.worktree_mgr.fix_ticket, t, wt_dir)) for t, wt_dir, _ in allocated]
            for t, future in futures:
                try:
                    fixed = future.result()
                except (OSError, RuntimeError, ValueError, subprocess.SubprocessError) as error:
                    fixed = False
                    t.resolution_status = "WORKER_FAILED"
                    self.log(AgentRole.FIX, f"工单 {t.ticket_id} 工作进程失败: {type(error).__name__}")
                self.log(AgentRole.FIX, f"工单 {t.ticket_id}: {'RESOLVED' if fixed else t.resolution_status}")

        # 3. 按照依赖拓扑顺序（契约 -> 网关 -> 客户端 -> 测试）串行合并
        self.log(AgentRole.VERIFICATION, "Verify Agent 启动依赖分层拓扑合并流水线 (契约 ➔ 网关 ➔ 客户端 ➔ 测试)...")
        results = self.worktree_mgr.merge_in_topological_order(tickets)

        for t in results:
            self.log(AgentRole.VERIFICATION, f"工单 {t.ticket_id} 拓扑合并结果: {t.resolution_status}")

        self.tickets.extend(results)
        return results

    # 兼容原接口签名
    def demonstrate_multi_agent_worktree_flow(self, ticket: DiagnosticTicket) -> bool:
        """单工单演练接口兼容封装"""
        res = self.run_multi_agent_worktree_repair_flow([ticket])
        return len(res) > 0 and res[0].resolution_status == "VERIFIED"
