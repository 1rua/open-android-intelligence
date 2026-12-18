#!/usr/bin/env python3
"""SDK-free checks for the assistant-to-main-app typed handoff seam.

The two APKs must not grow an implicit broadcast, arbitrary Intent extra, or
network bridge just to exchange assistant input.  This test keeps the shared
contract closed and requires the main Activity to fail closed until a local
user handoff gate explicitly accepts a typed request.
"""

import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CORE = ROOT / "core-model/src/main/kotlin/com/openandroidintelligence/core/model"
CONTRACT = CORE / "AssistantHandoffContracts.kt"
MAIN = ROOT / "app/src/main/kotlin/com/openandroidintelligence/mobile/MainActivity.kt"
HOLDER = ROOT / "assistant-holder/src/main/kotlin/com/openandroidintelligence/assistant/AssistantActivity.kt"


class AssistantHandoffStaticTest(unittest.TestCase):
    def read(self, path: Path) -> str:
        self.assertTrue(path.is_file(), path)
        return path.read_text(encoding="utf-8")

    def test_shared_contract_is_closed_and_bounded(self):
        source = self.read(CONTRACT)
        self.assertIn("data class AssistantHandoffRequest", source)
        self.assertIn("AssistantHandoffAttachment", source)
        self.assertIn("AssistantHandoffSource", source)
        self.assertIn("AssistantHandoffMediaType", source)
        self.assertIn("AssistantHandoffGate", source)
        self.assertIn("DefaultAssistantHandoffGate", source)
        self.assertIn("USER_INITIATED", source)
        self.assertIn("AGENT_REQUEST", source)
        self.assertIn("SYSTEM_RESTORE", source)
        self.assertIn("MAX_ASSISTANT_HANDOFF_ATTACHMENTS", source)
        self.assertIn("MAX_ASSISTANT_TEXT_CHARS", source)
        self.assertNotRegex(source, r"Map<\s*String\s*,|Set<\s*String\s*>")
        self.assertNotRegex(source, re.compile(r"\b(Uri|path|url|filePath|rawBytes)\b", re.IGNORECASE))

    def test_main_activity_uses_deny_first_typed_gate(self):
        source = self.read(MAIN)
        self.assertIn("AssistantHandoffRequest", source)
        self.assertIn("AssistantHandoffGate", source)
        self.assertIn("DefaultAssistantHandoffGate", source)
        self.assertIn("evaluateAssistantHandoff", source)
        self.assertNotRegex(
            source,
            r"sendBroadcast|registerReceiver|startService|bindService|Socket|"
            r"ProcessBuilder|Runtime\.getRuntime|VpnService",
            re.IGNORECASE,
        )

    def test_holder_exposes_typed_handoff_without_uri_or_implicit_ipc(self):
        source = self.read(HOLDER)
        # 外部 ASSIST 入口只允许传入限长文本，交接由本机用户操作发起。
        self.assertIn("AssistantHandoffCoordinator", source)
        self.assertIn("onRequestHandoff", source)
        self.assertIn("AssistantHandoffLink.from", source)
        self.assertIn("onCommitted", source)
        self.assertNotRegex(source, r"EXTRA_STREAM|clipData|getParcelableExtra|setDataAndType")
        self.assertNotIn("sendBroadcast", self.read(HOLDER.with_name("AssistantNavigation.kt")))
        self.assertNotIn("startActivity", source)
        self.assertNotIn("sendBroadcast", source)
        self.assertNotRegex(source, re.compile(r"\b(path|url|filePath|rawBytes)\b", re.IGNORECASE))

    def test_handoff_has_a_fixed_target_and_no_attachment_or_free_form_extra(self):
        navigation = self.read(HOLDER.with_name("AssistantNavigation.kt"))
        self.assertIn('MAIN_ACTIVITY = "com.openandroidintelligence.mobile.MainActivity"', navigation)
        self.assertIn(".setClassName(context.packageName, MAIN_ACTIVITY)", navigation)
        self.assertIn('scheme("oai-reply")', navigation)
        self.assertIn('authority("conversation")', navigation)
        self.assertIn("AssistantHandoffKey(sessionToken, handoffId).isValid()", navigation)
        extras = re.findall(r"\.putExtra\s*\(\s*([\w.]+)\s*,\s*(\w+)", navigation)
        self.assertCountEqual(extras, [
            ("EXTRA_SESSION_TOKEN", "sessionToken"),
            ("AssistantHandoffKey.EXTRA_HANDOFF_ID", "handoffId"),
        ])
        self.assertEqual(len(extras), len(re.findall(r"\.putExtra\s*\(", navigation)))
        self.assertNotRegex(navigation, r"sendBroadcast|putExtras|replaceExtras|Uri\.parse|EXTRA_STREAM|clipData")


if __name__ == "__main__":
    unittest.main()
