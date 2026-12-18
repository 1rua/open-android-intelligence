"""历史网关的外部契约、账号存储与配对身份检查。"""

from __future__ import annotations

import re
import shlex
import sqlite3
import time

from cli_models import AgentRole, DiagnosticTicket, E2EStage, StageResult, WorktreePriority
from hermes_checkout import ensure_plugin_importable, hermes_account_cli


def matched_vectors(output: str) -> int:
    """两个独立宿主的向量都必须非空、全部通过并且数量相同。"""
    summaries = {
        host: (int(passed), int(total))
        for host, passed, total in re.findall(
            r"^(openclaw-typescript|hermes-python): (\d+)/(\d+) pass$", output, re.MULTILINE,
        )
    }
    if summaries.keys() != {"openclaw-typescript", "hermes-python"}:
        return 0
    if not all(passed == total and total > 0 for passed, total in summaries.values()):
        return 0
    if len(set(summaries.values())) != 1:
        return 0
    return summaries["openclaw-typescript"][1]


def account_metrics(root, username, password, batch_id) -> dict:
    ensure_plugin_importable()
    from open_android_intelligence_gateway.account_paths import account_paths
    from open_android_intelligence_gateway.adapter import AccountPasswordVerifier
    from open_android_intelligence_gateway.core import create_gateway_core
    from open_android_intelligence_gateway.credentials import hash_password, verify_password

    paths = account_paths(root, username)
    exists = paths.root.exists()
    digest = hash_password(password)
    checks = {
        "sandboxDirectoryExists": exists,
        "databaseFileExists": paths.database.exists(),
        "sandboxPermission0700": exists and (paths.root.stat().st_mode & 0o777) == 0o700,
        "sandboxPath": str(paths.root),
        "passwordDigestVerification": verify_password(password, digest) and not verify_password(password + "_wrong", digest),
    }
    core = create_gateway_core(root)
    account = core.open_gateway_account(username)
    try:
        verify = account.credentials.verify_password
        checks["accountStoragePasswordVerified"] = verify(password) and not verify(password + "_wrong")
    finally:
        account.close()
    verifier = AccountPasswordVerifier(core)
    context = {"installationId": f"inst_e2e_{batch_id}"}
    checks["pairingHandshakeVerifierSeamless"] = (
        verifier.verify(username, username, password, context)
        and not verifier.verify(username, username, password + "_wrong", context)
    )
    return checks


class GatewayStages:
    def run_stage_1(self) -> StageResult:
        stage = E2EStage.STAGE_1_PLUGIN_INSTALL
        self.log(AgentRole.RUNNER, "开始检查网关插件和宿主")
        start_t = time.time()
        commands = ["python3 --version", "python3 tools/check-openclaw-plugin-pin.py",
                    "tools/run-node24 npm run gateway:v2:conformance"]
        _, python_version, _ = self.runner.run(commands[0])
        pin, _, _ = self.runner.run(commands[1])
        result, output, _ = self.runner.run(commands[2], timeout=45)
        matches = matched_vectors(output) if pin == 0 and result == 0 else 0
        try:
            commands.append(hermes_account_cli() + " status")
            status, message, _ = self.runner.run(commands[-1])
            ready = status == 0 and "操作成功" in message and "'readOnly': False" in message
        except RuntimeError as exc:
            self.log(AgentRole.DIAGNOSTIC, str(exc))
            ready = False
        metrics = {
            "pythonVersion": python_version, "openClawPluginPin": pin == 0,
            "conformancePassed": bool(matches), "conformanceMatches": matches, "adminServiceReady": ready,
        }
        passed = bool(matches and ready)
        ticket = None
        if not passed:
            path = self.logs_dir / "stage_1_conformance.log"
            path.write_text(f"pin={pin} conformance={result} matches={matches} admin={ready}\n", encoding="utf-8")
            ticket = DiagnosticTicket(
                f"TICKET-{self.batch_id}-S1", stage, "P0", "网关插件安装或跨宿主一致性向量校验不达标",
                "hermes-gateway-plugin", [str(path)], "核对外部网关仓库、工具和协议向量", AgentRole.FIX.value,
                WorktreePriority.GATEWAY.value,
            )
        return self.record_stage(stage, "网关插件安装与宿主初始化", start_t, commands, metrics,
                                 {"conformance": bool(matches), "status": ready}, ticket)

    def run_stage_2(self, username: str = "e2e_tester", password: str = "GatewaySecretPass2026!") -> StageResult:
        stage = E2EStage.STAGE_2_ACCOUNT_PROVISION
        self.log(AgentRole.RUNNER, "开始校验账号与沙箱隔离")
        start_t = time.time()
        self.runner.env["HERMES_STORAGE_ROOT"] = str(self.storage_root)
        commands = []
        metrics = {}
        try:
            cli = shlex.split(hermes_account_cli())
            # 凭据仅交给外部管理命令，工单、命令摘要和报告均不保存原文。
            code, output, _ = self.runner.run([*cli, "create", username, password])
            commands.append("hermes-account create [已脱敏]")
            metrics["accountCreated"] = code == 0 and "操作成功" in output
            metrics.update(account_metrics(self.storage_root, username, password, self.batch_id))
            self.runner.run([*cli, "status"])
            commands.append("hermes-account status")
            passed = all(metrics.get(field) is True for field in (
                "accountCreated", "sandboxDirectoryExists", "databaseFileExists", "sandboxPermission0700",
                "passwordDigestVerification", "accountStoragePasswordVerified", "pairingHandshakeVerifierSeamless",
            ))
        except (ImportError, OSError, RuntimeError, ValueError, sqlite3.Error) as exc:
            metrics["error"] = type(exc).__name__
            self.log(AgentRole.DIAGNOSTIC, f"账号校验失败，错误类型 {type(exc).__name__}")
            passed = False
        ticket = None
        if not passed:
            ticket = DiagnosticTicket(
                f"TICKET-{self.batch_id}-S2", stage, "P0", "账号创建失败或沙箱权限与凭据校验未通过",
                "hermes-gateway-plugin:open_android_intelligence_gateway/admin.py", [],
                "检查独立插件依赖、存储目录权限及数据库迁移", AgentRole.FIX.value, WorktreePriority.GATEWAY.value,
            )
        return self.record_stage(stage, "账号创建与沙箱隔离初始化", start_t, commands, metrics,
                                 {"account": username, "storagePath": metrics.get("sandboxPath")}, ticket)
