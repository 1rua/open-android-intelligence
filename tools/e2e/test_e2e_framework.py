"""Android E2E 测试框架核心底座单元测试套件。"""

from __future__ import annotations

import base64
import io
import os
import shutil
import sys
import time
from pathlib import Path

import pytest
from PIL import Image

# 确保直接调用 `pytest tools/e2e/test_e2e_framework.py` 时也能按相对路径找到仓库根目录
_REPO_ROOT = Path(__file__).resolve().parents[2]
if str(_REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(_REPO_ROOT))

from tools.e2e.core import (
    MAX_REPORT_BYTES,
    AdbAndroidDriver,
    BySemantics,
    E2EDeviceError,
    E2ERuntimeContext,
    EvidenceRecorder,
    IsolatedAuthEndpoint,
    SemanticNode,
    SmartWait,
    SmartWaitTimeoutError,
    find_nodes,
    format_pruned_summary,
    prune_android_cli_json,
    prune_layout_xml,
    resolve_repo_root,
    strip_resource_id_prefix,
    write_html_report,
)
from tools.e2e.device_driver_checks import (
    test_driver_multiuser_propagation_and_pm_clear_failure as test_driver_multiuser_propagation_and_pm_clear_failure,
)
from tools.e2e.device_driver_checks import (
    test_resolve_roots_and_driver_fallbacks as test_resolve_roots_and_driver_fallbacks,
)
from tools.e2e.device_driver_checks import (
    test_start_app_resolves_active_launcher_alias_and_fallbacks as test_start_app_resolves_active_launcher_alias_and_fallbacks,
)
from tools.e2e.emulator_snapshot_checks import (
    test_cold_boot_emulator_snapshot_and_close as test_cold_boot_emulator_snapshot_and_close,
)
from tools.e2e.emulator_snapshot_checks import (
    test_snapshot_load_waits_for_adbd_reconnect as test_snapshot_load_waits_for_adbd_reconnect,
)
from tools.e2e.sim_remote_checks import (
    test_auth_env_local_sim_end_to_end_protocol_and_clean_exit as test_auth_env_local_sim_end_to_end_protocol_and_clean_exit,
)
from tools.e2e.sim_remote_checks import (
    test_node_modules_path_list_uses_os_separator as test_node_modules_path_list_uses_os_separator,
)


def _make_png_bytes(
    width: int = 1080,
    height: int = 1920,
    color: tuple[int, int, int] = (24, 28, 36),
    noisy: bool = False,
) -> bytes:
    """生成测试用 PNG 字节流；noisy=True 时生成高熵噪点图用于压测报告体积守卫。"""
    if noisy:
        raw = os.urandom(width * height * 3)
        img = Image.frombytes("RGB", (width, height), raw)
    else:
        img = Image.new("RGB", (width, height), color)
    buf = io.BytesIO()
    img.save(buf, format="PNG")
    return buf.getvalue()


# ---------------------------------------------------------------------------
# 1. layout_pruner 测试
# ---------------------------------------------------------------------------


def test_strip_resource_id_prefix_preserves_colon_tags() -> None:
    """验证包名前缀剥离不会误切自身包含冒号的 Compose testTag。"""
    assert strip_resource_id_prefix("com.openandroidintelligence.mobile:id/foo") == "foo"
    assert strip_resource_id_prefix("remote-agent-item:harness") == "remote-agent-item:harness"
    assert strip_resource_id_prefix("remote-host-item:host-123") == "remote-host-item:host-123"
    assert strip_resource_id_prefix("") == ""


def test_prune_layout_xml_handles_tty_noise_and_hoists_containers() -> None:
    """验证 XML 杂讯截取、空容器上提剪枝与语义查找。"""
    xml_sample = """
    UI hierarchy dumped to: /dev/tty
    <?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
    <hierarchy rotation="0">
      <node index="0" text="" resource-id="" class="android.widget.FrameLayout" bounds="[0,0][1080,2400]" clickable="false" enabled="true">
        <node index="0" text="" resource-id="" class="android.view.ViewGroup" bounds="[0,0][1080,2400]" clickable="false" enabled="true">
          <node index="0" text="" resource-id="com.openandroidintelligence.mobile:id/remote-login-root" class="android.view.View" bounds="[0,0][1080,2400]" clickable="false" enabled="true">
            <node index="0" text="登录" resource-id="remote-login-submit" content-desc="提交登录" class="android.widget.Button" bounds="[100,800][980,940]" clickable="true" enabled="true" />
            <node index="1" text="" resource-id="remote-login-origin-input" class="android.widget.EditText" bounds="[100,400][980,520]" clickable="true" editable="false" enabled="true" />
          </node>
          <node index="1" text="" resource-id="" class="android.view.View" bounds="[0,0][0,0]" clickable="false" />
        </node>
      </node>
    </hierarchy>
    trailing noise
    """
    roots = prune_layout_xml(xml_sample)
    # 最外层两个无语义容器应被剪掉，直接提升到 remote-login-root
    assert len(roots) == 1
    root = roots[0]
    assert root.tag == "remote-login-root"
    assert len(root.children) == 2

    submit_nodes = find_nodes(roots, BySemantics(tag="remote-login-submit", clickable=True))
    assert len(submit_nodes) == 1
    assert submit_nodes[0].center == (540, 870)
    assert submit_nodes[0].desc == "提交登录"

    # EditText 即使 editable="false" 也应自动推断为 editable=True
    origin_nodes = find_nodes(roots, BySemantics(tag_prefix="remote-login-origin", editable=True))
    assert len(origin_nodes) == 1
    assert origin_nodes[0].editable is True

    # dict 序列化与 summary 格式化
    payload = root.to_dict()
    assert payload["tag"] == "remote-login-root"
    assert len(payload["children"]) == 2
    summary = format_pruned_summary(roots, max_nodes=2)
    assert "remote-login-root" in summary
    assert "其余 1 个节点已省略" in summary


def test_prune_android_cli_json_and_by_semantics_filters() -> None:
    """验证 android layout JSON 兼容解析及 BySemantics 多维度匹配。"""
    json_data = {
        "nodes": [
            {
                "className": "android.widget.LinearLayout",
                "bounds": {"left": 0, "top": 0, "right": 1080, "bottom": 1920},
                "children": [
                    {
                        "resourceId": "com.openandroidintelligence.mobile:id/remote-host-item:h1",
                        "text": "E2E Sim Host",
                        "contentDescription": "在线主机设备",
                        "bounds": [40, 200, 1040, 320],
                        "isClickable": True,
                        "isEnabled": True,
                    }
                ],
            }
        ]
    }
    roots = prune_android_cli_json(json_data)
    assert len(roots) == 1
    node = roots[0]
    assert node.tag == "remote-host-item:h1"
    assert node.center == (540, 260)

    assert BySemantics(tag_prefix="remote-host-item:", text_contains="Sim Host").matches(node)
    assert BySemantics(desc="在线主机设备", desc_contains="主机", enabled=True).matches(node)
    assert not BySemantics(text="Other").matches(node)
    assert not BySemantics().matches(node)
    assert "BySemantics(" in BySemantics(tag="foo", clickable=True).describe()


# ---------------------------------------------------------------------------
# 3. SmartWait 防抖与超时测试
# ---------------------------------------------------------------------------


class _FakeWaitDriver:
    """可编程模拟语义树序列的测试桩驱动。"""

    def __init__(self, frames: list[list[SemanticNode]]) -> None:
        self._frames = frames
        self._idx = 0

    def dump_semantics(self) -> list[SemanticNode]:
        if self._idx < len(self._frames):
            cur = self._frames[self._idx]
            self._idx += 1
            return cur
        return self._frames[-1]


def _btn(tag: str, cx: int, cy: int) -> SemanticNode:
    return SemanticNode(
        tag=tag,
        desc="",
        text=tag,
        cls="android.widget.Button",
        bounds=(cx - 50, cy - 20, cx + 50, cy + 20),
        center=(cx, cy),
        clickable=True,
    )


def test_smart_wait_debounce_and_timeout() -> None:
    """验证 SmartWait 位移防抖收敛、wait_for_any 返回元组及超时诊断摘要。"""
    # 前两帧在动画漂移 (100,100) -> (100,140)，第三/四帧稳定在 (100,200) -> (100,201)
    frames = [
        [_btn("anim-btn", 100, 100)],
        [_btn("anim-btn", 100, 140)],
        [_btn("anim-btn", 100, 200)],
        [_btn("anim-btn", 100, 201)],
    ]
    fake_driver = _FakeWaitDriver(frames)
    waiter = SmartWait(fake_driver, default_timeout=2.0, poll_interval=0.01, stability_px=2)

    node = waiter.wait_for(BySemantics(tag="anim-btn"), require_stable=True)
    assert node.center == (100, 201)
    assert fake_driver._idx == 4

    # wait_for_any 返回 (locator, node)
    any_driver = _FakeWaitDriver([[_btn("target-b", 300, 400)], [_btn("target-b", 300, 400)]])
    any_waiter = SmartWait(any_driver, default_timeout=1.0, poll_interval=0.01, stability_px=2)
    loc_a = BySemantics(tag="target-a")
    loc_b = BySemantics(tag="target-b")
    matched_loc, matched_node = any_waiter.wait_for_any([loc_a, loc_b])
    assert matched_loc == loc_b
    assert matched_node.tag == "target-b"

    # wait_until_gone
    gone_driver = _FakeWaitDriver([[_btn("loading", 50, 50)], []])
    SmartWait(gone_driver, default_timeout=1.0, poll_interval=0.01).wait_until_gone(
        BySemantics(tag="loading")
    )

    # wait_for_predicate
    pred_driver = _FakeWaitDriver([[], [_btn("ready", 10, 10)]])
    res = SmartWait(pred_driver, default_timeout=1.0, poll_interval=0.01).wait_for_predicate(
        "检查 ready 节点", lambda roots: roots[0] if roots else None
    )
    assert res.tag == "ready"

    # 超时应携带 locator_desc / timeout / last_layout_summary
    timeout_driver = _FakeWaitDriver([[_btn("other-node", 50, 50)]])
    with pytest.raises(SmartWaitTimeoutError) as exc_info:
        SmartWait(timeout_driver, default_timeout=0.05, poll_interval=0.01).wait_for(
            BySemantics(tag="missing-node")
        )
    err = exc_info.value
    assert "missing-node" in err.locator_desc
    assert err.timeout == pytest.approx(0.05)
    assert "other-node" in err.last_layout_summary


# ---------------------------------------------------------------------------
# 4. EvidenceRecorder 视觉标注与脱敏测试
# ---------------------------------------------------------------------------


def test_evidence_red_dot_annotation_redaction_and_safe_failure() -> None:
    """验证 before 红点标注、WebP 缩放、secret 脱敏与失败现场安全捕获。"""

    class _BrokenDriver:
        def capture_screenshot_bytes(self) -> bytes:
            raise E2EDeviceError("device disconnected")

        def dump_semantics(self) -> list[SemanticNode]:
            raise E2EDeviceError("uiautomator died")

        def recent_crash_log(self) -> str:
            return "FATAL secret-token-xyz"

    recorder = EvidenceRecorder(driver=_BrokenDriver(), max_width=540, webp_quality=78)
    raw_before = _make_png_bytes(1080, 1920, (20, 20, 25))
    raw_after = _make_png_bytes(1080, 1920, (40, 45, 55))
    target = _btn("remote-login-password-input", 540, 960)

    ev = recorder.record_action(
        "输入密码",
        before_png=raw_before,
        after_png=raw_after,
        target=target,
        input_value="super-secret-token-12345",
        secret=True,
    )
    assert ev.input_value == "******"
    assert ev.before_image_b64 is not None
    assert ev.after_image_b64 is not None

    # 检验缩放宽度 <= 540 且中心红点确实被绘制在图片正中央 (#FF1744 附近高亮红)
    before_bytes = base64.b64decode(ev.before_image_b64)
    with Image.open(io.BytesIO(before_bytes)) as img:
        assert img.width == 540
        assert img.height == 960
        r, g, b = img.convert("RGB").getpixel((270, 480))
        assert r > 200 and g < 80 and b < 110  # 中心应为高亮红色 #FF1744

    # 验证故障捕获在驱动全面异常下也绝不二次抛异常，且敏感口令已被脱敏
    fail_ev = recorder.capture_failure_step(
        "故意失败",
        RuntimeError("连接失败 super-secret-token-12345"),
        before_png=raw_before,
    )
    assert fail_ev.status == "FAIL"
    assert "super-secret-token-12345" not in fail_ev.error_summary
    assert "******" in fail_ev.error_summary


# ---------------------------------------------------------------------------
# 5. Reporter HTML 置顶标红与 15MB 硬上限压缩测试
# ---------------------------------------------------------------------------


def test_reporter_failure_highlight_and_15mb_guard(tmp_path: Path) -> None:
    """验证 report.html 失败置顶标红以及超过 15MB 时的自动压缩守卫。"""
    # 先测试失败报告置顶与 JSON 输出
    rec = EvidenceRecorder()
    png = _make_png_bytes(800, 1200)
    rec.record_action("点击入口", before_png=png, after_png=png, target=_btn("entry", 400, 600))
    rec.capture_failure_step(
        "缺失节点演练",
        SmartWaitTimeoutError("BySemantics(tag='missing')", 2.0, "01. tag=entry center=(400, 600)"),
        before_png=png,
    )
    report_dir = tmp_path / "fail_report"
    html_path = write_html_report(
        report_dir,
        "failure_drill",
        passed=False,
        steps=rec.steps,
        metadata={"mode": "local-sim", "token": "should-be-masked"},
    )
    assert html_path.is_file()
    json_path = report_dir / "report.json"
    assert json_path.is_file()
    html_content = html_path.read_text(encoding="utf-8")
    assert "failure-zone" in html_content
    assert "failure-card" in html_content
    assert "缺失节点演练" in html_content
    assert "should-be-masked" not in html_content
    assert "******" in html_content

    huge_dir = check_size_limit(tmp_path)
    # 遵循无永久删除铁律，将测试临时报告目录移入工作区 .worktrees/trash
    trash_dir = resolve_repo_root() / ".worktrees" / "trash"
    trash_dir.mkdir(parents=True, exist_ok=True)
    shutil.move(str(report_dir), str(trash_dir / f"ut-fail-report-{int(time.time() * 1000)}"))
    shutil.move(str(huge_dir), str(trash_dir / f"ut-huge-report-{int(time.time() * 1000)}"))


def check_size_limit(tmp_path):
    # 再构造巨型噪点图（超过 15MB 原始 Base64 负荷），验证 15MB 压缩守卫自动生效
    # 生成多张大图，确保未压缩前 > 15MB
    fake_steps = []
    for i in range(12):
        huge_png = _make_png_bytes(1440, 2880, noisy=True)
        # 直接构造超高分 PNG Base64 模拟超大步骤载荷（每张 ~1.8MB -> 12*2*1.8MB > 30MB）
        huge_b64 = base64.b64encode(huge_png).decode("ascii")
        from tools.e2e.core.evidence import StepEvidence

        fake_steps.append(
            StepEvidence(
                index=i + 1,
                name=f"压测步骤 {i + 1}",
                kind="action",
                status="PASS" if i < 11 else "FAIL",
                timestamp=time.time(),
                before_image_b64=huge_b64,
                before_mime="image/png",
                after_image_b64=huge_b64,
                after_mime="image/png",
            )
        )

    huge_dir = tmp_path / "huge_report"
    huge_html = write_html_report(huge_dir, "size_guard", passed=False, steps=fake_steps)
    assert huge_html.stat().st_size <= MAX_REPORT_BYTES
    assert "15MB" in huge_html.read_text(encoding="utf-8")
    return huge_dir


def test_runtime_context_construction() -> None:
    """验证 E2ERuntimeContext 可直接装配所有核心组件。"""
    repo_root = resolve_repo_root()
    driver = AdbAndroidDriver(serial="emu-test", repo_root=repo_root)
    wait = SmartWait(driver)
    evidence = EvidenceRecorder(driver)
    auth = IsolatedAuthEndpoint(
        mode="local-sim",
        origin="http://127.0.0.1:18080",
        fixture_account="fixture@example.test",
        fixture_token="fixture-local-password",
    )
    ctx = E2ERuntimeContext(driver=driver, wait=wait, evidence=evidence, auth=auth)
    assert ctx.expect_reply == "E2E_PONG"
    assert ctx.report_dir.name == "e2e"


def test_report_redacts_secrets(tmp_path: Path) -> None:
    """验证生成的 HTML 和 JSON 报告都不包含录入的密钥。"""
    secret_val = "fixture-secret-value-98765"
    rec = EvidenceRecorder()
    png = _make_png_bytes(400, 600)
    # 记录秘密类型的输入，随后验证其不会出现在报告中。
    rec.record_action(
        "输入隔离秘钥",
        before_png=png,
        after_png=png,
        target=_btn("login-token", 200, 300),
        input_value=secret_val,
        secret=True,
    )

    report_dir = tmp_path / "secret_report"
    html_path = write_html_report(
        report_dir,
        "secret_redaction_check",
        passed=True,
        steps=rec.steps,
        metadata={"note": f"echoed {secret_val}", "extra": ["ok", secret_val]},
        secrets=rec.secrets,
    )
    html_text = html_path.read_text(encoding="utf-8")
    json_text = (report_dir / "report.json").read_text(encoding="utf-8")
    assert secret_val not in html_text
    assert secret_val not in json_text
    assert "******" in html_text
    assert "******" in json_text
