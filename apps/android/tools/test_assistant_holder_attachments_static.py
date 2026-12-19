#!/usr/bin/env python3
"""校验外部 ASSIST 文本入口、内部选择器及同一应用内附件传递边界。"""

import re
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
HOLDER = ROOT / "assistant-holder"
SOURCE = HOLDER / "src/main/kotlin/com/openandroidintelligence/assistant/AssistantActivity.kt"
CONTRACT = HOLDER / "src/main/kotlin/com/openandroidintelligence/assistant/AssistantAttachmentContract.kt"


class AssistantHolderAttachmentStaticTest(unittest.TestCase):
    def read(self, path: Path) -> str:
        self.assertTrue(path.is_file(), path)
        return path.read_text(encoding="utf-8")

    def test_typed_attachment_contract_is_present_and_closed(self):
        source = self.read(CONTRACT)
        self.assertIn("enum class AssistantAttachmentSource", source)
        self.assertIn("PHOTO_PICKER", source)
        self.assertIn("SAF", source)
        self.assertIn("data class AssistantAttachmentSelection", source)
        self.assertIn("AssistantReadGrant", source)
        self.assertIn("interface AssistantAttachmentGrantIssuer", source)
        self.assertIn("AssistantProviderSelection", source)
        self.assertIn("selectionId", source)
        self.assertIn("mediaTypeHint", source)
        self.assertIn("MAX_ASSISTANT_ATTACHMENTS", source)
        self.assertNotRegex(source, r"Map<\s*String\s*,|Set<\s*String\s*>")
        self.assertNotRegex(source, r"\b(path|url|filePath|rawBytes|attachmentUris)\b", re.IGNORECASE)

    def test_external_launch_accepts_only_bounded_text_without_provider_locations(self):
        source = self.read(SOURCE)
        self.assertRegex(source, r"getCharSequenceExtra\s*\(Intent.EXTRA_TEXT\)[\s?\w.()]*?take\(MAX_ASSISTANT_DRAFT_CHARS\)")
        # 禁止恢复从外部 Intent 接收任意位置或留存原始启动载荷的旧通道。
        self.assertNotRegex(source, re.compile(
            r"EXTRA_STREAM|\bUri\b|clipData|attachmentUris|AssistantLaunchPayload|latestLaunchIntent|"
            r"\b(path|url|filePath|rawBytes)\b", re.IGNORECASE,
        ))
        self.assertNotRegex(source, r"intent\s*\??\.\s*(?:data|extras|[a-zA-Z]*Parcelable|[a-zA-Z]*Array)")
        self.assertIn("override fun onDestroy()", source)
        self.assertIn("releaseUi()", source)
        self.assertIn("client?.dispose()", source)
        self.assertIn("client = null", source)

    def test_file_selection_requires_private_picker_and_private_bridge(self):
        manifest = ET.parse(ROOT / "app/src/main/AndroidManifest.xml")
        android = "{http://schemas.android.com/apk/res/android}"
        for tag, name in [
            ("activity", "com.openandroidintelligence.assistant.AssistantAttachmentPickerActivity"),
            ("service", ".assistant.AssistantBridgeService"),
        ]:
            matches = [item for item in manifest.iter(tag) if item.get(android + "name") == name]
            self.assertEqual(1, len(matches), name)
            self.assertEqual("false", matches[0].get(android + "exported"), name)
        picker = self.read(SOURCE.with_name("AssistantAttachmentPickerActivity.kt"))
        self.assertIn("PickMultipleVisualMedia(MAX_COMPOSER_ATTACHMENTS)", picker)
        self.assertIn("ActivityResultContracts.OpenDocument()", picker)
        self.assertIn("AssistantAttachmentPickerBroker.deliver(uris)", picker)
        self.assertIn("AssistantAttachmentPickerBroker.cancel()", picker)
        self.assertNotRegex(picker, r"EXTRA_STREAM|clipData|intent\s*\??\.\s*(?:data|extras)")
        for entry in (picker, self.read(SOURCE)):
            self.assertNotRegex(entry, r'"assistant-(?:selection|grant)-|AssistantAttachmentSelection\(|AssistantReadGrant\(')

    def test_main_process_checks_count_and_read_grant_before_import(self):
        mobile = ROOT / "app/src/main/kotlin/com/openandroidintelligence/mobile"
        service = self.read(mobile / "assistant/AssistantBridgeService.kt")
        self.assertIn("message.sendingUid != android.os.Process.myUid()", service)
        self.assertIn("allowsRequestKeys", service)
        self.assertIn("assistantCommandAllowed", service)
        bridge = self.read(SOURCE.with_name("AssistantBridgeClient.kt"))
        self.assertIn("bounded.size > MAX_COMPOSER_ATTACHMENTS", bridge)
        self.assertIn('putInt("count", bounded.size)', bridge)
        frame = self.read(mobile / "assistant/AssistantBridgeStateFrame.kt")
        self.assertIn(".distinct()", frame)
        self.assertIn("distinct.size > MAX_COMPOSER_ATTACHMENTS", frame)
        self.assertIn("count != distinct.size", frame)
        files = self.read(mobile / "assistant/AssistantPickedAttachments.kt")
        self.assertIn("fileAttachmentUris(", files)
        self.assertIn("availableAttachmentSlots", files)
        self.assertIn("pickedAttachmentSelection(context, uri)", files)
        self.assertIn("SecurityException", files)
        self.assertIn("FLAG_GRANT_READ_URI_PERMISSION", self.read(mobile / "ConversationAttachmentPickers.kt"))

    def test_holder_has_no_network_shell_or_early_artifact_implementation(self):
        forbidden = re.compile(
            r"VpnService|BIND_VPN_SERVICE|Socket|ServerSocket|DatagramSocket|"
            r"URLConnection|WebSocket|HttpClient|ProcessBuilder|Runtime\.getRuntime|"
            r"Cipher\.getInstance|SecretKeySpec|MessageDigest\.getInstance|"
            r"ContentResolver|MediaStore|openInputStream|FileInputStream",
            re.IGNORECASE,
        )
        violations = []
        for path in (HOLDER / "src/main").rglob("*"):
            if path.is_file() and path.suffix in {".kt", ".java", ".xml"}:
                for line_no, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
                    if forbidden.search(line):
                        violations.append(f"{path}:{line_no}: {line.strip()}")
        self.assertEqual([], violations)


if __name__ == "__main__":
    unittest.main()
