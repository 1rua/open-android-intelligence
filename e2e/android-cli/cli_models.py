"""历史 Android CLI 运行结果与诊断工单。"""

from __future__ import annotations

import dataclasses
import enum
from pathlib import Path
from typing import Any, Dict, List, Optional

PROJECT_ROOT = Path(__file__).resolve().parents[2]

class E2EStage(str, enum.Enum):
    STAGE_1_PLUGIN_INSTALL = "STAGE_1_PLUGIN_INSTALL"
    STAGE_2_ACCOUNT_PROVISION = "STAGE_2_ACCOUNT_PROVISION"
    STAGE_3_PAIRING_HANDSHAKE = "STAGE_3_PAIRING_HANDSHAKE"
    STAGE_4_BIDIRECTIONAL_MSG = "STAGE_4_BIDIRECTIONAL_MSG"


class AgentRole(str, enum.Enum):
    RUNNER = "Agent-Runner"          # 测试执行 Agent
    DIAGNOSTIC = "Agent-Diag"        # 问题诊断 Agent
    FIX = "Agent-Fix"                # 代码修复 Agent
    VERIFICATION = "Agent-Verify"    # 回归验证 Agent


class TestStatus(str, enum.Enum):
    __test__ = False
    PENDING = "PENDING"
    RUNNING = "RUNNING"
    PASSED = "PASSED"
    FAILED = "FAILED"
    SKIPPED = "SKIPPED"


class WorktreePriority(int, enum.Enum):
    """合并拓扑优先级（数字越小优先级越高，最先合并，符合规范第 6.3 节）"""
    CONTRACT = 1     # 契约层 (gateway-contract/)
    GATEWAY = 2      # 网关适配层 (hermes-gateway-plugin 与 openclaw-plugin-pin.json)
    CLIENT = 3       # 客户端与内核 (apps/android/)
    TESTS = 4        # 测试资产与自动化套件 (apps/android/journeys/, e2e/)


def module_to_priority(module: str) -> int:
    """根据缺陷所属模块判定其依赖分层拓扑合并优先级"""
    m = module.lower()
    if "journey" in m or "test" in m or "e2e" in m:
        return WorktreePriority.TESTS.value
    if "contract" in m or "schema" in m:
        return WorktreePriority.CONTRACT.value
    if "integration" in m or "hermes" in m or "openclaw" in m or ("gateway" in m and "client" not in m):
        return WorktreePriority.GATEWAY.value
    if "app" in m or "android" in m or "client" in m or "kernel" in m:
        return WorktreePriority.CLIENT.value
    return WorktreePriority.TESTS.value


@dataclasses.dataclass
class DiagnosticTicket:
    """标准化缺陷工单模型"""
    ticket_id: str
    stage: E2EStage
    severity: str  # P0, P1, P2
    error_summary: str
    root_cause_module: str
    evidence_paths: List[str]
    suggested_fix: str
    assigned_agent: str
    priority: int = 4  # 拓扑优先级: 1=契约, 2=网关, 3=客户端, 4=测试
    worktree_path: Optional[str] = None
    branch_name: Optional[str] = None
    resolution_status: str = "OPEN"  # OPEN, IN_PROGRESS, RESOLVED, VERIFIED, CONFLICT

    def __post_init__(self):
        if self.priority == 4 and self.root_cause_module:
            self.priority = module_to_priority(self.root_cause_module)


@dataclasses.dataclass
class StageResult:
    """阶段执行结果"""
    stage: E2EStage
    name: str
    status: TestStatus
    duration_seconds: float
    details: Dict[str, Any]
    commands_executed: List[str]
    metrics: Dict[str, Any]
    ticket: Optional[DiagnosticTicket] = None
