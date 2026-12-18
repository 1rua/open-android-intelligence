#!/usr/bin/env python3
"""
Unit tests for the E2E Multi-Agent Orchestrator (e2e/android-cli/run-e2e-orchestrator.py)
"""

import importlib.util
import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import MagicMock, patch

ROOT_DIR = Path(__file__).resolve().parents[2]
ORCHESTRATOR_PATH = ROOT_DIR / "e2e" / "android-cli"
if str(ORCHESTRATOR_PATH) not in sys.path:
    sys.path.insert(0, str(ORCHESTRATOR_PATH))

spec = importlib.util.spec_from_file_location("run_e2e_orchestrator", ORCHESTRATOR_PATH / "run-e2e-orchestrator.py")
orchestrator_module = importlib.util.module_from_spec(spec)
sys.modules[spec.name] = orchestrator_module
spec.loader.exec_module(orchestrator_module)

from gateway_fixture import install_gateway_fixture
from run_e2e_orchestrator import (
    AgentRole,
    AndroidCliBridge,
    CommandRunner,
    DiagnosticTicket,
    E2EOrchestrator,
    E2EStage,
    MultiAgentWorktreeManager,
    TestStatus,
    WorktreePriority,
    detect_gateway_port,
    module_to_priority,
)


class TestE2EOrchestrator(unittest.TestCase):
    def setUp(self):
        # 专用隔离目录保留所有 Git 现场，避免影响用户工作树或真实插件的账号存储。
        trash = ROOT_DIR / ".worktrees/trash"
        trash.mkdir(parents=True, exist_ok=True)
        self.temp_dir = Path(tempfile.mkdtemp(prefix="cli-orchestrator-", dir=trash))
        self.temp_storage = self.temp_dir / "storage"
        self.enterContext(patch("run_e2e_orchestrator.PROJECT_ROOT", self.temp_dir))
        self.orchestrator = E2EOrchestrator(
            batch_id="TEST_BATCH_001",
            dry_run=True,
            storage_root=self.temp_storage,
        )
        if not os.environ.get("HERMES_PLUGIN_ROOT"):
            install_gateway_fixture(self, self.orchestrator, self.temp_storage)

    def test_orchestrator_initialization(self):
        self.assertEqual(self.orchestrator.batch_id, "TEST_BATCH_001")
        self.assertTrue(self.orchestrator.dry_run)
        self.assertEqual(self.orchestrator.runner.env.get("HERMES_STORAGE_ROOT"), str(self.temp_storage))
        self.assertTrue(self.orchestrator.screenshots_dir.exists())
        self.assertTrue(self.orchestrator.logs_dir.exists())
        self.assertTrue(self.orchestrator.results_dir.exists())

    def test_stage_1_plugin_install(self):
        res = self.orchestrator.run_stage_1()
        self.assertEqual(res.stage, E2EStage.STAGE_1_PLUGIN_INSTALL)
        self.assertEqual(res.status, TestStatus.PASSED)
        self.assertTrue(res.metrics.get("conformancePassed"))
        self.assertEqual(res.metrics.get("conformanceMatches"), 66)
        self.assertTrue(res.metrics.get("adminServiceReady"))

    def test_stage_2_account_provision(self):
        res = self.orchestrator.run_stage_2(username="unit_test_user")
        self.assertEqual(res.stage, E2EStage.STAGE_2_ACCOUNT_PROVISION)
        self.assertEqual(res.status, TestStatus.PASSED)
        self.assertEqual(res.details.get("account"), "unit_test_user")
        self.assertTrue(res.metrics.get("passwordDigestVerification"))
        self.assertTrue(res.metrics.get("sandboxPermission0700"))
        self.assertTrue(res.metrics.get("accountStoragePasswordVerified"))
        self.assertTrue(res.metrics.get("pairingHandshakeVerifierSeamless"))

    def test_detect_gateway_port_logic(self):
        # 1. 显式指定端口
        p, active = detect_gateway_port(explicit_port=9999)
        self.assertEqual(p, 9999)

        # 2. 模拟某端口监听
        with patch("run_e2e_orchestrator.is_port_listening") as mock_listen:
            # 模拟 11451 处于监听状态
            mock_listen.side_effect = lambda port, host="127.0.0.1", timeout=0.3: port == 11451
            p, active = detect_gateway_port(candidate_ports=[11451, 8045])
            self.assertEqual(p, 11451)
            self.assertTrue(active)

            # 模拟 8045 处于监听状态
            mock_listen.side_effect = lambda port, host="127.0.0.1", timeout=0.3: port == 8045
            p, active = detect_gateway_port(candidate_ports=[11451, 8045])
            self.assertEqual(p, 8045)
            self.assertTrue(active)

            # 模拟均未在监听，回退到默认 8045
            mock_listen.side_effect = lambda port, host="127.0.0.1", timeout=0.3: False
            p, active = detect_gateway_port(candidate_ports=[11451, 8045])
            self.assertEqual(p, 8045)
            self.assertFalse(active)

    def test_stage_3_pairing_handshake_dry_run(self):
        res = self.orchestrator.run_stage_3(
            gateway_url="http://127.0.0.1:8045",
            username="unit_test_user",
        )
        self.assertEqual(res.stage, E2EStage.STAGE_3_PAIRING_HANDSHAKE)
        self.assertEqual(res.status, TestStatus.PASSED)
        self.assertIn("handshakeLatencyMs", res.metrics)
        self.assertTrue(res.metrics.get("workbenchReached"))
        self.assertEqual(res.metrics.get("gatewayPort"), 8045)

    def test_stage_3_pairing_handshake_dynamic_port_11451(self):
        res = self.orchestrator.run_stage_3(
            port=11451,
            username="unit_test_user",
        )
        self.assertEqual(res.stage, E2EStage.STAGE_3_PAIRING_HANDSHAKE)
        self.assertEqual(res.status, TestStatus.PASSED)
        self.assertEqual(res.metrics.get("gatewayPort"), 11451)
        self.assertEqual(res.details.get("port"), 11451)
        self.assertIn("http://127.0.0.1:11451", res.details.get("gatewayUrl"))

    def test_stage_4_bidirectional_msg_dry_run(self):
        res = self.orchestrator.run_stage_4(message_text="Test Message 123")
        self.assertEqual(res.stage, E2EStage.STAGE_4_BIDIRECTIONAL_MSG)
        self.assertEqual(res.status, TestStatus.PASSED)
        self.assertTrue(res.metrics.get("messageDelivered"))
        self.assertIn("outboundAckLatencyMs", res.metrics)
        self.assertIn("sseTimeToFirstTokenMs", res.metrics)

    def test_diagnostic_ticket_and_reporting(self):
        # 覆盖各阶段的演练结果和报告归档。
        self.orchestrator.run_stage_1()
        self.orchestrator.run_stage_2()
        self.orchestrator.run_stage_3()
        self.orchestrator.run_stage_4()

        report_path = self.orchestrator.generate_final_report()
        self.assertTrue(report_path.exists())

        # Verify JSON summary was written
        json_path = self.orchestrator.results_dir / "e2e_summary.json"
        self.assertTrue(json_path.exists())

        with open(json_path, "r", encoding="utf-8") as f:
            data = json.load(f)

        self.assertEqual(data["batchId"], "TEST_BATCH_001")
        self.assertTrue(data["dryRun"])
        self.assertEqual(data["passed"], 4)
        self.assertEqual(data["failed"], 0)
        self.assertEqual(data["passRatePercent"], 100.0)

        # Verify issue resolution matrix was written (per spec section 7.3)
        matrix_path = self.orchestrator.results_dir / "issue_resolution_matrix.json"
        self.assertTrue(matrix_path.exists())
        with open(matrix_path, "r", encoding="utf-8") as f:
            matrix_data = json.load(f)
        self.assertEqual(matrix_data["batchId"], "TEST_BATCH_001")
        self.assertIn("resolved", matrix_data)
        self.assertIn("conflicts", matrix_data)
        self.assertIn("tickets", matrix_data)

    def test_android_cli_bridge_search_and_center(self):
        bridge = AndroidCliBridge(CommandRunner())
        mock_tree = [
            {
                "class": "android.widget.TextView",
                "text": "连接你的 Agent Gateway",
                "bounds": "[100,200][300,400]",
                "center": "[200,300]",
                "children": [
                    {
                        "class": "android.widget.EditText",
                        "content-desc": "网关地址输入",
                        "bounds": "[100,500][400,600]",
                    }
                ]
            }
        ]

        # Search by text
        found_title = bridge.find_nodes_by_text(mock_tree, "连接你的")
        self.assertEqual(len(found_title), 1)
        self.assertEqual(bridge.get_node_center(found_title[0]), (200, 300))

        # Search by class
        found_edits = bridge.find_nodes_by_class(mock_tree, "android.widget.EditText")
        self.assertEqual(len(found_edits), 1)

        # Search by content-desc
        found_input = bridge.find_nodes_by_text(mock_tree, "网关地址")
        self.assertEqual(len(found_input), 1)
        self.assertEqual(bridge.get_node_center(found_input[0]), (250, 550))

    def test_module_to_priority(self):
        self.assertEqual(module_to_priority("gateway-contract/schemas"), WorktreePriority.CONTRACT.value)
        self.assertEqual(module_to_priority("hermes-gateway-plugin"), WorktreePriority.GATEWAY.value)
        self.assertEqual(module_to_priority("apps/android/gateway-client"), WorktreePriority.CLIENT.value)
        self.assertEqual(module_to_priority("apps/android/journeys"), WorktreePriority.TESTS.value)

    def repair_tickets(self):
        cases = [
            ("T1", E2EStage.STAGE_4_BIDIRECTIONAL_MSG, "P2", "测试清单", "apps/android/journeys", "核对场景"),
            ("C1", E2EStage.STAGE_1_PLUGIN_INSTALL, "P0", "契约字段", "gateway-contract/schemas", "核对约束"),
            ("G1", E2EStage.STAGE_2_ACCOUNT_PROVISION, "P1", "网关适配", "hermes-gateway-plugin", "核对存储"),
            ("A1", E2EStage.STAGE_3_PAIRING_HANDSHAKE, "P0", "客户端状态", "apps/android/app", "核对登录"),
        ]
        return [
            DiagnosticTicket(f"TICKET-{key}", stage, severity, summary, module, [], fix, AgentRole.FIX.value)
            for key, stage, severity, summary, module, fix in cases
        ]

    def test_missing_external_gateway_fails_without_fabricating_credentials(self):
        with patch.dict(os.environ, {"HERMES_PLUGIN_ROOT": ""}):
            self.assertEqual(self.orchestrator.run_stage_1().status, TestStatus.FAILED)
            result = self.orchestrator.run_stage_2()
            self.assertEqual(result.status, TestStatus.FAILED)
            self.assertFalse(result.metrics.get("accountCreated"))
            self.assertIsNotNone(result.ticket)
        report = self.orchestrator.generate_final_report().read_text()
        self.assertIn("FAILED", report)
        self.assertNotIn("时延达标", report)

    def test_invalid_conformance_counts_fail(self):
        from cli_gateway import matched_vectors
        for output in (
            "openclaw-typescript: 66/66 pass",
            "openclaw-typescript: 66/66 pass\nhermes-python: 65/66 pass",
            "openclaw-typescript: 66/66 pass\nhermes-python: 65/65 pass",
            "openclaw-typescript: 0/0 pass\nhermes-python: 0/0 pass",
        ):
            self.assertEqual(matched_vectors(output), 0)

    def test_multi_agent_worktree_repair_and_topological_merge(self):
        tickets = self.repair_tickets()

        # 按依赖层次验证并行修复结果。
        results = self.orchestrator.run_multi_agent_worktree_repair_flow(tickets)
        self.assertEqual(len(results), 4)

        # 先契约，再网关、客户端和测试。
        priorities = [t.priority for t in results]
        self.assertEqual(priorities, [1, 2, 3, 4])
        self.assertEqual(results[0].ticket_id, "TICKET-C1")
        self.assertEqual(results[1].ticket_id, "TICKET-G1")
        self.assertEqual(results[2].ticket_id, "TICKET-A1")
        self.assertEqual(results[3].ticket_id, "TICKET-T1")

        for t in results:
            self.assertEqual(t.resolution_status, "VERIFIED")

    def test_stage_2_account_provision_custom_password(self):
        res = self.orchestrator.run_stage_2(username="custom_user", password="CustomSecretPassword123!")
        self.assertEqual(res.stage, E2EStage.STAGE_2_ACCOUNT_PROVISION)
        self.assertEqual(res.status, TestStatus.PASSED)
        self.assertEqual(res.details.get("account"), "custom_user")
        self.assertTrue(res.metrics.get("passwordDigestVerification"))
        self.assertNotIn("CustomSecretPassword123!", str(res))

    def prepare_git_conflict(self):
        """测试真实 Git Worktree 分配、补丁提交、拓扑合并与冲突安全回滚（涵盖无 mock 的真实 Git 场景）"""
        repo_dir = self.temp_dir / "git_test_repo"
        repo_dir.mkdir(parents=True, exist_ok=True)

        runner = CommandRunner(cwd=repo_dir)
        runner.run("git init -b main")
        runner.run('git config user.email "test@example.com"')
        runner.run('git config user.name "Test Runner"')

        # 创建初始提交
        readme = repo_dir / "code.py"
        readme.write_text("value = 0\n", encoding="utf-8")
        (repo_dir / ".gitignore").write_text(".worktrees/\nartifacts/\n")
        runner.run("git add -A")
        runner.run('git commit -m "初始: 初始化仓库"')

        mgr = MultiAgentWorktreeManager(runner=runner, root_dir=repo_dir, mock_mode=False)
        mgr.regression_command=[sys.executable,"-c","from pathlib import Path; compile(Path('code.py').read_text(), 'code.py', 'exec')"]

        # 1. 正常分支：创建独立文件，无冲突
        ticket_ok = DiagnosticTicket(
            ticket_id="TICKET-REAL-1",
            stage=E2EStage.STAGE_1_PLUGIN_INSTALL,
            severity="P0",
            error_summary="修复契约",
            root_cause_module="gateway-contract",
            evidence_paths=[],
            suggested_fix="修改 schema",
            assigned_agent="Agent-Fix",
            priority=1,
        )

        wt_dir, branch = mgr.allocate_worktree(ticket_ok)
        self.assertTrue(wt_dir.exists())
        self.assertEqual(branch, "fix/e2e_ticket_real_1")

        (wt_dir / "contract.py").write_text("version = 2\n")
        ok_committed = mgr.commit_fix(wt_dir, "修复: 实际契约实现")
        ticket_ok.resolution_status="RESOLVED"
        self.assertTrue(ok_committed)

        ticket_conflict, wt_conflict_dir = self.create_conflict_branch(mgr)
        readme.write_text("value = 3\n", encoding="utf-8")
        runner.run("git add -A")
        runner.run('git commit -m "提交: 主干并发修改产生冲突"')
        return runner, mgr, ticket_ok, ticket_conflict, wt_conflict_dir

    def create_conflict_branch(self, mgr):

        # 冲突分支与主分支修改同一行源码。
        ticket_conflict = DiagnosticTicket(
            ticket_id="TICKET-REAL-2",
            stage=E2EStage.STAGE_2_ACCOUNT_PROVISION,
            severity="P1",
            error_summary="冲突修改",
            root_cause_module="hermes-gateway-plugin",
            evidence_paths=[],
            suggested_fix="冲突修复",
            assigned_agent="Agent-Fix",
            priority=2,
        )

        wt_conflict_dir, conflict_branch = mgr.allocate_worktree(ticket_conflict)
        (wt_conflict_dir / "code.py").write_text("value = 2\n")
        conflict_committed = mgr.commit_fix(wt_conflict_dir,"修复: 实际源文件冲突")
        ticket_conflict.resolution_status="RESOLVED"
        self.assertTrue(conflict_committed)
        return ticket_conflict, wt_conflict_dir

    def test_worktree_manager_real_git_workflow(self):
        runner, mgr, ticket_ok, ticket_conflict, wt_conflict_dir = self.prepare_git_conflict()

        # 3. 执行拓扑合并
        merged = mgr.merge_in_topological_order([ticket_ok, ticket_conflict])
        self.assertEqual(len(merged), 2)

        # ticket_ok 应成功合入并状态为 VERIFIED
        self.assertEqual(merged[0].ticket_id, "TICKET-REAL-1")
        self.assertEqual(merged[0].resolution_status, "VERIFIED")

        # ticket_conflict 应被判定为 CONFLICT，且主干安全回滚（未被卡在 MERGE 冲突状态中）
        self.assertEqual(merged[1].ticket_id, "TICKET-REAL-2")
        self.assertEqual(merged[1].resolution_status, "CONFLICT")

        # 验证主干仓库保持干净可用
        rc_st, out_st, _ = runner.run("git status")
        self.assertEqual(rc_st, 0)
        self.assertNotIn("You have unmerged paths", out_st)
        self.assertNotIn("MERGE_HEAD", out_st)

        # 验证发生冲突的 worktree 目录被妥善保留以供问题排查分析
        self.assertTrue(wt_conflict_dir.exists())

    def test_actual_worker_process_and_failed_regression_gate(self):
        repo=self.temp_dir/"worker-repo";repo.mkdir()
        runner=CommandRunner(cwd=repo)
        for command in (["git","init","-b","main"],["git","config","user.name","Worker Test"],["git","config","user.email","test@example.com"]):
            self.assertEqual(0,runner.run(command)[0])
        (repo/"code.py").write_text("value = 0\n")
        (repo/".gitignore").write_text(".worktrees/\nartifacts/\n")
        runner.run(["git","add","-A"]);runner.run(["git","commit","-m","测试: 初始化隔离仓库"])
        manager=MultiAgentWorktreeManager(runner,repo)
        manager.regression_command=[sys.executable,"-c","exec(open('code.py').read()); assert value == 1"]
        # An ordinary subprocess exercises the production worker protocol;
        # no external AI worker is needed to verify isolation and Git gates.
        manager.agent_command=[sys.executable,"-c","import sys; from pathlib import Path; assert 'ticket_id' in sys.stdin.read(); Path('code.py').write_text('value = 1\\n')"]
        ticket=DiagnosticTicket("WORKER-GOOD",E2EStage.STAGE_4_BIDIRECTIONAL_MSG,"P1","wrong value","client",[],"fix source",AgentRole.FIX.value)
        worktree,_=manager.allocate_worktree(ticket)
        self.assertTrue(manager.fix_ticket(ticket,worktree))
        self.assertEqual("RESOLVED",ticket.resolution_status)
        self.assertEqual("value = 0\n",(repo/"code.py").read_text())
        manager.merge_in_topological_order([ticket])
        self.assertEqual("VERIFIED",ticket.resolution_status)
        self.assertEqual("value = 1\n",(repo/"code.py").read_text())
        failed=DiagnosticTicket("WORKER-BAD",E2EStage.STAGE_4_BIDIRECTIONAL_MSG,"P1","bad repair","client",[],"fix source",AgentRole.FIX.value)
        badtree,_=manager.allocate_worktree(failed)
        manager.agent_command=[sys.executable,"-c","from pathlib import Path; Path('code.py').write_text('value = 9\\n')"]
        self.assertFalse(manager.fix_ticket(failed,badtree))
        self.assertEqual("REGRESSION_FAILED",failed.resolution_status)
        manager.merge_in_topological_order([failed])
        self.assertTrue(badtree.exists())
        self.assertEqual("value = 1\n",(repo/"code.py").read_text())

    def test_typed_draft_and_visible_echo_cannot_pass_live_bidirectional_stage(self):
        live=E2EOrchestrator("DRAFT_ONLY",dry_run=False,storage_root=self.temp_storage)
        bridge=live.android_cli
        bridge.is_device_connected=MagicMock(return_value=True)
        bridge.get_layout=MagicMock(return_value=[{"text":"输入消息","bounds":"[0,0][20,20]"},{"text":"发送","bounds":"[20,0][40,20]"},{"text":"Hello typed draft"}])
        bridge.tap=MagicMock(return_value=True);bridge.input_text=MagicMock(return_value=True)
        live.protocol_evidence=MagicMock(return_value=[])
        live.runner.run=MagicMock(return_value=(0,"",""))
        with patch.dict(os.environ,{"OAI_E2E_REPLY_TIMEOUT_SECONDS":"0.01"}),patch("run_e2e_orchestrator.time.sleep"):
            result=live.run_stage_4("Hello typed draft")
        self.assertEqual(TestStatus.FAILED,result.status)
        self.assertFalse(result.metrics['messageDelivered'])

    def test_live_batch_receipt_requires_its_correlated_assistant_completion_and_rendered_message(self):
        import hashlib
        import time
        text="batch member sent from composer"
        now=int(time.time()*1000)
        accepted={"type":"message.accepted","textSha256":hashlib.sha256(text.encode()).hexdigest(),
            "clientMessageId":"cm_second","messageId":"msg_second","conversationId":"conv_live",
            "batchId":"batch_live","replyCorrelationId":"msg_leader","at":now}
        completed={"type":"conversation.message.completed","sender":"assistant","messageId":"reply_live",
            "conversationId":"conv_live","correlationId":"msg_leader","at":now+10}
        cases=[
            ("batch_success",completed,True,TestStatus.PASSED),
            ("wrong_conversation",{**completed,"conversationId":"conv_other"},True,TestStatus.FAILED),
            ("unrelated_reply",{**completed,"correlationId":"msg_other"},True,TestStatus.FAILED),
            ("missing_correlation",{**completed,"correlationId":None},True,TestStatus.FAILED),
            ("old_reply",{**completed,"at":now-1},True,TestStatus.FAILED),
            ("old_receipt",completed,True,TestStatus.FAILED),
            ("user_echo",{**completed,"sender":"user"},True,TestStatus.FAILED),
            ("not_rendered",completed,False,TestStatus.FAILED),
            ("single_batch",{**completed,"correlationId":"msg_second"},True,TestStatus.PASSED),
            ("device_clock_skew",{**completed,"at":now-14900},True,TestStatus.PASSED),
        ]
        for name,reply,rendered,expected in cases:
            with self.subTest(name=name):
                live=E2EOrchestrator(name,dry_run=False,storage_root=self.temp_storage)
                bridge=live.android_cli
                bridge.is_device_connected=MagicMock(return_value=True)
                layout=[{"text":"输入消息","bounds":"[0,0][20,20]"},{"text":"发送","bounds":"[20,0][40,20]"}]
                if rendered: layout.append({"contentDescription":"OaiMessage:reply_live:completed"})
                bridge.get_layout=MagicMock(return_value=layout)
                bridge.tap=MagicMock(return_value=True);bridge.input_text=MagicMock(return_value=True)
                bridge.capture_screen=MagicMock()
                live.runner.run=MagicMock(return_value=(0,"",""))
                receipt={**accepted,"at":now-15000} if name=="device_clock_skew" else accepted
                prior=[receipt] if name=="old_receipt" else []
                polls=iter([prior])
                live.protocol_evidence=MagicMock(side_effect=lambda: next(polls,[receipt,reply]))
                with patch.dict(os.environ,{"OAI_E2E_REPLY_TIMEOUT_SECONDS":"0.01"}),patch("run_e2e_orchestrator.time.sleep"),patch("run_e2e_orchestrator.time.time",return_value=now/1000):
                    result=live.run_stage_4(text)
                self.assertEqual(expected,result.status)
                self.assertEqual(expected==TestStatus.PASSED,result.metrics["messageDelivered"])

    def test_stage_2_account_provision_invalid_user_fails(self):
        """测试阶段 2 输入非法用户名格式时能诚实失败并生成诊断工单，而非被 dry_run 隐瞒"""
        res = self.orchestrator.run_stage_2(username="invalid user with spaces!")
        self.assertEqual(res.stage, E2EStage.STAGE_2_ACCOUNT_PROVISION)
        self.assertEqual(res.status, TestStatus.FAILED)
        self.assertIsNotNone(res.ticket)
        self.assertEqual(res.ticket.priority, WorktreePriority.GATEWAY.value)
        self.assertEqual(res.ticket.stage, E2EStage.STAGE_2_ACCOUNT_PROVISION)

    def test_stage_3_and_4_no_device_connected_failure(self):
        """测试在无物理/模拟设备连接且非 dry_run 状态下，阶段 3 与阶段 4 能够安全拦截并产出标准诊断工单"""
        live_orchestrator = E2EOrchestrator(
            batch_id="TEST_NO_DEVICE_BATCH",
            dry_run=False,
            storage_root=self.temp_storage,
        )
        # 确保模拟无设备在线
        live_orchestrator.android_cli.is_device_connected = MagicMock(return_value=False)

        res_stage3 = live_orchestrator.run_stage_3()
        self.assertEqual(res_stage3.status, TestStatus.FAILED)
        self.assertEqual(res_stage3.metrics.get("error"), "NO_DEVICE_CONNECTED")
        self.assertIsNotNone(res_stage3.ticket)
        self.assertEqual(res_stage3.ticket.stage, E2EStage.STAGE_3_PAIRING_HANDSHAKE)

        res_stage4 = live_orchestrator.run_stage_4(message_text="Custom E2E Message")
        self.assertEqual(res_stage4.status, TestStatus.FAILED)
        self.assertEqual(res_stage4.metrics.get("error"), "NO_DEVICE_CONNECTED")
        self.assertIsNotNone(res_stage4.ticket)
        self.assertEqual(res_stage4.ticket.stage, E2EStage.STAGE_4_BIDIRECTIONAL_MSG)

    def test_android_cli_input_escaping(self):
        """测试 AndroidCliBridge.input_text 对特殊字符与单双引号的安全转义"""
        mock_runner = MagicMock()
        mock_runner.run.return_value = (0, "", "")
        bridge = AndroidCliBridge(mock_runner)

        success = bridge.input_text("Hello World! It's me & you")
        self.assertTrue(success)
        mock_runner.run.assert_called_once()
        cmd = mock_runner.run.call_args[0][0]
        self.assertEqual(cmd[:4], ["adb", "shell", "input", "text"])
        # 验证关键字符转义
        self.assertIn("Hello%sWorld\\!%sIt\\'s%sme%s\\&%syou", cmd)


if __name__ == "__main__":
    unittest.main()
