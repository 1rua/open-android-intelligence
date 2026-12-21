"""归档本轮实际执行的阶段、失败与工单，演练和设备证据分别标记。"""

import dataclasses
import datetime
import json
from pathlib import Path

from cli_models import AgentRole, TestStatus


class RunReport:
    def generate_final_report(self) -> Path:
        self.log(AgentRole.RUNNER, "正在生成端到端执行总结报告...")
        total_stages = len(self.stage_results)
        passed_count = sum(1 for s in self.stage_results if s.status == TestStatus.PASSED)
        failed_count = sum(1 for s in self.stage_results if s.status == TestStatus.FAILED)
        pass_rate = (passed_count / total_stages * 100) if total_stages > 0 else 0.0

        summary_data = {
            "batchId": self.batch_id,
            "timestamp": datetime.datetime.now().isoformat(),
            "dryRun": self.dry_run,
            "totalStages": total_stages,
            "passed": passed_count,
            "failed": failed_count,
            "passRatePercent": round(pass_rate, 2),
            "stages": [
                {
                    "stage": s.stage.value,
                    "name": s.name,
                    "status": s.status.value,
                    "durationSeconds": s.duration_seconds,
                    "metrics": s.metrics,
                }
                for s in self.stage_results
            ],
            "tickets": [dataclasses.asdict(t) for t in self.tickets],
        }

        json_path = self.results_dir / "e2e_summary.json"
        with open(json_path, "w", encoding="utf-8") as f:
            json.dump(summary_data, f, indent=2, ensure_ascii=False)

        self.write_matrix()
        return self.write_markdown(total_stages, passed_count, pass_rate)

    def write_matrix(self):
        # 归档结构化缺陷与多 Agent 解决状态矩阵 (按规范第 7.3 节要求)
        matrix_data = {
            "batchId": self.batch_id,
            "timestamp": datetime.datetime.now().isoformat(),
            "totalTickets": len(self.tickets),
            "resolved": sum(1 for t in self.tickets if t.resolution_status in ("VERIFIED", "RESOLVED")),
            "conflicts": sum(1 for t in self.tickets if t.resolution_status == "CONFLICT"),
            "inProgress": sum(1 for t in self.tickets if t.resolution_status == "IN_PROGRESS"),
            "open": sum(1 for t in self.tickets if t.resolution_status == "OPEN"),
            "tickets": [dataclasses.asdict(t) for t in self.tickets],
        }
        matrix_path = self.results_dir / "issue_resolution_matrix.json"
        with open(matrix_path, "w", encoding="utf-8") as f:
            json.dump(matrix_data, f, indent=2, ensure_ascii=False)


    def write_markdown(self, total_stages, passed_count, pass_rate):
        # Markdown 聚合报告
        md_content = f"""# Open Android Intelligence 端到端测试与多 Agent 协同调度报告

- **测试批次**: `{self.batch_id}`
- **执行时间**: {datetime.datetime.now().strftime('%Y-%m-%d %H:%M:%S')}
- **模式**: {"模拟演练 (DryRun)" if self.dry_run else "实机/模拟器真实测试 (Live)"}
- **协同 Agent**: `Agent-Runner`, `Agent-Diag`, `Agent-Fix`, `Agent-Verify`

## 一、 核心指标统计
| 指标项 | 统计值 | 达标评估 |
| :--- | :--- | :--- |
| 总测试阶段数 | **{total_stages}** | 按实际运行统计 |
| 阶段通过率 | **{pass_rate:.1f}%** ({passed_count}/{total_stages}) | {"✅ 100% 达标" if pass_rate == 100 else "❌ 存在阻断缺陷"} |
| 诊断工单产生数 | **{len(self.tickets)}** | 按工单状态核验 |

## 二、 阶段执行详细清单
| 阶段代号 | 阶段名称 | 状态 | 耗时(秒) | 核心指标与量化验证 |
| :--- | :--- | :---: | :---: | :--- |
"""
        for s in self.stage_results:
            metric_str = ", ".join(f"{k}: `{v}`" for k, v in s.metrics.items())
            md_content += f"| **{s.stage.value}** | {s.name} | `{s.status.value}` | {s.duration_seconds}s | {metric_str} |\n"

        md_content += "\n## 三、 多 Agent 协同与 Worktree 修复记录\n"
        if not self.tickets:
            md_content += "本轮未创建工单。\n"
        else:
            md_content += "| 工单 ID | 阶段 | 严重级别 | 归属模块 | 优先级 | 分配 Agent | 分支与 Worktree | 状态 |\n"
            md_content += "| :--- | :--- | :---: | :--- | :---: | :---: | :---: | :---: |\n"
            for t in self.tickets:
                md_content += f"| `{t.ticket_id}` | `{t.stage.value}` | `{t.severity}` | `{t.root_cause_module}` | P{t.priority} | `{t.assigned_agent}` | `{t.branch_name}` | `{t.resolution_status}` |\n"

        if self.dry_run:
            md_content += "\n本次为演练，模拟结果不能证明手机握手、消息送达或实际端到端时延。\n"
        else:
            md_content += "\n仅记录本轮实际执行阶段的结果。未运行的阶段仍待验证。\n"
        report_path = self.run_artifacts_dir / "e2e_orchestration_report.md"
        with open(report_path, "w", encoding="utf-8") as f:
            f.write(md_content)

        self.log(AgentRole.RUNNER, f"报告生成完成: {report_path}")
        return report_path
